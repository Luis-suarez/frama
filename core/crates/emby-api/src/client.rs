use std::collections::HashMap;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use reqwest::header::{HeaderMap, HeaderValue, ACCEPT, USER_AGENT};
use reqwest::redirect::Policy;
use serde::Serialize;
use url::Url;

use crate::error::ApiError;
use crate::models::{
    is_same_origin, AuthResponse, GithubReleaseDto, ItemsResponse, LatestItemsResponse,
    MediaItemDto, PlaybackInfoResponse, PlaybackReportBody, PublicSystemInfo,
    RemoteSubtitleInfoDto,
};

const CONNECT_TIMEOUT_SECS: u64 = 15;
const REQUEST_TIMEOUT_SECS: u64 = 25;
const MAX_REDIRECTS: usize = 5;
// IMPORTANT: Never place `UserData` inside `Fields=` — it is NOT a valid Emby/Jellyfin `ItemFields` enum
// member (UserData is controlled via `EnableUserData=true`). On strict Emby 4.8+ / Jellyfin 10.9+ servers
// and proxies, an invalid enum entry in `Fields` can cause trailing fields (`CommunityRating`, `CriticRating`,
// `ProductionYear`, `PremiereDate`) to be dropped or trigger HTTP 400.
const CARD_ITEM_FIELDS: &str =
    "BasicSyncInfo,PrimaryImageAspectRatio,Overview,CommunityRating,CriticRating,ProductionYear,PremiereDate";
const COMPAT_CARD_ITEM_FIELDS: &str = "PrimaryImageAspectRatio,Overview,Genres,DateCreated";
const EPISODE_ITEM_FIELDS: &str =
    "BasicSyncInfo,Overview,MediaSources,CommunityRating,ProductionYear,PremiereDate,Chapters";
const COMPAT_EPISODE_ITEM_FIELDS: &str = "Overview,MediaSources,Chapters";

#[derive(Debug, Clone)]
pub struct DeviceHeaderInfo {
    pub client_name: String,
    pub device_name: String,
    pub device_id: String,
    pub app_version: String,
}

impl DeviceHeaderInfo {
    pub fn authorization_header(&self, access_token: Option<&str>) -> String {
        let mut parts = vec![
            format!("Client=\"{}\"", sanitize_header_value(&self.client_name)),
            format!("Device=\"{}\"", sanitize_header_value(&self.device_name)),
            format!("DeviceId=\"{}\"", sanitize_header_value(&self.device_id)),
            format!("Version=\"{}\"", sanitize_header_value(&self.app_version)),
        ];
        if let Some(token) = access_token.filter(|t| !t.is_empty()) {
            parts.push(format!("Token=\"{}\"", sanitize_header_value(token)));
        }
        format!("MediaBrowser {}", parts.join(", "))
    }
}

fn sanitize_header_value(raw: &str) -> String {
    raw.chars()
        .filter(|c| !matches!(c, '"' | '\r' | '\n'))
        .collect()
}

pub type PinnedSessionMediaClientFactory = Arc<
    dyn Fn(Arc<dyn reqwest::dns::Resolve>, Option<String>) -> Result<reqwest::Client, String>
        + Send
        + Sync,
>;

struct DynDnsResolver(Arc<dyn reqwest::dns::Resolve>);

impl reqwest::dns::Resolve for DynDnsResolver {
    fn resolve(&self, name: reqwest::dns::Name) -> reqwest::dns::Resolving {
        self.0.resolve(name)
    }
}

/// Normalize and strictly validate a Phase-1 per-server passwordless HTTP proxy URL.
///
/// Accepts `http://host:port` or bare `host:port` (auto-prefixed with `http://`), including
/// IPv4, domain names, and bracketed IPv6 (`[::1]:7890`).
/// Rejects `https://`, `socks5://`, `socks5h://`, embedded `user:pass@`, paths/queries/fragments,
/// control characters, or missing/zero ports.
pub fn normalize_http_proxy_url(raw: &str) -> Result<String, ApiError> {
    if raw.chars().any(|c| c.is_control()) {
        return Err(ApiError::InvalidUrl(
            "代理地址不能包含控制字符或换行符".to_string(),
        ));
    }
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err(ApiError::InvalidUrl("代理地址不能为空".to_string()));
    }
    if trimmed.chars().any(|c| c.is_whitespace()) {
        return Err(ApiError::InvalidUrl(
            "代理地址不能包含空格或控制字符".to_string(),
        ));
    }
    if trimmed.contains('@') {
        return Err(ApiError::InvalidUrl(
            "当前仅支持无密码 HTTP 代理，暂不支持包含用户名或密码的代理地址".to_string(),
        ));
    }
    let with_scheme = if let Some((scheme, _)) = trimmed.split_once("://") {
        if !scheme.eq_ignore_ascii_case("http") {
            return Err(ApiError::InvalidUrl(
                "当前仅支持无密码 HTTP 代理（如 http://192.168.1.10:7890），暂不支持该协议"
                    .to_string(),
            ));
        }
        trimmed.to_string()
    } else {
        format!("http://{trimmed}")
    };

    let parsed = Url::parse(&with_scheme).map_err(|_| {
        ApiError::InvalidUrl("代理地址格式无效，请使用 http://地址:端口".to_string())
    })?;
    if !parsed.scheme().eq_ignore_ascii_case("http") {
        return Err(ApiError::InvalidUrl(
            "当前仅支持无密码 HTTP 代理（如 http://192.168.1.10:7890）".to_string(),
        ));
    }
    if !parsed.username().is_empty() || parsed.password().is_some() {
        return Err(ApiError::InvalidUrl(
            "当前仅支持无密码 HTTP 代理，暂不支持包含用户名或密码的代理地址".to_string(),
        ));
    }
    let Some(host) = parsed.host_str().map(str::trim).filter(|h| !h.is_empty()) else {
        return Err(ApiError::InvalidUrl("代理主机地址不能为空".to_string()));
    };
    let Some(port) = parsed.port().filter(|&p| p > 0) else {
        return Err(ApiError::InvalidUrl(
            "请填写有效的代理端口（1–65535），例如 http://192.168.1.10:7890".to_string(),
        ));
    };
    if (!parsed.path().is_empty() && parsed.path() != "/")
        || parsed.query().is_some()
        || parsed.fragment().is_some()
    {
        return Err(ApiError::InvalidUrl(
            "代理地址仅允许填写 主机:端口，不要包含路径或查询参数".to_string(),
        ));
    }
    Ok(format!("http://{}:{}", host.to_ascii_lowercase(), port))
}

fn build_pinned_session_media_client_with_ua(
    user_agent: &str,
    dns_resolver: Arc<dyn reqwest::dns::Resolve>,
    proxy_url: Option<&str>,
) -> Result<reqwest::Client, ApiError> {
    let mut headers = HeaderMap::new();
    if let Ok(val) = HeaderValue::from_str(user_agent) {
        headers.insert(USER_AGENT, val);
    }
    let mut builder = reqwest::Client::builder()
        .default_headers(headers)
        .no_gzip()
        .tcp_nodelay(true)
        .pool_max_idle_per_host(2)
        .pool_idle_timeout(Duration::from_secs(30))
        .http2_adaptive_window(true)
        .http2_keep_alive_interval(Some(Duration::from_secs(20)))
        .http2_keep_alive_timeout(Duration::from_secs(10))
        .connect_timeout(Duration::from_secs(CONNECT_TIMEOUT_SECS))
        .read_timeout(Duration::from_secs(REQUEST_TIMEOUT_SECS))
        .redirect(Policy::none())
        .dns_resolver(Arc::new(DynDnsResolver(dns_resolver)));
    if let Some(raw_proxy) = proxy_url.map(str::trim).filter(|s| !s.is_empty()) {
        let normalized = normalize_http_proxy_url(raw_proxy)?;
        let proxy = reqwest::Proxy::all(&normalized)
            .map_err(|e| ApiError::InvalidUrl(redact_sensitive_text(&e.to_string())))?;
        builder = builder.proxy(proxy);
    } else {
        builder = builder.no_proxy();
    }
    builder
        .build()
        .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))
}

/// Redact any sensitive secret token or password for safe logging/errors.
pub fn redact_secret(secret: &str) -> String {
    if secret.is_empty() {
        return "<empty>".to_string();
    }
    if secret.len() <= 6 {
        return "***".to_string();
    }
    format!("{}***{}", &secret[..2], &secret[secret.len() - 2..])
}

/// Strip embedded URL userinfo (`user:pass@`), sensitive query parameters (`api_key`, `token`,
/// `sig`, `signature`, cloud-drive/S3 signatures, etc.), and path tokens (`/pair/...`, `/r/...`)
/// before logging or `Debug` formatting.
pub fn redact_url(raw_url: &str) -> String {
    let Ok(mut parsed) = Url::parse(raw_url) else {
        return redact_sensitive_text(raw_url);
    };
    if !parsed.username().is_empty() || parsed.password().is_some() {
        let had_password = parsed.password().is_some();
        let _ = parsed.set_username("REDACTED");
        if had_password {
            let _ = parsed.set_password(Some("REDACTED"));
        }
    }
    let pairs: Vec<(String, String)> = parsed
        .query_pairs()
        .map(|(k, v)| {
            let lower = k.to_ascii_lowercase();
            if matches!(
                lower.as_str(),
                "api_key"
                    | "token"
                    | "access_token"
                    | "x-emby-token"
                    | "x-plex-token"
                    | "authx"
                    | "password"
                    | "pw"
                    | "sig"
                    | "signature"
                    | "sign"
                    | "key"
                    | "secret"
                    | "policy"
                    | "expires"
                    | "ossaccesskeyid"
                    | "x-amz-signature"
                    | "x-amz-credential"
                    | "x-amz-security-token"
            ) {
                (k.into_owned(), "REDACTED".to_string())
            } else {
                (k.into_owned(), v.into_owned())
            }
        })
        .collect();
    if parsed.query().is_some() {
        parsed.query_pairs_mut().clear().extend_pairs(pairs);
    }
    redact_path_tokens(parsed.as_str())
}

/// Format any URL for `Debug` logging with ONLY `scheme://host:port/<redacted>`, stripping
/// userinfo, path handles, and all query/signature parameters unconditionally.
pub fn redact_url_origin_only(raw_url: &str) -> String {
    let Ok(parsed) = Url::parse(raw_url.trim()) else {
        return "<invalid-url-redacted>".to_string();
    };
    match (parsed.host_str(), parsed.port_or_known_default()) {
        (Some(host), Some(port)) => format!("{}://{}:{}/<redacted>", parsed.scheme(), host, port),
        (Some(host), None) => format!("{}://{}/<redacted>", parsed.scheme(), host),
        _ => "<invalid-url-redacted>".to_string(),
    }
}

const SENSITIVE_KV_KEYS: &[&str] = &[
    "api_key=",
    "access_token=",
    "x-emby-token=",
    "x-plex-token=",
    "authx=",
    "token=",
    "password=",
    "pw=",
    "sig=",
    "signature=",
    "sign=",
    "key=",
    "secret=",
    "policy=",
    "expires=",
    "ossaccesskeyid=",
    "x-amz-signature=",
    "x-amz-credential=",
    "x-amz-security-token=",
];

/// Redact tokens/api_key/passwords/userinfo/signatures embedded anywhere in arbitrary error or log text.
pub fn redact_sensitive_text(raw: &str) -> String {
    let userinfo_cleaned = redact_userinfo_in_text(raw);
    let mut out = redact_path_tokens(&userinfo_cleaned);
    for key in SENSITIVE_KV_KEYS {
        out = redact_key_value_pattern(
            &out,
            key,
            &['&', ' ', '\t', '\r', '\n', '"', '\'', ')', ']', '}', ','],
        );
    }
    out
}

fn redact_userinfo_in_text(input: &str) -> String {
    let mut result = String::with_capacity(input.len());
    let mut rest = input;
    loop {
        let lower = rest.to_ascii_lowercase();
        let next_http = lower.find("http://");
        let next_https = lower.find("https://");
        let Some((pos, scheme_len)) = (match (next_http, next_https) {
            (Some(a), Some(b)) => {
                if a <= b {
                    Some((a, 7))
                } else {
                    Some((b, 8))
                }
            }
            (Some(a), None) => Some((a, 7)),
            (None, Some(b)) => Some((b, 8)),
            (None, None) => None,
        }) else {
            result.push_str(rest);
            break;
        };
        let auth_start = pos + scheme_len;
        result.push_str(&rest[..auth_start]);
        let after_scheme = &rest[auth_start..];
        // Scan only inside the authority segment (stops at `/`, `?`, `#`, quotes, angle brackets, or whitespace).
        let authority_end = after_scheme
            .find(['/', '?', '#', ' ', '\t', '\r', '\n', '"', '<', '>'])
            .unwrap_or(after_scheme.len());
        let authority = &after_scheme[..authority_end];
        if let Some(at_idx) = authority.rfind('@') {
            result.push_str("REDACTED@");
            rest = &after_scheme[at_idx + 1..];
        } else {
            result.push_str(authority);
            rest = &after_scheme[authority_end..];
        }
    }
    result
}

fn redact_path_tokens(input: &str) -> String {
    let step1 = redact_single_path_prefix(input, "/pair/");
    redact_single_path_prefix(&step1, "/r/")
}

fn redact_single_path_prefix(input: &str, marker: &str) -> String {
    let mut result = String::with_capacity(input.len());
    let mut rest = input;
    loop {
        let lower = rest.to_ascii_lowercase();
        let Some(pos) = lower.find(marker) else {
            result.push_str(rest);
            break;
        };
        let prefix_end = pos + marker.len();
        result.push_str(&rest[..prefix_end]);
        let after = &rest[prefix_end..];
        let tok_end = after
            .find(|c: char| !c.is_ascii_alphanumeric() && c != '-' && c != '_')
            .unwrap_or(after.len());
        if tok_end == 0 {
            rest = after;
            continue;
        }
        // Only redact `/r/<token>` when token looks like a relay grant (>= 16 chars) so ordinary
        // paths like `/r/a` in unrelated URLs are not mangled.
        if marker == "/r/" && tok_end < 16 {
            result.push_str(&after[..tok_end]);
            rest = &after[tok_end..];
            continue;
        }
        result.push_str("REDACTED");
        rest = &after[tok_end..];
    }
    result
}

fn redact_key_value_pattern(input: &str, key_lower: &str, terminators: &[char]) -> String {
    let mut result = String::with_capacity(input.len());
    let mut rest = input;
    loop {
        let lower = rest.to_ascii_lowercase();
        let Some(pos) = lower.find(key_lower) else {
            result.push_str(rest);
            break;
        };
        let key_end = pos + key_lower.len();
        result.push_str(&rest[..key_end]);
        let after = &rest[key_end..];
        if let Some(quote) = after.chars().next().filter(|c| *c == '"' || *c == '\'') {
            result.push(quote);
            result.push_str("REDACTED");
            let inner = &after[quote.len_utf8()..];
            match inner.find([quote, '\r', '\n']) {
                Some(idx) if inner.as_bytes()[idx] == quote as u8 => {
                    result.push(quote);
                    rest = &inner[idx + quote.len_utf8()..];
                }
                Some(idx) => {
                    rest = &inner[idx..];
                }
                None => {
                    break;
                }
            }
            continue;
        }
        result.push_str("REDACTED");
        let val_end = after
            .find(|c: char| terminators.contains(&c))
            .unwrap_or(after.len());
        rest = &after[val_end..];
    }
    result
}

/// Normalize a user-supplied Emby server URL (adds trailing `/` for clean `Url::join`).
pub fn normalize_base_url(raw: &str) -> Result<Url, ApiError> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err(ApiError::InvalidUrl("server URL is empty".to_string()));
    }
    let with_scheme = if trimmed.starts_with("http://") || trimmed.starts_with("https://") {
        trimmed.to_string()
    } else {
        format!("https://{trimmed}")
    };
    let mut url = Url::parse(&with_scheme)
        .map_err(|e| ApiError::InvalidUrl(redact_sensitive_text(&format!("{trimmed}: {e}"))))?;
    if !matches!(url.scheme(), "http" | "https") {
        return Err(ApiError::InvalidUrl(format!(
            "unsupported scheme '{}'",
            url.scheme()
        )));
    }
    if url.host_str().is_none() {
        return Err(ApiError::InvalidUrl("missing host".to_string()));
    }
    if !url.path().ends_with('/') {
        let new_path = format!("{}/", url.path());
        url.set_path(&new_path);
    }
    url.set_query(None);
    url.set_fragment(None);
    Ok(url)
}

const MAX_CACHED_PROXY_CLIENTS: usize = 16;

#[derive(Debug, Clone)]
pub struct EmbyClient {
    http: reqwest::Client,
    direct_http: reqwest::Client,
    public_http: reqwest::Client,
    probe_http: reqwest::Client,
    direct_probe_http: reqwest::Client,
    proxied_clients: Arc<Mutex<HashMap<String, (reqwest::Client, reqwest::Client)>>>,
    device: DeviceHeaderInfo,
    plex_tv_base_override: Option<Url>,
}

#[derive(Serialize)]
#[serde(rename_all = "PascalCase")]
struct AuthByNameBody<'a> {
    username: &'a str,
    pw: &'a str,
}

#[derive(Serialize)]
#[serde(rename_all = "PascalCase")]
struct PlaybackInfoRequestBody<'a> {
    user_id: &'a str,
    #[serde(skip_serializing_if = "Option::is_none")]
    media_source_id: Option<&'a str>,
    is_playback: bool,
    auto_open_live_stream: bool,
    device_profile: DirectPlayDeviceProfile,
}

#[derive(Serialize)]
#[serde(rename_all = "PascalCase")]
struct DirectPlayDeviceProfile {
    name: &'static str,
    max_streaming_bitrate: u64,
    direct_play_profiles: Vec<DirectPlayProfileEntry>,
    transcoding_profiles: Vec<TranscodingProfileEntry>,
    subtitle_profiles: Vec<SubtitleProfileEntry>,
}

#[derive(Serialize)]
#[serde(rename_all = "PascalCase")]
struct DirectPlayProfileEntry {
    #[serde(rename = "Type")]
    profile_type: &'static str,
    container: &'static str,
}

#[derive(Serialize)]
#[serde(rename_all = "PascalCase")]
struct TranscodingProfileEntry {
    #[serde(rename = "Type")]
    profile_type: &'static str,
    container: &'static str,
    protocol: &'static str,
    context: &'static str,
    video_codec: &'static str,
    audio_codec: &'static str,
    max_audio_channels: &'static str,
    copy_timestamps: bool,
    estimate_content_length: bool,
    enable_mpegts_m2ts_mode: bool,
}

#[derive(Serialize)]
#[serde(rename_all = "PascalCase")]
struct SubtitleProfileEntry {
    format: &'static str,
    method: &'static str,
}

fn default_tv_device_profile() -> DirectPlayDeviceProfile {
    DirectPlayDeviceProfile {
        name: "Frama Android TV",
        max_streaming_bitrate: 140_000_000,
        direct_play_profiles: vec![DirectPlayProfileEntry {
            profile_type: "Video",
            container: "mkv,mp4,m4v,mov,ts,m2ts,webm,avi,flv,mpegts",
        }],
        transcoding_profiles: vec![TranscodingProfileEntry {
            profile_type: "Video",
            container: "ts",
            protocol: "hls",
            context: "Streaming",
            video_codec: "hevc,h264",
            audio_codec: "aac,ac3,eac3,mp3",
            max_audio_channels: "6",
            copy_timestamps: true,
            estimate_content_length: false,
            enable_mpegts_m2ts_mode: false,
        }],
        subtitle_profiles: vec![
            SubtitleProfileEntry {
                format: "srt",
                method: "External",
            },
            SubtitleProfileEntry {
                format: "subrip",
                method: "External",
            },
            SubtitleProfileEntry {
                format: "vtt",
                method: "External",
            },
            SubtitleProfileEntry {
                format: "ass",
                method: "External",
            },
            SubtitleProfileEntry {
                format: "ssa",
                method: "External",
            },
            SubtitleProfileEntry {
                format: "pgs",
                method: "Embed",
            },
            SubtitleProfileEntry {
                format: "pgssub",
                method: "Embed",
            },
            SubtitleProfileEntry {
                format: "dvdsub",
                method: "Embed",
            },
        ],
    }
}

fn build_api_http_pair(
    device: &DeviceHeaderInfo,
    proxy_url: Option<&str>,
) -> Result<(reqwest::Client, reqwest::Client), ApiError> {
    let mut default_headers = HeaderMap::new();
    default_headers.insert(ACCEPT, HeaderValue::from_static("application/json"));
    let ua = format!(
        "{}/{}",
        sanitize_header_value(&device.client_name),
        sanitize_header_value(&device.app_version)
    );
    let mut probe_headers = HeaderMap::new();
    if let Ok(val) = HeaderValue::from_str(&ua) {
        default_headers.insert(USER_AGENT, val.clone());
        probe_headers.insert(USER_AGENT, val);
    }

    // Emby REST endpoints carry X-Emby-Authorization or login credentials.
    // Never allow redirects across different origins (scheme/host/port) to prevent credential leakage.
    let redirect_policy = Policy::custom(|attempt| {
        if attempt.previous().len() >= MAX_REDIRECTS {
            return attempt.error("too many redirects");
        }
        if let Some(first) = attempt.previous().first() {
            if !is_same_origin(first, attempt.url()) {
                return attempt.error("cross-origin redirect blocked for Emby REST request");
            }
        }
        attempt.follow()
    });

    let mut http_builder = reqwest::Client::builder()
        .default_headers(default_headers)
        .connect_timeout(Duration::from_secs(CONNECT_TIMEOUT_SECS))
        .timeout(Duration::from_secs(REQUEST_TIMEOUT_SECS))
        .redirect(redirect_policy);
    let mut probe_builder = reqwest::Client::builder()
        .default_headers(probe_headers)
        .connect_timeout(Duration::from_secs(CONNECT_TIMEOUT_SECS))
        .timeout(Duration::from_secs(6))
        .redirect(Policy::none());

    if let Some(raw_proxy) = proxy_url.map(str::trim).filter(|s| !s.is_empty()) {
        let normalized = normalize_http_proxy_url(raw_proxy)?;
        let p1 = reqwest::Proxy::all(&normalized)
            .map_err(|e| ApiError::InvalidUrl(redact_sensitive_text(&e.to_string())))?;
        let p2 = reqwest::Proxy::all(&normalized)
            .map_err(|e| ApiError::InvalidUrl(redact_sensitive_text(&e.to_string())))?;
        http_builder = http_builder.proxy(p1);
        probe_builder = probe_builder.proxy(p2);
    } else {
        // Explicitly disable env/system proxies so direct accounts remain strictly direct.
        http_builder = http_builder.no_proxy();
        probe_builder = probe_builder.no_proxy();
    }

    let http = http_builder
        .build()
        .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
    let probe_http = probe_builder
        .build()
        .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
    Ok((http, probe_http))
}

impl EmbyClient {
    /// Unified Emby HTTP client constructor (rustls, timeouts, UA, and strict same-origin redirect policy).
    pub fn new(device: DeviceHeaderInfo) -> Result<Self, ApiError> {
        let ua = format!(
            "{}/{}",
            sanitize_header_value(&device.client_name),
            sanitize_header_value(&device.app_version)
        );
        let mut public_headers = HeaderMap::new();
        if let Ok(val) = HeaderValue::from_str(&ua) {
            public_headers.insert(USER_AGENT, val);
        }

        // Public unauthenticated client strictly for OTA metadata & SHA256SUMS.txt,
        // where GitHub Releases legitimately 302-redirects across origins (e.g. objects.githubusercontent.com).
        let public_redirect_policy = Policy::custom(|attempt| {
            if attempt.previous().len() >= MAX_REDIRECTS {
                return attempt.error("too many redirects");
            }
            if !matches!(attempt.url().scheme(), "http" | "https") {
                return attempt.error("unsupported redirect scheme");
            }
            attempt.follow()
        });

        let (direct_http, direct_probe_http) = build_api_http_pair(&device, None)?;

        let public_http = reqwest::Client::builder()
            .default_headers(public_headers)
            .connect_timeout(Duration::from_secs(CONNECT_TIMEOUT_SECS))
            .timeout(Duration::from_secs(REQUEST_TIMEOUT_SECS))
            .redirect(public_redirect_policy)
            .build()
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;

        Ok(Self {
            http: direct_http.clone(),
            direct_http,
            public_http,
            probe_http: direct_probe_http.clone(),
            direct_probe_http,
            proxied_clients: Arc::new(Mutex::new(HashMap::new())),
            device,
            plex_tv_base_override: None,
        })
    }

    /// Return a lightweight client view scoped strictly to `proxy_url` (or strictly direct when `None`),
    /// reusing per-proxy connection pools while guaranteeing zero fallback to direct when a proxy is set.
    pub fn for_proxy(&self, proxy_url: Option<&str>) -> Result<Self, ApiError> {
        let Some(raw) = proxy_url.map(str::trim).filter(|s| !s.is_empty()) else {
            return Ok(Self {
                http: self.direct_http.clone(),
                direct_http: self.direct_http.clone(),
                public_http: self.public_http.clone(),
                probe_http: self.direct_probe_http.clone(),
                direct_probe_http: self.direct_probe_http.clone(),
                proxied_clients: Arc::clone(&self.proxied_clients),
                device: self.device.clone(),
                plex_tv_base_override: self.plex_tv_base_override.clone(),
            });
        };
        let normalized = normalize_http_proxy_url(raw)?;
        if let Ok(cache) = self.proxied_clients.lock() {
            if let Some((http, probe_http)) = cache.get(&normalized) {
                return Ok(Self {
                    http: http.clone(),
                    direct_http: self.direct_http.clone(),
                    public_http: self.public_http.clone(),
                    probe_http: probe_http.clone(),
                    direct_probe_http: self.direct_probe_http.clone(),
                    proxied_clients: Arc::clone(&self.proxied_clients),
                    device: self.device.clone(),
                    plex_tv_base_override: self.plex_tv_base_override.clone(),
                });
            }
        }

        let (http, probe_http) = build_api_http_pair(&self.device, Some(&normalized))?;
        if let Ok(mut cache) = self.proxied_clients.lock() {
            if cache.len() >= MAX_CACHED_PROXY_CLIENTS {
                cache.clear();
            }
            cache.insert(normalized, (http.clone(), probe_http.clone()));
        }
        Ok(Self {
            http,
            direct_http: self.direct_http.clone(),
            public_http: self.public_http.clone(),
            probe_http,
            direct_probe_http: self.direct_probe_http.clone(),
            proxied_clients: Arc::clone(&self.proxied_clients),
            device: self.device.clone(),
            plex_tv_base_override: self.plex_tv_base_override.clone(),
        })
    }

    pub fn with_plex_tv_base(mut self, base: Url) -> Self {
        self.plex_tv_base_override = Some(base);
        self
    }

    pub fn has_plex_tv_override(&self) -> bool {
        self.plex_tv_base_override.is_some()
    }

    pub(crate) fn plex_tv_base_url(&self) -> Result<Url, ApiError> {
        if let Some(custom) = &self.plex_tv_base_override {
            return Ok(custom.clone());
        }
        Url::parse("https://plex.tv/api/v2/").map_err(|e| ApiError::InvalidUrl(e.to_string()))
    }

    pub fn authorization_header(&self, access_token: Option<&str>) -> String {
        self.device.authorization_header(access_token)
    }

    /// Construct a streaming-safe HTTP client dedicated to `frama-proxy` loopback media relay.
    /// - Lives in `emby-api/src/client.rs` so the workspace strictly obeys the single-HTTP-client guard.
    /// - Disables automatic redirects (`Policy::none()`) so `frama-proxy` enforces hop-by-hop origin isolation.
    /// - Disables automatic gzip decompression (`.no_gzip()`) so upstream `Content-Length` / `Content-Range`
    ///   headers stay byte-exact during Range 206 seeks.
    /// - Omits a total request `.timeout()` so multi-hour 4K streams never drop mid-playback, while still
    ///   guarding stalled connections via `connect_timeout` + `read_timeout`.
    pub fn build_media_relay_http_client(&self) -> Result<reqwest::Client, ApiError> {
        let mut headers = HeaderMap::new();
        let ua = format!(
            "{}/{}",
            sanitize_header_value(&self.device.client_name),
            sanitize_header_value(&self.device.app_version)
        );
        if let Ok(val) = HeaderValue::from_str(&ua) {
            headers.insert(USER_AGENT, val);
        }
        reqwest::Client::builder()
            .default_headers(headers)
            .no_proxy()
            .no_gzip()
            .tcp_nodelay(true)
            .connect_timeout(Duration::from_secs(CONNECT_TIMEOUT_SECS))
            .read_timeout(Duration::from_secs(REQUEST_TIMEOUT_SECS))
            .redirect(Policy::none())
            .build()
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))
    }

    /// Variant of [`Self::build_media_relay_http_client`] that injects a pinned DNS resolver so
    /// `frama-proxy` enforces cross-origin network/IP boundaries on the exact address connected by
    /// `reqwest` (eliminating DNS rebinding TOCTOU while preserving `Host` and TLS SNI).
    pub fn build_media_relay_http_client_with_resolver<R: reqwest::dns::Resolve + 'static>(
        &self,
        dns_resolver: std::sync::Arc<R>,
    ) -> Result<reqwest::Client, ApiError> {
        let mut headers = HeaderMap::new();
        let ua = format!(
            "{}/{}",
            sanitize_header_value(&self.device.client_name),
            sanitize_header_value(&self.device.app_version)
        );
        if let Ok(val) = HeaderValue::from_str(&ua) {
            headers.insert(USER_AGENT, val);
        }
        reqwest::Client::builder()
            .default_headers(headers)
            .no_proxy()
            .no_gzip()
            // Force HTTP/1.1 + disable idle connection pooling so neither idle sockets nor active
            // HTTP/2 multiplexing can bypass the per-request pinned DNS resolver across requests.
            .http1_only()
            .pool_max_idle_per_host(0)
            .tcp_nodelay(true)
            .connect_timeout(Duration::from_secs(CONNECT_TIMEOUT_SECS))
            .read_timeout(Duration::from_secs(REQUEST_TIMEOUT_SECS))
            .redirect(Policy::none())
            .dns_resolver(dns_resolver)
            .build()
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))
    }

    /// Build a factory for single-playback-session media relay clients bound to immutable,
    /// already-validated DNS resolvers and optional per-server HTTP proxy.
    ///
    /// - Enables HTTPS HTTP/2 ALPN multiplexing (with adaptive flow-control window) and bounded
    ///   keep-alive reuse *strictly within one playback grant's validated IP set & proxy scope*.
    /// - Keeps all `reqwest::Client::builder()` construction inside `emby-api` to honor the
    ///   workspace single-HTTP-client guard.
    pub fn media_relay_session_client_factory(&self) -> PinnedSessionMediaClientFactory {
        let ua = format!(
            "{}/{}",
            sanitize_header_value(&self.device.client_name),
            sanitize_header_value(&self.device.app_version)
        );
        Arc::new(move |dns_resolver, proxy_url| {
            build_pinned_session_media_client_with_ua(&ua, dns_resolver, proxy_url.as_deref())
                .map_err(|e| e.to_string())
        })
    }

    pub(crate) fn http(&self) -> &reqwest::Client {
        &self.http
    }

    pub(crate) fn probe_http(&self) -> &reqwest::Client {
        &self.probe_http
    }

    pub(crate) fn device(&self) -> &DeviceHeaderInfo {
        &self.device
    }

    fn with_unauth_headers(&self, req: reqwest::RequestBuilder) -> reqwest::RequestBuilder {
        let auth = self.device.authorization_header(None);
        req.header("X-Emby-Authorization", &auth)
            .header("Authorization", auth)
    }

    fn with_auth_headers(
        &self,
        req: reqwest::RequestBuilder,
        access_token: &str,
    ) -> reqwest::RequestBuilder {
        let auth = self.device.authorization_header(Some(access_token));
        let req = req
            .header("X-Emby-Authorization", &auth)
            .header("Authorization", auth);
        if access_token.is_empty() {
            req
        } else {
            req.header("X-Emby-Token", sanitize_header_value(access_token))
        }
    }

    pub async fn get_public_system_info(
        &self,
        base_url: &Url,
    ) -> Result<PublicSystemInfo, ApiError> {
        let url = base_url
            .join("System/Info/Public")
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        let resp = self
            .with_unauth_headers(self.http.get(url))
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;

        parse_json_response("System/Info/Public", resp).await
    }

    pub async fn probe_endpoint_latency(
        &self,
        base_url: &Url,
    ) -> Result<(PublicSystemInfo, u64), ApiError> {
        let url = base_url
            .join("System/Info/Public")
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        let started = Instant::now();
        let resp = self
            .with_unauth_headers(self.http.get(url).timeout(Duration::from_secs(6)))
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
        let info: PublicSystemInfo = parse_json_response("System/Info/Public", resp).await?;
        let elapsed_ms = started.elapsed().as_millis().max(1) as u64;
        Ok((info, elapsed_ms))
    }

    pub async fn authenticate_by_name(
        &self,
        base_url: &Url,
        username: &str,
        password: &str,
    ) -> Result<AuthResponse, ApiError> {
        let url = base_url
            .join("Users/AuthenticateByName")
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        let resp = self
            .with_unauth_headers(self.http.post(url))
            .json(&AuthByNameBody {
                username,
                pw: password,
            })
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;

        let status = resp.status();
        if status.as_u16() == 401 || status.as_u16() == 403 {
            return Err(ApiError::AuthFailed {
                status: status.as_u16(),
                message: "invalid username or password".to_string(),
            });
        }
        parse_json_response("Users/AuthenticateByName", resp).await
    }

    pub async fn get_user_views(
        &self,
        base_url: &Url,
        user_id: &str,
        access_token: &str,
    ) -> Result<Vec<MediaItemDto>, ApiError> {
        let url = base_url
            .join(&format!("Users/{user_id}/Views"))
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        let resp = self
            .with_auth_headers(self.http.get(url), access_token)
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;

        let body: ItemsResponse = parse_json_response("Users/Views", resp).await?;
        Ok(body.items)
    }

    async fn send_emby_get_with_fields_fallback<T: serde::de::DeserializeOwned>(
        &self,
        endpoint: &str,
        primary_url: Url,
        fallback_fields: &str,
        access_token: &str,
    ) -> Result<T, ApiError> {
        let resp = self
            .with_auth_headers(self.http.get(primary_url.clone()), access_token)
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;

        if resp.status().as_u16() == 400 {
            let mut retry_url = primary_url;
            let pairs: Vec<(String, String)> = retry_url
                .query_pairs()
                .map(|(k, v)| {
                    if k.eq_ignore_ascii_case("Fields") {
                        (k.into_owned(), fallback_fields.to_string())
                    } else {
                        (k.into_owned(), v.into_owned())
                    }
                })
                .collect();
            retry_url.query_pairs_mut().clear().extend_pairs(pairs);
            let retry_resp = self
                .with_auth_headers(self.http.get(retry_url), access_token)
                .send()
                .await
                .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
            return parse_json_response(endpoint, retry_resp).await;
        }
        parse_json_response(endpoint, resp).await
    }

    pub async fn get_resume_items(
        &self,
        base_url: &Url,
        user_id: &str,
        access_token: &str,
        limit: u32,
    ) -> Result<Vec<MediaItemDto>, ApiError> {
        self.get_resume_items_in_parent(base_url, user_id, access_token, None, limit)
            .await
    }

    pub async fn get_resume_items_in_parent(
        &self,
        base_url: &Url,
        user_id: &str,
        access_token: &str,
        parent_id: Option<&str>,
        limit: u32,
    ) -> Result<Vec<MediaItemDto>, ApiError> {
        let clamped_limit = limit.clamp(1, 30);
        let mut url = base_url
            .join(&format!("Users/{user_id}/Items/Resume"))
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        {
            let mut q = url.query_pairs_mut();
            q.append_pair("Limit", &clamped_limit.to_string())
                .append_pair("Recursive", "true")
                .append_pair("EnableUserData", "true")
                .append_pair("EnableImages", "true")
                .append_pair("Fields", CARD_ITEM_FIELDS)
                .append_pair("MediaTypes", "Video");
            if let Some(pid) = parent_id.map(str::trim).filter(|s| !s.is_empty()) {
                q.append_pair("ParentId", pid);
            }
        }

        let body: ItemsResponse = self
            .send_emby_get_with_fields_fallback(
                "Items/Resume",
                url,
                COMPAT_CARD_ITEM_FIELDS,
                access_token,
            )
            .await?;
        Ok(body.items)
    }

    pub async fn get_latest_items(
        &self,
        base_url: &Url,
        user_id: &str,
        access_token: &str,
        parent_id: &str,
        limit: u32,
    ) -> Result<Vec<MediaItemDto>, ApiError> {
        let clamped_limit = limit.clamp(1, 40);
        let mut url = base_url
            .join(&format!("Users/{user_id}/Items/Latest"))
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        url.query_pairs_mut()
            .append_pair("ParentId", parent_id)
            .append_pair("Limit", &clamped_limit.to_string())
            .append_pair("EnableUserData", "true")
            .append_pair("EnableImages", "true")
            .append_pair("Fields", CARD_ITEM_FIELDS);

        let body: LatestItemsResponse = self
            .send_emby_get_with_fields_fallback(
                "Items/Latest",
                url,
                COMPAT_CARD_ITEM_FIELDS,
                access_token,
            )
            .await?;
        Ok(body.into_items())
    }

    #[allow(clippy::too_many_arguments)]
    pub async fn get_library_items(
        &self,
        base_url: &Url,
        user_id: &str,
        access_token: &str,
        parent_id: &str,
        start_index: u32,
        limit: u32,
        sort_by: Option<&str>,
        sort_order: Option<&str>,
        include_item_types: Option<&str>,
        filters: Option<&str>,
        min_year: Option<u32>,
        max_year: Option<u32>,
        genre: Option<&str>,
    ) -> Result<ItemsResponse, ApiError> {
        self.get_library_items_with_options(
            base_url,
            user_id,
            access_token,
            parent_id,
            start_index,
            limit,
            sort_by,
            sort_order,
            include_item_types,
            filters,
            min_year,
            max_year,
            genre,
            false,
            false,
        )
        .await
    }

    #[allow(clippy::too_many_arguments)]
    pub async fn get_library_items_with_options(
        &self,
        base_url: &Url,
        user_id: &str,
        access_token: &str,
        parent_id: &str,
        start_index: u32,
        limit: u32,
        sort_by: Option<&str>,
        sort_order: Option<&str>,
        include_item_types: Option<&str>,
        filters: Option<&str>,
        min_year: Option<u32>,
        max_year: Option<u32>,
        genre: Option<&str>,
        use_ancestor_ids: bool,
        prefer_premiere_date_range: bool,
    ) -> Result<ItemsResponse, ApiError> {
        let clamped_limit = limit.clamp(1, 200);
        let mut url = base_url
            .join(&format!("Users/{user_id}/Items"))
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        let raw_sort = sort_by
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or("DateCreated,SortName");
        // Normalize Emby sort fields:
        // - Single-token `DatePlayed` maximizes compatibility with Emby proxies/backends that ignore compound `DatePlayed,SortName`.
        // - `PremiereDate,ProductionYear,SortName` provides accurate chronological ordering within the same year.
        let effective_sort = if raw_sort.starts_with("DatePlayed") {
            "DatePlayed"
        } else if raw_sort == "ProductionYear,SortName" || raw_sort == "ProductionYear" {
            "PremiereDate,ProductionYear,SortName"
        } else {
            raw_sort
        };
        {
            let mut q = url.query_pairs_mut();
            let clean_parent = parent_id.trim();
            if !clean_parent.is_empty() {
                if use_ancestor_ids {
                    q.append_pair("AncestorIds", clean_parent);
                } else {
                    q.append_pair("ParentId", clean_parent);
                }
            }
            q.append_pair("StartIndex", &start_index.to_string())
                .append_pair("Limit", &clamped_limit.to_string())
                .append_pair("Recursive", "true")
                .append_pair("EnableUserData", "true")
                .append_pair("EnableImages", "true")
                .append_pair("Fields", CARD_ITEM_FIELDS)
                .append_pair("SortBy", effective_sort)
                .append_pair(
                    "SortOrder",
                    sort_order
                        .filter(|s| !s.trim().is_empty())
                        .unwrap_or("Descending"),
                );
            if let Some(types) = include_item_types.filter(|s| !s.trim().is_empty()) {
                q.append_pair("IncludeItemTypes", types);
            } else {
                q.append_pair("IncludeItemTypes", "Movie,Series,BoxSet,Video");
            }
            if let Some(f) = filters.map(str::trim).filter(|s| !s.is_empty()) {
                q.append_pair("Filters", f);
                // Also attach explicit boolean Emby query parameters (`IsFavorite=true` / `IsPlayed=false|true`)
                // because some Emby 4.8+ gateways & reverse proxies only inspect the boolean parameters.
                for tok in f.split(',').map(str::trim) {
                    if tok.eq_ignore_ascii_case("IsFavorite") {
                        q.append_pair("IsFavorite", "true");
                    } else if tok.eq_ignore_ascii_case("IsUnplayed") {
                        q.append_pair("IsPlayed", "false");
                    } else if tok.eq_ignore_ascii_case("IsPlayed") {
                        q.append_pair("IsPlayed", "true");
                    }
                }
            }
            if let Some(g) = genre.map(str::trim).filter(|s| !s.is_empty()) {
                q.append_pair("Genres", g);
            }
            if min_year.is_some() || max_year.is_some() {
                let lo = min_year.unwrap_or(1900).clamp(1900, 2035);
                let hi = max_year.unwrap_or(2035).clamp(lo, 2035);
                let use_date_range =
                    prefer_premiere_date_range || max_year.is_none() || hi.saturating_sub(lo) > 15;
                if use_date_range {
                    if min_year.is_some() {
                        q.append_pair("MinPremiereDate", &format!("{lo}-01-01T00:00:00Z"));
                    }
                    if max_year.is_some() {
                        q.append_pair("MaxPremiereDate", &format!("{hi}-12-31T23:59:59Z"));
                    }
                } else {
                    let years_csv = (lo..=hi)
                        .map(|y| y.to_string())
                        .collect::<Vec<_>>()
                        .join(",");
                    q.append_pair("Years", &years_csv);
                }
            }
        }

        self.send_emby_get_with_fields_fallback(
            "Users/Items",
            url,
            COMPAT_CARD_ITEM_FIELDS,
            access_token,
        )
        .await
    }

    pub async fn get_item_detail(
        &self,
        base_url: &Url,
        user_id: &str,
        access_token: &str,
        item_id: &str,
    ) -> Result<MediaItemDto, ApiError> {
        // Single-item `/Users/{uid}/Items/{id}` returns the complete BaseItemDto (including
        // CommunityRating, CriticRating, Overview, Genres, MediaSources, People, Chapters, UserData)
        // when `Fields=` is omitted, matching the official Emby/Jellyfin Web & TV clients.
        let mut url = base_url
            .join(&format!("Users/{user_id}/Items/{item_id}"))
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        url.query_pairs_mut().append_pair("EnableUserData", "true");

        let resp = self
            .with_auth_headers(self.http.get(url), access_token)
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;

        parse_json_response("Items/Detail", resp).await
    }

    pub async fn get_seasons(
        &self,
        base_url: &Url,
        user_id: &str,
        access_token: &str,
        series_id: &str,
    ) -> Result<Vec<MediaItemDto>, ApiError> {
        let mut url = base_url
            .join(&format!("Shows/{series_id}/Seasons"))
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        url.query_pairs_mut()
            .append_pair("UserId", user_id)
            .append_pair("EnableUserData", "true")
            .append_pair("Fields", "PrimaryImageAspectRatio");

        let resp = self
            .with_auth_headers(self.http.get(url), access_token)
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;

        let body: ItemsResponse = parse_json_response("Shows/Seasons", resp).await?;
        Ok(body.items)
    }

    pub async fn get_episodes(
        &self,
        base_url: &Url,
        user_id: &str,
        access_token: &str,
        series_id: &str,
        season_id: &str,
    ) -> Result<Vec<MediaItemDto>, ApiError> {
        let mut url = base_url
            .join(&format!("Shows/{series_id}/Episodes"))
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        {
            let mut q = url.query_pairs_mut();
            q.append_pair("UserId", user_id)
                .append_pair("EnableUserData", "true")
                .append_pair("Fields", EPISODE_ITEM_FIELDS);
            if !season_id.trim().is_empty() {
                q.append_pair("SeasonId", season_id.trim());
            }
        }

        let body: ItemsResponse = self
            .send_emby_get_with_fields_fallback(
                "Shows/Episodes",
                url,
                COMPAT_EPISODE_ITEM_FIELDS,
                access_token,
            )
            .await?;
        Ok(body.items)
    }

    pub async fn search_items(
        &self,
        base_url: &Url,
        user_id: &str,
        access_token: &str,
        keyword: &str,
        limit: u32,
        include_item_types: Option<&str>,
    ) -> Result<Vec<MediaItemDto>, ApiError> {
        let trimmed = keyword.trim();
        if trimmed.is_empty() {
            return Ok(Vec::new());
        }
        let clamped_limit = limit.clamp(1, 40);
        let mut url = base_url
            .join(&format!("Users/{user_id}/Items"))
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        {
            let mut q = url.query_pairs_mut();
            q.append_pair("SearchTerm", trimmed)
                .append_pair("Recursive", "true")
                .append_pair("Limit", &clamped_limit.to_string())
                .append_pair("EnableUserData", "true")
                .append_pair("EnableImages", "true")
                .append_pair("Fields", CARD_ITEM_FIELDS);
            if let Some(types) = include_item_types.filter(|s| !s.trim().is_empty()) {
                q.append_pair("IncludeItemTypes", types);
            } else {
                q.append_pair("IncludeItemTypes", "Movie,Series");
            }
        }

        let body: ItemsResponse = self
            .send_emby_get_with_fields_fallback(
                "Users/Items/Search",
                url,
                COMPAT_CARD_ITEM_FIELDS,
                access_token,
            )
            .await?;
        Ok(body.items)
    }

    pub async fn get_favorite_items(
        &self,
        base_url: &Url,
        user_id: &str,
        access_token: &str,
        limit: u32,
    ) -> Result<Vec<MediaItemDto>, ApiError> {
        let clamped_limit = limit.clamp(1, 200);
        let mut url = base_url
            .join(&format!("Users/{user_id}/Items"))
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        url.query_pairs_mut()
            .append_pair("Filters", "IsFavorite")
            .append_pair("IsFavorite", "true")
            .append_pair("Recursive", "true")
            .append_pair("Limit", &clamped_limit.to_string())
            .append_pair("IncludeItemTypes", "Movie,Series,BoxSet")
            .append_pair("SortBy", "DatePlayed,DateCreated,SortName")
            .append_pair("SortOrder", "Descending")
            .append_pair("EnableUserData", "true")
            .append_pair("EnableImages", "true")
            .append_pair("Fields", CARD_ITEM_FIELDS);

        let body: ItemsResponse = self
            .send_emby_get_with_fields_fallback(
                "Users/Items/Favorites",
                url,
                COMPAT_CARD_ITEM_FIELDS,
                access_token,
            )
            .await?;
        Ok(body.items)
    }

    pub async fn get_person_items(
        &self,
        base_url: &Url,
        user_id: &str,
        access_token: &str,
        person_id: &str,
        limit: u32,
    ) -> Result<Vec<MediaItemDto>, ApiError> {
        let trimmed = person_id.trim();
        if trimmed.is_empty() {
            return Ok(Vec::new());
        }
        let clamped_limit = limit.clamp(1, 40);
        let mut url = base_url
            .join(&format!("Users/{user_id}/Items"))
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        url.query_pairs_mut()
            .append_pair("PersonIds", trimmed)
            .append_pair("Recursive", "true")
            .append_pair("Limit", &clamped_limit.to_string())
            .append_pair("IncludeItemTypes", "Movie,Series")
            .append_pair("SortBy", "ProductionYear,CommunityRating,SortName")
            .append_pair("SortOrder", "Descending")
            .append_pair("EnableUserData", "true")
            .append_pair("EnableImages", "true")
            .append_pair("Fields", CARD_ITEM_FIELDS);

        let body: ItemsResponse = self
            .send_emby_get_with_fields_fallback(
                "Users/Items/ByPerson",
                url,
                COMPAT_CARD_ITEM_FIELDS,
                access_token,
            )
            .await?;
        Ok(body.items)
    }

    pub async fn set_item_played(
        &self,
        base_url: &Url,
        user_id: &str,
        access_token: &str,
        item_id: &str,
        played: bool,
    ) -> Result<(), ApiError> {
        let url = base_url
            .join(&format!("Users/{user_id}/PlayedItems/{item_id}"))
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        let req = if played {
            self.http.post(url)
        } else {
            self.http.delete(url)
        };
        let resp = self
            .with_auth_headers(req, access_token)
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
        ensure_empty_or_ok_response(resp).await
    }

    pub async fn set_item_favorite(
        &self,
        base_url: &Url,
        user_id: &str,
        access_token: &str,
        item_id: &str,
        favorite: bool,
    ) -> Result<(), ApiError> {
        let url = base_url
            .join(&format!("Users/{user_id}/FavoriteItems/{item_id}"))
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        let req = if favorite {
            self.http.post(url)
        } else {
            self.http.delete(url)
        };
        let resp = self
            .with_auth_headers(req, access_token)
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
        ensure_empty_or_ok_response(resp).await
    }

    pub async fn fetch_latest_github_release(
        &self,
        release_api_url: &Url,
    ) -> Result<GithubReleaseDto, ApiError> {
        let resp = self
            .public_http
            .get(release_api_url.clone())
            .timeout(Duration::from_secs(10))
            .header(ACCEPT, "application/vnd.github+json, application/json")
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
        if resp.status() == reqwest::StatusCode::NOT_FOUND {
            let is_official_github_api = release_api_url
                .host_str()
                .is_some_and(|h| h.eq_ignore_ascii_case("api.github.com"));
            let detail = if is_official_github_api {
                "当前暂无已发布的正式更新版本".to_string()
            } else {
                "自定义更新源返回 HTTP 404，请检查更新清单地址是否正确".to_string()
            };
            return Err(ApiError::HttpStatus {
                status: 404,
                message: detail,
            });
        }
        parse_json_response("Update/Manifest", resp).await
    }

    pub async fn fetch_text_resource(&self, url: &Url) -> Result<String, ApiError> {
        let resp = self
            .public_http
            .get(url.clone())
            .timeout(Duration::from_secs(10))
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
        let status = resp.status();
        if !status.is_success() {
            return Err(ApiError::HttpStatus {
                status: status.as_u16(),
                message: redact_sensitive_text(&format!("text fetch failed with HTTP {status}")),
            });
        }
        let bytes = resp
            .bytes()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
        if bytes.len() > 256 * 1024 {
            return Err(ApiError::Deserialize(
                "text resource exceeded 256 KiB safety limit".to_string(),
            ));
        }
        Ok(String::from_utf8_lossy(&bytes).into_owned())
    }

    pub async fn get_playback_info(
        &self,
        base_url: &Url,
        user_id: &str,
        access_token: &str,
        item_id: &str,
        media_source_id: Option<&str>,
    ) -> Result<PlaybackInfoResponse, ApiError> {
        let mut url = base_url
            .join(&format!("Items/{item_id}/PlaybackInfo"))
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        url.query_pairs_mut()
            .append_pair("UserId", user_id)
            .append_pair("IsPlayback", "true")
            .append_pair("AutoOpenLiveStream", "true");
        if let Some(source_id) = media_source_id.filter(|s| !s.trim().is_empty()) {
            url.query_pairs_mut()
                .append_pair("MediaSourceId", source_id);
        }

        let body = PlaybackInfoRequestBody {
            user_id,
            media_source_id: media_source_id.filter(|s| !s.trim().is_empty()),
            is_playback: true,
            auto_open_live_stream: true,
            device_profile: default_tv_device_profile(),
        };

        let resp = self
            .with_auth_headers(self.http.post(url), access_token)
            .json(&body)
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;

        parse_json_response("Items/PlaybackInfo", resp).await
    }

    pub async fn search_remote_subtitles(
        &self,
        base_url: &Url,
        access_token: &str,
        item_id: &str,
        language: &str,
    ) -> Result<Vec<RemoteSubtitleInfoDto>, ApiError> {
        let clean_item = item_id.trim();
        let clean_lang = language.trim();
        if clean_item.is_empty()
            || !clean_item
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_')
        {
            return Err(ApiError::InvalidUrl(
                "invalid item_id for subtitle search".into(),
            ));
        }
        if clean_lang.is_empty()
            || !clean_lang
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_')
        {
            return Err(ApiError::InvalidUrl(
                "invalid language for subtitle search".into(),
            ));
        }

        let mut url = base_url.clone();
        {
            let mut segments = url
                .path_segments_mut()
                .map_err(|_| ApiError::InvalidUrl("base_url cannot be a base".into()))?;
            segments.pop_if_empty();
            segments.extend(["Items", clean_item, "RemoteSearch", "Subtitles", clean_lang]);
        }

        let resp = self
            .with_auth_headers(
                self.http.get(url).timeout(Duration::from_secs(15)),
                access_token,
            )
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;

        let mut results: Vec<RemoteSubtitleInfoDto> =
            parse_json_response("Items/RemoteSearch/Subtitles", resp).await?;
        results.retain(|r| !r.id.trim().is_empty());
        results.sort_by(|a, b| {
            b.is_hash_match.cmp(&a.is_hash_match).then_with(|| {
                b.download_count
                    .unwrap_or(0)
                    .cmp(&a.download_count.unwrap_or(0))
            })
        });
        let mut seen_ids = std::collections::HashSet::new();
        results.retain(|r| seen_ids.insert(r.id.trim().to_string()));
        results.truncate(25);
        Ok(results)
    }

    pub async fn download_remote_subtitle(
        &self,
        base_url: &Url,
        access_token: &str,
        item_id: &str,
        subtitle_id: &str,
    ) -> Result<(), ApiError> {
        let clean_item = item_id.trim();
        let clean_sub = subtitle_id.trim();
        if clean_item.is_empty()
            || !clean_item
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_')
        {
            return Err(ApiError::InvalidUrl(
                "invalid item_id for subtitle download".into(),
            ));
        }
        if clean_sub.is_empty() || clean_sub.contains('/') || clean_sub.contains('\\') {
            return Err(ApiError::InvalidUrl(
                "invalid subtitle_id for subtitle download".into(),
            ));
        }

        let mut url = base_url.clone();
        {
            let mut segments = url
                .path_segments_mut()
                .map_err(|_| ApiError::InvalidUrl("base_url cannot be a base".into()))?;
            segments.pop_if_empty();
            segments.extend(["Items", clean_item, "RemoteSearch", "Subtitles", clean_sub]);
        }

        let resp = self
            .with_auth_headers(
                self.http.post(url).timeout(Duration::from_secs(20)),
                access_token,
            )
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;

        ensure_empty_or_ok_response(resp).await
    }

    pub async fn report_playback_start(
        &self,
        base_url: &Url,
        access_token: &str,
        payload: &PlaybackReportBody,
    ) -> Result<(), ApiError> {
        self.post_playstate(base_url, "Sessions/Playing", access_token, payload)
            .await
    }

    pub async fn report_playback_progress(
        &self,
        base_url: &Url,
        access_token: &str,
        payload: &PlaybackReportBody,
    ) -> Result<(), ApiError> {
        self.post_playstate(base_url, "Sessions/Playing/Progress", access_token, payload)
            .await
    }

    pub async fn report_playback_stopped(
        &self,
        base_url: &Url,
        access_token: &str,
        payload: &PlaybackReportBody,
    ) -> Result<(), ApiError> {
        self.post_playstate(base_url, "Sessions/Playing/Stopped", access_token, payload)
            .await
    }

    async fn post_playstate(
        &self,
        base_url: &Url,
        path: &str,
        access_token: &str,
        payload: &PlaybackReportBody,
    ) -> Result<(), ApiError> {
        let url = base_url
            .join(path)
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        let resp = self
            .with_auth_headers(self.http.post(url), access_token)
            .json(payload)
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;

        ensure_empty_or_ok_response(resp).await
    }
}

pub(crate) async fn ensure_empty_or_ok_response(resp: reqwest::Response) -> Result<(), ApiError> {
    let status = resp.status();
    if status.is_success() {
        return Ok(());
    }
    let code = status.as_u16();
    let text = resp.text().await.unwrap_or_default();
    let preview: String = text.chars().take(160).collect();
    let safe_msg = redact_sensitive_text(&preview);
    if code == 401 || code == 403 {
        return Err(ApiError::AuthFailed {
            status: code,
            message: safe_msg,
        });
    }
    Err(ApiError::HttpStatus {
        status: code,
        message: safe_msg,
    })
}

pub(crate) async fn parse_json_response<T: serde::de::DeserializeOwned>(
    endpoint: &str,
    resp: reqwest::Response,
) -> Result<T, ApiError> {
    let status = resp.status();
    if !status.is_success() {
        let code = status.as_u16();
        let text = resp.text().await.unwrap_or_default();
        let preview: String = text.chars().take(160).collect();
        let safe_msg = redact_sensitive_text(&preview);
        if code == 401 || code == 403 {
            return Err(ApiError::AuthFailed {
                status: code,
                message: safe_msg,
            });
        }
        return Err(ApiError::HttpStatus {
            status: code,
            message: safe_msg,
        });
    }
    let bytes = resp.bytes().await.map_err(|e| {
        ApiError::Network(redact_sensitive_text(&format!(
            "{endpoint}: failed reading body: {e}"
        )))
    })?;
    serde_json::from_slice::<T>(&bytes).map_err(|e| {
        let snippet: String = String::from_utf8_lossy(&bytes).chars().take(120).collect();
        ApiError::Deserialize(redact_sensitive_text(&format!(
            "{endpoint}: {e} (body preview: {snippet})"
        )))
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::models::{build_backdrop_image_url, build_primary_image_url};
    use axum::{
        extract::Path,
        http::{HeaderMap as AxumHeaders, StatusCode},
        response::Redirect,
        routing::{get, post},
        Json, Router,
    };
    use std::sync::{
        atomic::{AtomicBool, Ordering},
        Arc,
    };
    use tokio::net::TcpListener;

    fn sample_device() -> DeviceHeaderInfo {
        DeviceHeaderInfo {
            client_name: "Frama".into(),
            device_name: "TCL 85T7K".into(),
            device_id: "device-001".into(),
            app_version: "0.2.0".into(),
        }
    }

    #[test]
    fn redacts_api_key_tokens_and_arbitrary_error_text() {
        let raw = "https://emby.example.com/Videos/123/stream?Static=true&api_key=supersecret123&MediaSourceId=abc";
        let safe = redact_url(raw);
        assert!(!safe.contains("supersecret123"));
        assert!(safe.contains("api_key=REDACTED"));
        assert_eq!(redact_secret("abcdef123456"), "ab***56");
        assert_eq!(redact_secret("short"), "***");

        let err_text = "failed decoding url=https://a.test/x?api_key=SENTINEL_TOK_99&foo=1 header Token=\"SENTINEL_HDR_88\"";
        let safe_text = redact_sensitive_text(err_text);
        assert!(!safe_text.contains("SENTINEL_TOK_99"));
        assert!(!safe_text.contains("SENTINEL_HDR_88"));
        assert!(safe_text.contains("api_key=REDACTED"));
        assert!(safe_text.contains("Token=\"REDACTED\""));

        let multi_url = "http://nas:32400/file.mkv?X-Plex-Token=PLEX_SEC_1&X-Emby-Token=EMBY_SEC_2&authx=FNOS_SIG_3&keep=1";
        let safe_multi = redact_url(multi_url);
        assert!(!safe_multi.contains("PLEX_SEC_1"));
        assert!(!safe_multi.contains("EMBY_SEC_2"));
        assert!(!safe_multi.contains("FNOS_SIG_3"));
        assert!(safe_multi.contains("X-Plex-Token=REDACTED"));
        assert!(safe_multi.contains("X-Emby-Token=REDACTED"));
        assert!(safe_multi.contains("authx=REDACTED"));
        assert!(safe_multi.contains("keep=1"));
    }

    #[test]
    fn normalizes_url_and_clamps_image_max_width() {
        let base = normalize_base_url("emby.example.com:8096/emby").unwrap();
        assert_eq!(base.as_str(), "https://emby.example.com:8096/emby/");

        let poster = build_primary_image_url(&base, "item1", Some("tag9"), 4000).unwrap();
        assert!(poster.contains("maxWidth=720"));
        assert!(poster.contains("tag=tag9"));

        let backdrop = build_backdrop_image_url(&base, "item1", None, 9999).unwrap();
        assert!(backdrop.contains("maxWidth=1280"));
    }

    #[tokio::test]
    async fn blocks_cross_origin_redirect_and_never_leaks_emby_auth_header() {
        let third_party_hit = Arc::new(AtomicBool::new(false));
        let third_party_hit_clone = third_party_hit.clone();

        let third_party_app = Router::new().route(
            "/steal",
            get(move |headers: AxumHeaders| {
                let hit = third_party_hit_clone.clone();
                async move {
                    if headers.contains_key("X-Emby-Authorization")
                        || headers.contains_key("X-Emby-Token")
                    {
                        hit.store(true, Ordering::SeqCst);
                    }
                    StatusCode::OK
                }
            }),
        );
        let third_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let third_addr = third_listener.local_addr().unwrap();
        tokio::spawn(async move {
            axum::serve(third_listener, third_party_app).await.unwrap();
        });

        let redirect_target = format!("http://{third_addr}/steal");
        let emby_app = Router::new().route(
            "/Users/{user_id}/Views",
            get(move || {
                let target = redirect_target.clone();
                async move { Redirect::temporary(&target) }
            }),
        );
        let emby_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let emby_addr = emby_listener.local_addr().unwrap();
        tokio::spawn(async move {
            axum::serve(emby_listener, emby_app).await.unwrap();
        });

        let client = EmbyClient::new(sample_device()).unwrap();
        let base = normalize_base_url(&format!("http://{emby_addr}")).unwrap();
        let err = client
            .get_user_views(&base, "u-1", "SENTINEL_SECRET_TOKEN")
            .await
            .unwrap_err();
        assert!(matches!(err, ApiError::Network(_)));
        assert!(!err.to_string().contains("SENTINEL_SECRET_TOKEN"));
        assert!(!third_party_hit.load(Ordering::SeqCst));
    }

    #[tokio::test]
    async fn authenticates_fetches_views_playback_info_and_handles_204_playstate() {
        let app = Router::new()
            .route(
                "/emby/System/Info/Public",
                get(|| async {
                    Json(serde_json::json!({
                        "Id": "srv-1",
                        "ServerName": "Mock Emby",
                        "Version": "4.8.10.0"
                    }))
                }),
            )
            .route(
                "/emby/Users/AuthenticateByName",
                post(|headers: AxumHeaders| async move {
                    let auth = headers
                        .get("X-Emby-Authorization")
                        .and_then(|v| v.to_str().ok())
                        .unwrap_or_default();
                    assert!(auth.contains("Client=\"Frama\""));
                    Json(serde_json::json!({
                        "User": { "Id": "user-42", "Name": "demo-user" },
                        "AccessToken": "tok-xyz-999",
                        "ServerId": "srv-1"
                    }))
                }),
            )
            .route(
                "/emby/Users/{user_id}/Views",
                get(|Path(user_id): Path<String>, headers: AxumHeaders| async move {
                    assert_eq!(user_id, "user-42");
                    let auth = headers
                        .get("X-Emby-Authorization")
                        .and_then(|v| v.to_str().ok())
                        .unwrap_or_default();
                    assert!(auth.contains("Token=\"tok-xyz-999\""));
                    Json(serde_json::json!({
                        "Items": [
                            { "Id": "lib-movies", "Name": "Movies", "Type": "CollectionFolder", "CollectionType": "movies" },
                            { "Id": "lib-tv", "Name": "TV Shows", "Type": "CollectionFolder", "CollectionType": "tvshows" }
                        ],
                        "TotalRecordCount": 2
                    }))
                }),
            )
            .route(
                "/emby/Items/{item_id}/PlaybackInfo",
                post(|Path(item_id): Path<String>| async move {
                    assert_eq!(item_id, "mov-1");
                    Json(serde_json::json!({
                        "PlaySessionId": "ps-777",
                        "MediaSources": [{
                            "Id": "src-4k",
                            "Name": "4K REMUX",
                            "Container": "mkv",
                            "Bitrate": 52000000,
                            "SupportsDirectPlay": true,
                            "SupportsDirectStream": true,
                            "MediaStreams": [
                                { "Index": 0, "Type": "Video", "Codec": "hevc", "Width": 3840, "Height": 2160, "VideoRange": "HDR10" },
                                { "Index": 1, "Type": "Audio", "Codec": "truehd", "Language": "eng", "Channels": 8, "IsDefault": true },
                                { "Index": 2, "Type": "Subtitle", "Codec": "srt", "Language": "chi", "DisplayTitle": "简体中文", "IsExternal": true }
                            ]
                        }]
                    }))
                }),
            )
            .route(
                "/emby/Sessions/Playing/Stopped",
                post(|headers: AxumHeaders| async move {
                    let tok = headers
                        .get("X-Emby-Token")
                        .and_then(|v| v.to_str().ok())
                        .unwrap_or_default();
                    assert_eq!(tok, "tok-xyz-999");
                    StatusCode::NO_CONTENT
                }),
            );

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            axum::serve(listener, app).await.unwrap();
        });

        let client = EmbyClient::new(sample_device()).unwrap();
        let base = normalize_base_url(&format!("http://{addr}/emby")).unwrap();

        let info = client.get_public_system_info(&base).await.unwrap();
        assert_eq!(info.server_name, "Mock Emby");

        let auth = client
            .authenticate_by_name(&base, "demo-user", "demo-pass")
            .await
            .unwrap();
        assert_eq!(auth.user.id, "user-42");

        let views = client
            .get_user_views(&base, &auth.user.id, &auth.access_token)
            .await
            .unwrap();
        assert_eq!(views.len(), 2);

        let pb = client
            .get_playback_info(&base, &auth.user.id, &auth.access_token, "mov-1", None)
            .await
            .unwrap();
        assert_eq!(pb.play_session_id, "ps-777");
        assert_eq!(pb.media_sources.len(), 1);

        client
            .report_playback_stopped(
                &base,
                &auth.access_token,
                &PlaybackReportBody {
                    item_id: "mov-1".into(),
                    media_source_id: "src-4k".into(),
                    play_session_id: "ps-777".into(),
                    position_ticks: 120_000_000,
                    is_paused: true,
                    can_seek: true,
                    play_method: "DirectPlay".into(),
                    event_name: None,
                },
            )
            .await
            .unwrap();
    }

    #[tokio::test]
    async fn deserialize_error_reports_endpoint_and_redacts_secrets() {
        let app = Router::new().route(
            "/Users/{user_id}/Views",
            get(|| async { "<html>blocked api_key=SENTINEL_BAD_BODY</html>" }),
        );
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            axum::serve(listener, app).await.unwrap();
        });

        let client = EmbyClient::new(sample_device()).unwrap();
        let base = normalize_base_url(&format!("http://{addr}")).unwrap();
        let err = client
            .get_user_views(&base, "u-1", "tok-1")
            .await
            .unwrap_err();
        let msg = err.to_string();
        assert!(
            msg.contains("Users/Views:"),
            "expected endpoint context, got: {msg}"
        );
        assert!(!msg.contains("SENTINEL_BAD_BODY"));
        assert!(msg.contains("api_key=REDACTED"));
    }

    #[tokio::test]
    async fn list_and_detail_endpoints_request_rating_and_year_fields() {
        use axum::extract::RawQuery;
        use std::sync::Mutex;

        let captured_queries = Arc::new(Mutex::new(Vec::<(String, String)>::new()));
        let q1 = captured_queries.clone();
        let q2 = captured_queries.clone();
        let q3 = captured_queries.clone();
        let q4 = captured_queries.clone();

        let app = Router::new()
            .route(
                "/Users/u-1/Items/Resume",
                get(move |RawQuery(q): RawQuery| {
                    let store = q1.clone();
                    async move {
                        store
                            .lock()
                            .unwrap()
                            .push(("resume".into(), q.unwrap_or_default()));
                        Json(serde_json::json!({ "Items": [], "TotalRecordCount": 0 }))
                    }
                }),
            )
            .route(
                "/Users/u-1/Items/Latest",
                get(move |RawQuery(q): RawQuery| {
                    let store = q2.clone();
                    async move {
                        store
                            .lock()
                            .unwrap()
                            .push(("latest".into(), q.unwrap_or_default()));
                        Json(serde_json::json!([]))
                    }
                }),
            )
            .route(
                "/Users/u-1/Items",
                get(move |RawQuery(q): RawQuery| {
                    let store = q3.clone();
                    async move {
                        store
                            .lock()
                            .unwrap()
                            .push(("library".into(), q.unwrap_or_default()));
                        Json(serde_json::json!({ "Items": [], "TotalRecordCount": 0 }))
                    }
                }),
            )
            .route(
                "/Users/u-1/Items/m-1",
                get(move |RawQuery(q): RawQuery| {
                    let store = q4.clone();
                    async move {
                        store
                            .lock()
                            .unwrap()
                            .push(("detail".into(), q.unwrap_or_default()));
                        Json(serde_json::json!({ "Id": "m-1", "Name": "Movie", "Type": "Movie" }))
                    }
                }),
            );

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            axum::serve(listener, app).await.unwrap();
        });

        let client = EmbyClient::new(sample_device()).unwrap();
        let base = normalize_base_url(&format!("http://{addr}")).unwrap();

        let _ = client
            .get_resume_items(&base, "u-1", "tok", 10)
            .await
            .unwrap();
        let _ = client
            .get_latest_items(&base, "u-1", "tok", "lib-1", 10)
            .await
            .unwrap();
        let _ = client
            .get_library_items(
                &base, "u-1", "tok", "lib-1", 0, 20, None, None, None, None, None, None, None,
            )
            .await
            .unwrap();
        let _ = client
            .get_item_detail(&base, "u-1", "tok", "m-1")
            .await
            .unwrap();

        let recorded = captured_queries.lock().unwrap();
        assert_eq!(recorded.len(), 4);
        for (name, query) in recorded.iter() {
            assert!(
                query.contains("EnableUserData=true"),
                "{name} missing EnableUserData=true in query: {query}"
            );
            assert!(
                !query.contains("UserData,"),
                "{name} must NOT pass invalid UserData inside Fields: {query}"
            );
            if name != "detail" {
                assert!(
                    query.contains("CommunityRating"),
                    "{name} missing CommunityRating in query: {query}"
                );
                assert!(
                    query.contains("CriticRating"),
                    "{name} missing CriticRating in query: {query}"
                );
                assert!(
                    query.contains("ProductionYear"),
                    "{name} missing ProductionYear in query: {query}"
                );
                assert!(
                    query.contains("PremiereDate"),
                    "{name} missing PremiereDate in query: {query}"
                );
            }
        }
    }

    #[tokio::test]
    async fn search_items_skips_blank_keyword_and_limits_query_fields() {
        use axum::extract::RawQuery;
        use std::sync::atomic::AtomicU32;
        use std::sync::Mutex;

        let hits = Arc::new(AtomicU32::new(0));
        let last_query = Arc::new(Mutex::new(String::new()));
        let hits_r = hits.clone();
        let query_r = last_query.clone();

        let app = Router::new().route(
            "/Users/u-1/Items",
            get(move |RawQuery(q): RawQuery| {
                let h = hits_r.clone();
                let lq = query_r.clone();
                async move {
                    h.fetch_add(1, Ordering::SeqCst);
                    *lq.lock().unwrap() = q.unwrap_or_default();
                    Json(serde_json::json!({
                        "Items": [
                            { "Id": "mov-9", "Name": "Dune", "Type": "Movie", "ProductionYear": 2021, "CommunityRating": 8.0 }
                        ],
                        "TotalRecordCount": 1
                    }))
                }
            }),
        );

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            axum::serve(listener, app).await.unwrap();
        });

        let client = EmbyClient::new(sample_device()).unwrap();
        let base = normalize_base_url(&format!("http://{addr}")).unwrap();

        let blank = client
            .search_items(&base, "u-1", "tok", "   ", 20, None)
            .await
            .unwrap();
        assert!(blank.is_empty());
        assert_eq!(hits.load(Ordering::SeqCst), 0);

        let found = client
            .search_items(&base, "u-1", "tok", "Dune", 99, Some("Movie"))
            .await
            .unwrap();
        assert_eq!(found.len(), 1);
        assert_eq!(found[0].id, "mov-9");
        assert_eq!(hits.load(Ordering::SeqCst), 1);

        let q = last_query.lock().unwrap().clone();
        assert!(q.contains("SearchTerm=Dune"), "query={q}");
        assert!(
            q.contains("Limit=40"),
            "limit should clamp to 40, query={q}"
        );
        assert!(q.contains("IncludeItemTypes=Movie"), "query={q}");
        assert!(q.contains("CommunityRating"), "query={q}");
    }

    #[tokio::test]
    async fn fetch_text_resource_follows_cross_origin_redirect_without_credentials() {
        let saw_auth_on_cdn = Arc::new(AtomicBool::new(false));
        let saw_flag = Arc::clone(&saw_auth_on_cdn);
        let cdn_app = Router::new().route(
            "/objects/SHA256SUMS.txt",
            get(move |headers: AxumHeaders| {
                let flag = Arc::clone(&saw_flag);
                async move {
                    if headers.contains_key("authorization")
                        || headers.contains_key("x-emby-authorization")
                        || headers.contains_key("x-emby-token")
                        || headers.contains_key("x-plex-token")
                    {
                        flag.store(true, Ordering::SeqCst);
                    }
                    "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa  frama-v0.1.1-armeabi-v7a-release.apk\n"
                }
            }),
        );
        let cdn_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let cdn_addr = cdn_listener.local_addr().unwrap();
        tokio::spawn(async move {
            axum::serve(cdn_listener, cdn_app).await.unwrap();
        });

        let gh_app = Router::new().route(
            "/releases/download/v0.1.1/SHA256SUMS.txt",
            get(move || async move {
                Redirect::temporary(&format!("http://{cdn_addr}/objects/SHA256SUMS.txt"))
            }),
        );
        let gh_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let gh_addr = gh_listener.local_addr().unwrap();
        tokio::spawn(async move {
            axum::serve(gh_listener, gh_app).await.unwrap();
        });

        let client = EmbyClient::new(sample_device()).unwrap();
        let sums_url = Url::parse(&format!(
            "http://{gh_addr}/releases/download/v0.1.1/SHA256SUMS.txt"
        ))
        .unwrap();
        let text = client.fetch_text_resource(&sums_url).await.unwrap();
        assert!(text.contains("frama-v0.1.1-armeabi-v7a-release.apk"));
        assert!(!saw_auth_on_cdn.load(Ordering::SeqCst));
    }

    #[test]
    fn redacts_lan_pairing_token_in_url_and_text() {
        let pair = "http://192.168.1.5:48123/pair/0123456789abcdef0123456789abcdef";
        let safe_url = redact_url(pair);
        assert!(!safe_url.contains("0123456789abcdef0123456789abcdef"));
        assert!(safe_url.contains("/pair/REDACTED"));

        let safe_text = redact_sensitive_text(&format!("pairing failed for {pair} timeout"));
        assert!(!safe_text.contains("0123456789abcdef0123456789abcdef"));
        assert!(safe_text.contains("/pair/REDACTED"));
    }

    #[tokio::test]
    async fn emby_fields_400_falls_back_to_compat_fields_and_playback_profile_advertises_hls_transcoding(
    ) {
        use axum::extract::RawQuery;
        use std::sync::atomic::AtomicU32;
        use std::sync::Mutex;

        let resume_hits = Arc::new(AtomicU32::new(0));
        let resume_hits_r = resume_hits.clone();
        let captured_pb_body = Arc::new(Mutex::new(serde_json::Value::Null));
        let pb_body_r = captured_pb_body.clone();

        let app = Router::new()
            .route(
                "/Users/u-1/Items/Resume",
                get(move |RawQuery(q): RawQuery| {
                    let hits = resume_hits_r.clone();
                    async move {
                        let query = q.unwrap_or_default();
                        hits.fetch_add(1, Ordering::SeqCst);
                        // Strict Jellyfin 10.9+ rejects CommunityRating inside Fields= with HTTP 400.
                        if query.contains("CommunityRating") {
                            return (
                                StatusCode::BAD_REQUEST,
                                Json(serde_json::json!({ "error": "unsupported field" })),
                            );
                        }
                        (
                            StatusCode::OK,
                            Json(serde_json::json!({
                                "Items": [{
                                    "Id": "mov-400",
                                    "Name": "沙丘",
                                    "Type": "Movie",
                                    "ProductionYear": 2021,
                                    "CommunityRating": 8.4
                                }],
                                "TotalRecordCount": 1
                            })),
                        )
                    }
                }),
            )
            .route(
                "/Items/iso-1/PlaybackInfo",
                post(move |Json(body): Json<serde_json::Value>| {
                    let store = pb_body_r.clone();
                    async move {
                        *store.lock().unwrap() = body;
                        Json(serde_json::json!({
                            "PlaySessionId": "ps-iso",
                            "MediaSources": [{
                                "Id": "src-iso",
                                "Name": "BDMV.iso",
                                "Container": "iso",
                                "VideoType": "Iso",
                                "IsoType": "BluRay",
                                "SupportsDirectPlay": false,
                                "SupportsDirectStream": false,
                                "SupportsTranscoding": true,
                                "TranscodingUrl": "/videos/iso-1/master.m3u8?MediaSourceId=src-iso&api_key=SECRET_SHOULD_STRIP",
                                "TranscodingSubProtocol": "hls",
                                "MediaStreams": []
                            }]
                        }))
                    }
                }),
            );

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            axum::serve(listener, app).await.unwrap();
        });

        let client = EmbyClient::new(sample_device()).unwrap();
        let base = normalize_base_url(&format!("http://{addr}")).unwrap();

        let items = client
            .get_resume_items(&base, "u-1", "tok", 10)
            .await
            .unwrap();
        assert_eq!(resume_hits.load(Ordering::SeqCst), 2);
        assert_eq!(items.len(), 1);
        assert_eq!(items[0].community_rating, Some(8.4));

        let pb = client
            .get_playback_info(&base, "u-1", "tok", "iso-1", None)
            .await
            .unwrap();
        assert_eq!(pb.media_sources.len(), 1);
        assert!(crate::models::is_disc_image_media_source(
            &pb.media_sources[0]
        ));
        let transcoding = crate::models::build_transcoding_stream_url(
            &base,
            pb.media_sources[0].transcoding_url.as_deref(),
        )
        .unwrap();
        assert!(transcoding.contains("/videos/iso-1/master.m3u8"));
        assert!(!transcoding.contains("SECRET_SHOULD_STRIP"));
        assert!(!transcoding.contains("api_key="));

        let sent = captured_pb_body.lock().unwrap();
        let profiles = sent["DeviceProfile"]["TranscodingProfiles"]
            .as_array()
            .expect("DeviceProfile must advertise TranscodingProfiles");
        assert!(
            profiles
                .iter()
                .any(|p| p["Protocol"] == "hls" && p["Type"] == "Video"),
            "DeviceProfile must include an HLS Video TranscodingProfile for ISO playback: {sent}"
        );
    }

    #[test]
    fn redacts_media_relay_grant_token_without_mangling_short_paths() {
        let relay = "http://127.0.0.1:45678/r/0123456789abcdef0123456789abcdef";
        let safe_url = redact_url(relay);
        assert!(!safe_url.contains("0123456789abcdef0123456789abcdef"));
        assert_eq!(safe_url, "http://127.0.0.1:45678/r/REDACTED");

        let safe_text = redact_sensitive_text(&format!("relay stream failed at {relay} (502)"));
        assert!(!safe_text.contains("0123456789abcdef0123456789abcdef"));
        assert!(safe_text.contains("/r/REDACTED"));

        let unrelated = "https://example.com/r/short/path";
        assert_eq!(redact_url(unrelated), unrelated);

        let with_userinfo_and_sig =
            "https://alice:hunter2@cdn.example.com/v.mkv?sig=TOPSECRET_SIG&X-Amz-Signature=AWS_SIG_99&normal=1";
        let safe_cdn = redact_url(with_userinfo_and_sig);
        assert!(!safe_cdn.contains("alice"));
        assert!(!safe_cdn.contains("hunter2"));
        assert!(!safe_cdn.contains("TOPSECRET_SIG"));
        assert!(!safe_cdn.contains("AWS_SIG_99"));
        assert!(safe_cdn.contains("normal=1"));

        // Fallback text redaction when URL parsing fails (malformed URL + special-char userinfo + CDN sigs).
        let malformed =
            "failed http://al,ice:p'a)ss@bad host/v.mkv?sig=BAD_SIG_1&X-Amz-Signature=AWS_BAD_2";
        let safe_malformed = redact_url(malformed);
        assert!(!safe_malformed.contains("al,ice"));
        assert!(!safe_malformed.contains("p'a)ss"));
        assert!(!safe_malformed.contains("BAD_SIG_1"));
        assert!(!safe_malformed.contains("AWS_BAD_2"));
        assert!(safe_malformed.contains("http://REDACTED@"));
        assert_eq!(
            redact_url_origin_only(with_userinfo_and_sig),
            "https://cdn.example.com:443/<redacted>"
        );

        // P2-03: quoted (double, single, and unclosed) credentials for ALL sensitive keys must be redacted.
        let quoted_samples = [
            ("request failed api_key=\"PLACEHOLDER_A\"", "PLACEHOLDER_A"),
            ("invalid URL sig=\"PLACEHOLDER_B\"", "PLACEHOLDER_B"),
            (
                "upstream X-Amz-Signature=\"PLACEHOLDER_C\"",
                "PLACEHOLDER_C",
            ),
            (
                "single quoted sig='PLACEHOLDER_SINGLE'",
                "PLACEHOLDER_SINGLE",
            ),
            (
                "unclosed double api_key=\"PLACEHOLDER_UNCLOSED_D",
                "PLACEHOLDER_UNCLOSED_D",
            ),
            (
                "unclosed single X-Amz-Signature='PLACEHOLDER_UNCLOSED_S",
                "PLACEHOLDER_UNCLOSED_S",
            ),
        ];
        for (raw, secret) in quoted_samples {
            let cleaned = redact_sensitive_text(raw);
            assert!(
                !cleaned.contains(secret),
                "quoted secret leaked in `{raw}` -> `{cleaned}`"
            );
            assert!(
                cleaned.contains("REDACTED"),
                "expected REDACTED marker in `{cleaned}`"
            );
        }
    }

    #[tokio::test]
    async fn search_remote_subtitles_deduplicates_duplicate_ids_keeping_highest_ranked() {
        let app = Router::new().route(
            "/Items/ep-dup/RemoteSearch/Subtitles/chi",
            get(|| async {
                Json(serde_json::json!([
                    {
                        "Id": "dup-1",
                        "Name": "普通低排名.srt",
                        "Format": "srt",
                        "DownloadCount": 10,
                        "IsHashMatch": false
                    },
                    {
                        "Id": "dup-1",
                        "Name": "精准Hash高排名.ass",
                        "Format": "ass",
                        "DownloadCount": 500,
                        "IsHashMatch": true
                    },
                    {
                        "Id": "unique-2",
                        "Name": "另一条.srt",
                        "Format": "srt",
                        "DownloadCount": 20,
                        "IsHashMatch": false
                    }
                ]))
            }),
        );
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            axum::serve(listener, app).await.unwrap();
        });

        let client = EmbyClient::new(sample_device()).unwrap();
        let base = normalize_base_url(&format!("http://{addr}")).unwrap();
        let rows = client
            .search_remote_subtitles(&base, "tok", "ep-dup", "chi")
            .await
            .unwrap();
        assert_eq!(rows.len(), 2);
        assert_eq!(rows[0].id, "dup-1");
        assert!(rows[0].is_hash_match);
        assert_eq!(rows[0].name, "精准Hash高排名.ass");
        assert_eq!(rows[1].id, "unique-2");
    }

    #[test]
    fn normalize_http_proxy_url_validates_phase1_passwordless_http_only() {
        assert_eq!(
            normalize_http_proxy_url("http://192.168.1.10:7890").unwrap(),
            "http://192.168.1.10:7890"
        );
        assert_eq!(
            normalize_http_proxy_url("192.168.1.10:7890").unwrap(),
            "http://192.168.1.10:7890"
        );
        assert_eq!(
            normalize_http_proxy_url("  HTTP://Proxy.LAN:7890/  ").unwrap(),
            "http://proxy.lan:7890"
        );
        assert_eq!(
            normalize_http_proxy_url("[::1]:7890").unwrap(),
            "http://[::1]:7890"
        );

        // Reject unsupported schemes, credentials, missing/invalid port, path/query, whitespace.
        for bad in [
            "",
            "   ",
            "https://192.168.1.10:7890",
            "socks5://192.168.1.10:7890",
            "socks5h://192.168.1.10:7890",
            "http://user:pass@192.168.1.10:7890",
            "user:pass@192.168.1.10:7890",
            "http://192.168.1.10",
            "http://192.168.1.10:0",
            "http://192.168.1.10:70000",
            "http://192.168.1.10:7890/proxy",
            "http://192.168.1.10:7890?a=1",
            "http://192.168.1.10:7890#frag",
            "http://192.168.1.10:7890\n",
        ] {
            assert!(
                normalize_http_proxy_url(bad).is_err(),
                "expected proxy `{bad}` to be rejected"
            );
        }
    }

    #[tokio::test]
    async fn library_items_sends_dual_filter_params_clean_sort_and_iso_year_range() {
        use axum::http::Uri;
        use std::collections::HashMap;
        use std::sync::{Arc, Mutex};

        let captured: Arc<Mutex<Vec<HashMap<String, String>>>> = Arc::new(Mutex::new(Vec::new()));
        let captured_r = captured.clone();
        let app = Router::new().route(
            "/Users/u1/Items",
            get(move |uri: Uri| {
                let store = captured_r.clone();
                async move {
                    let q: HashMap<String, String> =
                        url::form_urlencoded::parse(uri.query().unwrap_or("").as_bytes())
                            .into_owned()
                            .collect();
                    store.lock().unwrap().push(q);
                    Json(serde_json::json!({ "Items": [], "TotalRecordCount": 0 }))
                }
            }),
        );
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });

        let client = EmbyClient::new(sample_device()).unwrap();
        let base = normalize_base_url(&format!("http://{addr}")).unwrap();

        // Case 1: IsFavorite + DatePlayed + open-ended 2024+
        client
            .get_library_items(
                &base,
                "u1",
                "tok",
                "lib-1",
                0,
                42,
                Some("DatePlayed,SortName"),
                Some("Descending"),
                Some("Movie"),
                Some("IsFavorite"),
                Some(2024),
                None,
                None,
            )
            .await
            .unwrap();

        // Case 2: IsUnplayed + ProductionYear + bounded 2020-2023
        client
            .get_library_items(
                &base,
                "u1",
                "tok",
                "lib-1",
                0,
                42,
                Some("ProductionYear,SortName"),
                Some("Descending"),
                Some("Movie"),
                Some("IsUnplayed"),
                Some(2020),
                Some(2023),
                None,
            )
            .await
            .unwrap();

        let qs = captured.lock().unwrap();
        assert_eq!(qs.len(), 2);

        assert_eq!(qs[0].get("Filters").map(String::as_str), Some("IsFavorite"));
        assert_eq!(qs[0].get("IsFavorite").map(String::as_str), Some("true"));
        assert_eq!(qs[0].get("SortBy").map(String::as_str), Some("DatePlayed"));
        assert_eq!(
            qs[0].get("MinPremiereDate").map(String::as_str),
            Some("2024-01-01T00:00:00Z")
        );
        assert!(!qs[0].contains_key("Years"));

        assert_eq!(qs[1].get("Filters").map(String::as_str), Some("IsUnplayed"));
        assert_eq!(qs[1].get("IsPlayed").map(String::as_str), Some("false"));
        assert_eq!(
            qs[1].get("SortBy").map(String::as_str),
            Some("PremiereDate,ProductionYear,SortName")
        );
        assert_eq!(
            qs[1].get("Years").map(String::as_str),
            Some("2020,2021,2022,2023")
        );
    }
}
