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
    "BasicSyncInfo,PrimaryImageAspectRatio,Overview,CommunityRating,CriticRating,ProductionYear,PremiereDate,OfficialRating,Genres";
const COMPAT_CARD_ITEM_FIELDS: &str =
    "PrimaryImageAspectRatio,Overview,Genres,OfficialRating,DateCreated";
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

pub(crate) fn sanitize_header_value(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    for ch in raw.chars() {
        match ch {
            '"' | '\r' | '\n' | '\u{201C}' | '\u{201D}' => {}
            '\u{2018}' | '\u{2019}' => out.push('\''),
            '\t' | ' '..='~' => out.push(ch),
            c if c.is_control() => {}
            c => {
                let mut utf8_buf = [0u8; 4];
                for &b in c.encode_utf8(&mut utf8_buf).as_bytes() {
                    use std::fmt::Write as _;
                    let _ = write!(&mut out, "%{b:02X}");
                }
            }
        }
    }
    out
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

/// Match a hostname against an Apple `CFNetworkCopySystemProxySettings` `ExceptionsList` pattern
/// (e.g. `"*.local"`, `"localhost"`, `"127.0.0.1"`, `"192.168.*"`, `"169.254/16"`).
#[cfg(any(target_os = "ios", test))]
fn host_matches_apple_proxy_exception(host: &str, raw_pattern: &str) -> bool {
    let clean_host = host
        .trim()
        .trim_start_matches('[')
        .trim_end_matches(']')
        .to_ascii_lowercase();
    let pat = raw_pattern.trim().to_ascii_lowercase();
    if clean_host.is_empty() || pat.is_empty() {
        return false;
    }
    if pat == "*" || pat == clean_host {
        return true;
    }
    if let Some(suffix) = pat.strip_prefix("*.") {
        return clean_host == suffix || clean_host.ends_with(&format!(".{suffix}"));
    }
    if let Some(prefix) = pat.strip_suffix(".*") {
        return clean_host == prefix || clean_host.starts_with(&format!("{prefix}."));
    }
    if let Some((net_part, mask_str)) = pat.split_once('/') {
        if let (Ok(host_v4), Ok(mask_bits)) = (
            clean_host.parse::<std::net::Ipv4Addr>(),
            mask_str.parse::<u32>(),
        ) {
            let octets: Vec<u8> = net_part
                .split('.')
                .filter_map(|p| p.parse::<u8>().ok())
                .collect();
            if !octets.is_empty() && octets.len() <= 4 && mask_bits <= 32 {
                let mut padded = [0u8; 4];
                for (idx, b) in octets.into_iter().enumerate() {
                    padded[idx] = b;
                }
                let net_u32 = u32::from_be_bytes(padded);
                let host_u32 = u32::from_be_bytes(host_v4.octets());
                let mask = if mask_bits == 0 {
                    0u32
                } else {
                    !0u32 << (32 - mask_bits)
                };
                return (host_u32 & mask) == (net_u32 & mask);
            }
        }
    }
    false
}

#[cfg(target_os = "ios")]
mod ios_system_proxy {
    use super::{host_matches_apple_proxy_exception, normalize_http_proxy_url};
    use std::ffi::{c_char, c_void, CStr, CString};
    use url::Url;

    const K_CF_STRING_ENCODING_UTF8: u32 = 0x0800_0100;
    const K_CF_NUMBER_SINT32_TYPE: isize = 3;

    #[link(name = "CFNetwork", kind = "framework")]
    extern "C" {
        fn CFNetworkCopySystemProxySettings() -> *const c_void;
    }

    #[link(name = "CoreFoundation", kind = "framework")]
    extern "C" {
        fn CFRelease(cf: *const c_void);
        fn CFGetTypeID(cf: *const c_void) -> usize;
        fn CFDictionaryGetValue(dict: *const c_void, key: *const c_void) -> *const c_void;
        fn CFStringCreateWithCString(
            alloc: *const c_void,
            c_str: *const c_char,
            encoding: u32,
        ) -> *const c_void;
        fn CFStringGetTypeID() -> usize;
        fn CFStringGetLength(s: *const c_void) -> isize;
        fn CFStringGetMaximumSizeForEncoding(length: isize, encoding: u32) -> isize;
        fn CFStringGetCString(
            s: *const c_void,
            buffer: *mut c_char,
            buffer_size: isize,
            encoding: u32,
        ) -> u8;
        fn CFNumberGetTypeID() -> usize;
        fn CFNumberGetValue(num: *const c_void, num_type: isize, value_ptr: *mut c_void) -> u8;
        fn CFArrayGetTypeID() -> usize;
        fn CFArrayGetCount(arr: *const c_void) -> isize;
        fn CFArrayGetValueAtIndex(arr: *const c_void, idx: isize) -> *const c_void;
    }

    struct CfOwned(*const c_void);
    impl Drop for CfOwned {
        fn drop(&mut self) {
            if !self.0.is_null() {
                unsafe { CFRelease(self.0) };
            }
        }
    }

    unsafe fn cf_dict_get(dict: *const c_void, key: &str) -> *const c_void {
        let Ok(c_key) = CString::new(key) else {
            return std::ptr::null();
        };
        let cf_key = CfOwned(CFStringCreateWithCString(
            std::ptr::null(),
            c_key.as_ptr(),
            K_CF_STRING_ENCODING_UTF8,
        ));
        if cf_key.0.is_null() {
            return std::ptr::null();
        }
        CFDictionaryGetValue(dict, cf_key.0)
    }

    unsafe fn cf_string_to_rust(val: *const c_void) -> Option<String> {
        if val.is_null() || CFGetTypeID(val) != CFStringGetTypeID() {
            return None;
        }
        let len = CFStringGetLength(val);
        let max_size = CFStringGetMaximumSizeForEncoding(len, K_CF_STRING_ENCODING_UTF8) + 1;
        if max_size <= 0 || max_size > 4096 {
            return None;
        }
        let mut buf = vec![0i8; max_size as usize];
        if CFStringGetCString(val, buf.as_mut_ptr(), max_size, K_CF_STRING_ENCODING_UTF8) == 0 {
            return None;
        }
        CStr::from_ptr(buf.as_ptr())
            .to_str()
            .ok()
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
    }

    unsafe fn cf_number_to_i32(val: *const c_void) -> Option<i32> {
        if val.is_null() || CFGetTypeID(val) != CFNumberGetTypeID() {
            return None;
        }
        let mut out: i32 = 0;
        if CFNumberGetValue(
            val,
            K_CF_NUMBER_SINT32_TYPE,
            (&mut out as *mut i32).cast::<c_void>(),
        ) == 0
        {
            return None;
        }
        Some(out)
    }

    pub(super) fn detect(target_url: &Url) -> Option<String> {
        let host = target_url.host_str()?.trim();
        if host.is_empty()
            || host.eq_ignore_ascii_case("localhost")
            || host == "127.0.0.1"
            || host == "::1"
            || host == "[::1]"
        {
            return None;
        }
        unsafe {
            let dict = CfOwned(CFNetworkCopySystemProxySettings());
            if dict.0.is_null() {
                return None;
            }
            let exceptions = cf_dict_get(dict.0, "ExceptionsList");
            if !exceptions.is_null() && CFGetTypeID(exceptions) == CFArrayGetTypeID() {
                let count = CFArrayGetCount(exceptions);
                for idx in 0..count {
                    let item = CFArrayGetValueAtIndex(exceptions, idx);
                    if let Some(pat) = cf_string_to_rust(item) {
                        if host_matches_apple_proxy_exception(host, &pat) {
                            return None;
                        }
                    }
                }
            }

            let is_https = target_url.scheme().eq_ignore_ascii_case("https");
            let (enable_key, host_key, port_key) = if is_https {
                ("HTTPSEnable", "HTTPSProxy", "HTTPSPort")
            } else {
                ("HTTPEnable", "HTTPProxy", "HTTPPort")
            };

            let read_entry = |ek: &str, hk: &str, pk: &str| -> Option<String> {
                if cf_number_to_i32(cf_dict_get(dict.0, ek)).unwrap_or(0) == 0 {
                    return None;
                }
                let p_host = cf_string_to_rust(cf_dict_get(dict.0, hk))?;
                let p_port = cf_number_to_i32(cf_dict_get(dict.0, pk))
                    .filter(|&p| (1..=65535).contains(&p))?;
                normalize_http_proxy_url(&format!("http://{p_host}:{p_port}")).ok()
            };

            read_entry(enable_key, host_key, port_key).or_else(|| {
                if is_https {
                    read_entry("HTTPEnable", "HTTPProxy", "HTTPPort")
                } else {
                    None
                }
            })
        }
    }
}

/// Inspect active OS / environment proxy rules:
/// - On macOS / desktop: uses `hyper_util::client::proxy::matcher::Matcher::from_system()`.
/// - On iOS / iPadOS: queries Apple `CFNetworkCopySystemProxySettings()` (supporting Clash Mi /
///   Shadowrocket / Surge / Stash / Wi-Fi HTTP proxy & `ExceptionsList` bypasses).
///
/// Returns a normalized passwordless `http://host:port` proxy URL when OS rules route `target_url` via proxy.
pub fn detect_system_http_proxy_for_url(target_url: &Url) -> Option<String> {
    #[cfg(target_os = "ios")]
    {
        if let Some(found) = ios_system_proxy::detect(target_url) {
            return Some(found);
        }
    }
    let uri: http::Uri = target_url.as_str().parse().ok()?;
    let intercepted = hyper_util::client::proxy::matcher::Matcher::from_system().intercept(&uri)?;
    if intercepted.basic_auth().is_some() || intercepted.raw_auth().is_some() {
        return None;
    }
    let proxy_uri = intercepted.uri();
    let scheme = proxy_uri.scheme_str().unwrap_or("http");
    if !scheme.eq_ignore_ascii_case("http") {
        return None;
    }
    let host = proxy_uri.host()?.trim();
    if host.is_empty() {
        return None;
    }
    let port = proxy_uri.port_u16().unwrap_or(80);
    normalize_http_proxy_url(&format!("http://{host}:{port}")).ok()
}

fn build_pinned_session_media_client_with_ua(
    user_agent: &str,
    dns_resolver: Arc<dyn reqwest::dns::Resolve>,
    proxy_url: Option<&str>,
    respect_system_proxy: bool,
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
    } else if !respect_system_proxy {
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
                    | "trim-mc-token"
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
                    | "u"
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
    "trim-mc-token=",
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
    "u=",
];

const SENSITIVE_COLON_HEADER_KEYS: &[&str] = &[
    "x-emby-token:",
    "x-plex-token:",
    "x-emby-authorization:",
    "authorization:",
    "authx:",
    "cookie:",
    "set-cookie:",
];

/// Redact tokens/api_key/passwords/userinfo/signatures embedded anywhere in arbitrary error or log text.
pub fn redact_sensitive_text(raw: &str) -> String {
    let userinfo_cleaned = redact_userinfo_in_text(raw);
    let mut out = redact_path_tokens(&userinfo_cleaned);
    for key in SENSITIVE_KV_KEYS {
        out = redact_key_value_pattern(
            &out,
            key,
            &[
                '&', ' ', '\t', '\r', '\n', ';', '"', '\'', ')', ']', '}', ',',
            ],
        );
    }
    for hdr_key in SENSITIVE_COLON_HEADER_KEYS {
        out = redact_colon_header_pattern(&out, hdr_key);
    }
    out
}

fn redact_colon_header_pattern(input: &str, key_lower: &str) -> String {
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
        let after_colon = &rest[key_end..];
        let leading_ws_len: usize = after_colon
            .chars()
            .take_while(|c| *c == ' ' || *c == '\t')
            .map(|c| c.len_utf8())
            .sum();
        result.push(' ');
        let value_part = &after_colon[leading_ws_len..];
        if let Some(quote) = value_part
            .chars()
            .next()
            .filter(|c| *c == '"' || *c == '\'')
        {
            result.push(quote);
            result.push_str("REDACTED");
            let inner = &value_part[quote.len_utf8()..];
            match inner.find([quote, '\r', '\n']) {
                Some(idx) if inner.as_bytes()[idx] == quote as u8 => {
                    result.push(quote);
                    rest = &inner[idx + quote.len_utf8()..];
                }
                Some(idx) => {
                    rest = &inner[idx..];
                }
                None => break,
            }
            continue;
        }
        result.push_str("REDACTED");
        let val_end = value_part
            .find(['\r', '\n', ';', ')', ']', '}'])
            .unwrap_or(value_part.len());
        rest = &value_part[val_end..];
    }
    result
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
const MAX_CACHED_ARTWORK_CLIENTS: usize = 24;
const ARTWORK_CLIENT_IDLE_TTL: Duration = Duration::from_secs(60);
type ArtworkClientCacheKey = (String, u16, Vec<std::net::SocketAddr>, Option<String>);

#[derive(Debug, Clone)]
pub struct EmbyClient {
    http: reqwest::Client,
    direct_http: reqwest::Client,
    lan_direct_http: reqwest::Client,
    public_http: reqwest::Client,
    probe_http: reqwest::Client,
    direct_probe_http: reqwest::Client,
    proxied_clients: Arc<Mutex<HashMap<String, (reqwest::Client, reqwest::Client)>>>,
    artwork_pinned_clients: Arc<Mutex<HashMap<ArtworkClientCacheKey, (Instant, reqwest::Client)>>>,
    device: DeviceHeaderInfo,
    plex_tv_base_override: Option<Url>,
    configured_proxy_url: Option<String>,
    respect_system_proxy: bool,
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

fn build_device_profile(
    max_streaming_bitrate: u64,
    avplayer_containers_only: bool,
) -> DirectPlayDeviceProfile {
    let direct_containers = if avplayer_containers_only {
        "mp4,m4v,mov,ts,m2ts,mpegts,m4a,mp3,aac,flac"
    } else {
        "mkv,mp4,m4v,mov,ts,m2ts,webm,avi,flv,mpegts"
    };
    let profile_name = if avplayer_containers_only {
        "Frama Apple AVFoundation"
    } else {
        "Frama Android"
    };
    DirectPlayDeviceProfile {
        name: profile_name,
        max_streaming_bitrate: max_streaming_bitrate.max(500_000),
        direct_play_profiles: vec![DirectPlayProfileEntry {
            profile_type: "Video",
            container: direct_containers,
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
    respect_system_proxy: bool,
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
    } else if !respect_system_proxy {
        // Explicitly disable env/system proxies on TV so direct accounts remain strictly direct.
        http_builder = http_builder.no_proxy();
        probe_builder = probe_builder.no_proxy();
    } else {
        #[cfg(target_os = "ios")]
        {
            http_builder = http_builder.proxy(reqwest::Proxy::custom(|url| {
                detect_system_http_proxy_for_url(url)
            }));
            probe_builder = probe_builder.proxy(reqwest::Proxy::custom(|url| {
                detect_system_http_proxy_for_url(url)
            }));
        }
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
        Self::new_with_system_proxy_policy(device, false)
    }

    /// Construct an [`EmbyClient`] that optionally follows host OS network/proxy routing
    /// (`respect_system_proxy = true` for macOS/iOS desktop & mobile clients; `false` for Android TV).
    pub fn new_with_system_proxy_policy(
        device: DeviceHeaderInfo,
        respect_system_proxy: bool,
    ) -> Result<Self, ApiError> {
        let ua = format!(
            "{}/{}",
            sanitize_header_value(&device.client_name),
            sanitize_header_value(&device.app_version)
        );
        let mut public_headers = HeaderMap::new();
        let mut lan_headers = HeaderMap::new();
        if let Ok(val) = HeaderValue::from_str(&ua) {
            public_headers.insert(USER_AGENT, val.clone());
            lan_headers.insert(USER_AGENT, val);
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

        let (direct_http, direct_probe_http) =
            build_api_http_pair(&device, None, respect_system_proxy)?;

        let lan_direct_http = reqwest::Client::builder()
            .default_headers(lan_headers)
            .no_proxy()
            .connect_timeout(Duration::from_secs(6))
            .timeout(Duration::from_secs(10))
            .redirect(Policy::none())
            .build()
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;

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
            lan_direct_http,
            public_http,
            probe_http: direct_probe_http.clone(),
            direct_probe_http,
            proxied_clients: Arc::new(Mutex::new(HashMap::new())),
            artwork_pinned_clients: Arc::new(Mutex::new(HashMap::new())),
            device,
            plex_tv_base_override: None,
            configured_proxy_url: None,
            respect_system_proxy,
        })
    }

    /// Return a lightweight client view scoped strictly to `proxy_url` (or default routing when `None`),
    /// reusing per-proxy connection pools while guaranteeing zero fallback to direct when a proxy is set.
    pub fn for_proxy(&self, proxy_url: Option<&str>) -> Result<Self, ApiError> {
        let Some(raw) = proxy_url.map(str::trim).filter(|s| !s.is_empty()) else {
            return Ok(Self {
                http: self.direct_http.clone(),
                direct_http: self.direct_http.clone(),
                lan_direct_http: self.lan_direct_http.clone(),
                public_http: self.public_http.clone(),
                probe_http: self.direct_probe_http.clone(),
                direct_probe_http: self.direct_probe_http.clone(),
                proxied_clients: Arc::clone(&self.proxied_clients),
                artwork_pinned_clients: Arc::clone(&self.artwork_pinned_clients),
                device: self.device.clone(),
                plex_tv_base_override: self.plex_tv_base_override.clone(),
                configured_proxy_url: None,
                respect_system_proxy: self.respect_system_proxy,
            });
        };
        let normalized = normalize_http_proxy_url(raw)?;
        if let Ok(cache) = self.proxied_clients.lock() {
            if let Some((http, probe_http)) = cache.get(&normalized) {
                return Ok(Self {
                    http: http.clone(),
                    direct_http: self.direct_http.clone(),
                    lan_direct_http: self.lan_direct_http.clone(),
                    public_http: self.public_http.clone(),
                    probe_http: probe_http.clone(),
                    direct_probe_http: self.direct_probe_http.clone(),
                    proxied_clients: Arc::clone(&self.proxied_clients),
                    artwork_pinned_clients: Arc::clone(&self.artwork_pinned_clients),
                    device: self.device.clone(),
                    plex_tv_base_override: self.plex_tv_base_override.clone(),
                    configured_proxy_url: Some(normalized),
                    respect_system_proxy: self.respect_system_proxy,
                });
            }
        }

        let (http, probe_http) = build_api_http_pair(&self.device, Some(&normalized), false)?;
        if let Ok(mut cache) = self.proxied_clients.lock() {
            if cache.len() >= MAX_CACHED_PROXY_CLIENTS {
                cache.clear();
            }
            cache.insert(normalized.clone(), (http.clone(), probe_http.clone()));
        }
        Ok(Self {
            http,
            direct_http: self.direct_http.clone(),
            lan_direct_http: self.lan_direct_http.clone(),
            public_http: self.public_http.clone(),
            probe_http,
            direct_probe_http: self.direct_probe_http.clone(),
            proxied_clients: Arc::clone(&self.proxied_clients),
            artwork_pinned_clients: Arc::clone(&self.artwork_pinned_clients),
            device: self.device.clone(),
            plex_tv_base_override: self.plex_tv_base_override.clone(),
            configured_proxy_url: Some(normalized),
            respect_system_proxy: self.respect_system_proxy,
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
        let mut builder = reqwest::Client::builder()
            .default_headers(headers)
            .no_gzip()
            .tcp_nodelay(true)
            .connect_timeout(Duration::from_secs(CONNECT_TIMEOUT_SECS))
            .read_timeout(Duration::from_secs(REQUEST_TIMEOUT_SECS))
            .redirect(Policy::none());
        if !self.respect_system_proxy {
            builder = builder.no_proxy();
        }
        builder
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
        let mut builder = reqwest::Client::builder()
            .default_headers(headers)
            .no_gzip()
            // Force HTTP/1.1 + disable idle connection pooling so neither idle sockets nor active
            // HTTP/2 multiplexing can bypass the per-request pinned DNS resolver across requests.
            .http1_only()
            .pool_max_idle_per_host(0)
            .tcp_nodelay(true)
            .connect_timeout(Duration::from_secs(CONNECT_TIMEOUT_SECS))
            .read_timeout(Duration::from_secs(REQUEST_TIMEOUT_SECS))
            .redirect(Policy::none())
            .dns_resolver(dns_resolver);
        if !self.respect_system_proxy {
            builder = builder.no_proxy();
        }
        builder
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
        let respect_sys_proxy = self.respect_system_proxy;
        Arc::new(move |dns_resolver, proxy_url| {
            build_pinned_session_media_client_with_ua(
                &ua,
                dns_resolver,
                proxy_url.as_deref(),
                respect_sys_proxy,
            )
            .map_err(|e| e.to_string())
        })
    }

    /// Fetch scaled artwork bytes with strict per-hop DNS Pinning, IPv4-mapped IPv6 canonicalization,
    /// private-LAN/loopback SSRF isolation, cross-origin credential stripping, and a hard 16 MiB cap.
    ///
    /// - Same-origin hops attach the caller-provided origin auth headers (including dynamic fnOS `authx`).
    /// - Once any redirect hop leaves the server origin, `crossed_origin` latches to `true`:
    ///   subsequent hops receive ZERO credentials and if a hop crosses onto the public internet,
    ///   it is strictly forbidden from bouncing back into private LAN (`192.168.x.x` / `10.x.x.x` /
    ///   `100.64.x.x`) or loopback (`127.0.0.1` / `::1` / `::ffff:127.0.0.1`).
    /// - Even when `origin_host` itself is a private LAN NAS (`192.168.1.10`), cross-origin access to
    ///   loopback (`127.0.0.0/8`, `::1`, `::ffff:127.0.0.1`) or link-local (`169.254.0.0/16`, `fe80::/10`)
    ///   is unconditionally blocked.
    #[allow(clippy::too_many_arguments)]
    pub async fn fetch_origin_safe_artwork_bytes(
        &self,
        initial_url: &Url,
        origin_scheme: &str,
        origin_host: &str,
        origin_port: u16,
        primary_auth_header: (&str, &str),
        secondary_auth_header: Option<(&str, &str)>,
        fnos_signing_secret: Option<&str>,
    ) -> Result<Vec<u8>, ApiError> {
        const MAX_ARTWORK_BYTES: usize = 16 * 1024 * 1024;

        fn canonical_ip(ip: std::net::IpAddr) -> std::net::IpAddr {
            match ip {
                std::net::IpAddr::V4(v4) => std::net::IpAddr::V4(v4),
                std::net::IpAddr::V6(v6) => {
                    if let Some(mapped) = v6.to_ipv4_mapped() {
                        std::net::IpAddr::V4(mapped)
                    } else {
                        let seg = v6.segments();
                        if seg[0] == 0
                            && seg[1] == 0
                            && seg[2] == 0
                            && seg[3] == 0
                            && seg[4] == 0
                            && seg[5] == 0
                            && !v6.is_unspecified()
                            && !v6.is_loopback()
                        {
                            return std::net::IpAddr::V4(std::net::Ipv4Addr::new(
                                (seg[6] >> 8) as u8,
                                (seg[6] & 0xff) as u8,
                                (seg[7] >> 8) as u8,
                                (seg[7] & 0xff) as u8,
                            ));
                        }
                        // RFC 6052 Well-Known NAT64 prefix `64:ff9b::/96` -> extract embedded IPv4 (`[D8-P2-02]`)
                        if seg[0] == 0x0064
                            && seg[1] == 0xff9b
                            && seg[2] == 0
                            && seg[3] == 0
                            && seg[4] == 0
                            && seg[5] == 0
                        {
                            return std::net::IpAddr::V4(std::net::Ipv4Addr::new(
                                (seg[6] >> 8) as u8,
                                (seg[6] & 0xff) as u8,
                                (seg[7] >> 8) as u8,
                                (seg[7] & 0xff) as u8,
                            ));
                        }
                        // RFC 8215 Local-Use NAT64 prefix `64:ff9b:1::/48` (`[D10-P2-03]`)
                        if seg[0] == 0x0064 && seg[1] == 0xff9b && seg[2] == 0x0001 {
                            let embedded_v4 = if seg[3] == 0 && seg[4] == 0 && seg[5] == 0 {
                                std::net::Ipv4Addr::new(
                                    (seg[6] >> 8) as u8,
                                    (seg[6] & 0xff) as u8,
                                    (seg[7] >> 8) as u8,
                                    (seg[7] & 0xff) as u8,
                                )
                            } else {
                                std::net::Ipv4Addr::new(
                                    (seg[3] >> 8) as u8,
                                    (seg[3] & 0xff) as u8,
                                    (seg[4] & 0xff) as u8,
                                    (seg[5] >> 8) as u8,
                                )
                            };
                            if embedded_v4.is_loopback()
                                || embedded_v4.is_unspecified()
                                || embedded_v4.is_link_local()
                                || embedded_v4.is_broadcast()
                                || embedded_v4.is_multicast()
                            {
                                return std::net::IpAddr::V4(embedded_v4);
                            }
                        }
                        std::net::IpAddr::V6(v6)
                    }
                }
            }
        }

        fn is_loopback_or_always_blocked(ip: std::net::IpAddr) -> bool {
            match canonical_ip(ip) {
                std::net::IpAddr::V4(v4) => {
                    v4.is_unspecified()
                        || v4.is_broadcast()
                        || v4.is_multicast()
                        || v4.is_loopback()
                        || v4.is_link_local()
                }
                std::net::IpAddr::V6(v6) => {
                    let seg0 = v6.segments()[0];
                    let is_link_local = (seg0 & 0xffc0) == 0xfe80;
                    v6.is_unspecified() || v6.is_multicast() || v6.is_loopback() || is_link_local
                }
            }
        }

        fn is_private_lan(ip: std::net::IpAddr) -> bool {
            match canonical_ip(ip) {
                std::net::IpAddr::V4(v4) => {
                    let oct = v4.octets();
                    let is_cgnat = oct[0] == 100 && (oct[1] & 0b1100_0000) == 64;
                    v4.is_private() || is_cgnat
                }
                std::net::IpAddr::V6(v6) => {
                    let seg = v6.segments();
                    (seg[0] & 0xfe00) == 0xfc00
                        || (seg[0] == 0x0064 && seg[1] == 0xff9b && seg[2] == 0x0001)
                }
            }
        }

        let origin_clean_host = origin_host
            .trim()
            .trim_start_matches('[')
            .trim_end_matches(']')
            .to_ascii_lowercase();
        let origin_is_loopback = origin_clean_host == "localhost"
            || origin_clean_host.ends_with(".localhost")
            || origin_clean_host
                .parse::<std::net::IpAddr>()
                .map(canonical_ip)
                .is_ok_and(|ip| ip.is_loopback());
        let origin_is_private = origin_clean_host.ends_with(".local")
            || origin_clean_host.ends_with(".lan")
            || origin_clean_host
                .parse::<std::net::IpAddr>()
                .is_ok_and(is_private_lan);

        let ua = format!(
            "{}/{}",
            sanitize_header_value(&self.device.client_name),
            sanitize_header_value(&self.device.app_version)
        );

        let mut current = initial_url.clone();
        let mut crossed_origin = false;
        let mut entered_public_internet = false;

        for hop in 0..=MAX_REDIRECTS {
            if !matches!(current.scheme(), "http" | "https") {
                return Err(ApiError::InvalidUrl("不支持的图片协议".to_string()));
            }
            if !current.username().is_empty() || current.password().is_some() {
                return Err(ApiError::InvalidUrl(
                    "拒绝携带内嵌凭据的图片链接".to_string(),
                ));
            }
            let Some(raw_host) = current.host_str() else {
                return Err(ApiError::InvalidUrl("图片链接缺少主机名".to_string()));
            };
            let clean_host = raw_host
                .trim()
                .trim_start_matches('[')
                .trim_end_matches(']')
                .to_ascii_lowercase();
            let port = current.port_or_known_default().unwrap_or(80);

            let matches_origin = !crossed_origin
                && current.scheme().eq_ignore_ascii_case(origin_scheme)
                && clean_host == origin_clean_host
                && port == origin_port;
            if !matches_origin {
                crossed_origin = true;
                if (clean_host == "localhost" || clean_host.ends_with(".localhost"))
                    && !origin_is_loopback
                {
                    return Err(ApiError::InvalidUrl(
                        "安全拦截：禁止跨源图片访问本机 localhost".to_string(),
                    ));
                }
            }

            let detected_system_proxy =
                if self.configured_proxy_url.is_none() && self.respect_system_proxy {
                    detect_system_http_proxy_for_url(&current)
                } else {
                    None
                };
            let effective_hop_proxy = self
                .configured_proxy_url
                .clone()
                .or_else(|| detected_system_proxy.clone());

            let resolved_addrs: Vec<std::net::SocketAddr> = match current.host() {
                Some(url::Host::Ipv4(v4)) => {
                    vec![std::net::SocketAddr::new(std::net::IpAddr::V4(v4), port)]
                }
                Some(url::Host::Ipv6(v6)) => {
                    vec![std::net::SocketAddr::new(std::net::IpAddr::V6(v6), port)]
                }
                Some(url::Host::Domain(domain)) => {
                    if self.configured_proxy_url.is_some() {
                        Vec::new()
                    } else if detected_system_proxy.is_some() {
                        if !matches_origin {
                            if let Ok(iter) = tokio::net::lookup_host((domain, port)).await {
                                let raw_addrs: Vec<std::net::SocketAddr> = iter.collect();
                                let sanitized = crate::net_guard::sanitize_tun_dns_addrs(
                                    raw_addrs,
                                    self.respect_system_proxy,
                                );
                                let hop_has_public = sanitized.iter().any(|addr| {
                                    let ip = canonical_ip(addr.ip());
                                    !is_loopback_or_always_blocked(ip)
                                        && !is_private_lan(ip)
                                        && !crate::net_guard::is_tun_fake_ip_v4(ip)
                                });
                                let allow_priv = !entered_public_internet
                                    && !hop_has_public
                                    && (origin_is_private || origin_is_loopback);
                                for addr in &sanitized {
                                    if crate::net_guard::is_system_proxied_dns_ip_blocked(
                                        addr.ip(),
                                        allow_priv,
                                        self.respect_system_proxy,
                                    ) {
                                        return Err(ApiError::InvalidUrl(
                                            "安全拦截：禁止跨源图片访问受限内网或链路地址"
                                                .to_string(),
                                        ));
                                    }
                                }
                                if hop_has_public {
                                    entered_public_internet = true;
                                }
                            }
                        }
                        Vec::new()
                    } else {
                        let raw_addrs: Vec<std::net::SocketAddr> =
                            tokio::net::lookup_host((domain, port))
                                .await
                                .map_err(|e| {
                                    ApiError::Network(redact_sensitive_text(&e.to_string()))
                                })?
                                .collect();
                        let addrs = crate::net_guard::sanitize_tun_dns_addrs(
                            raw_addrs,
                            self.respect_system_proxy,
                        );
                        if addrs.is_empty() {
                            return Err(ApiError::Network("图片主机 DNS 解析为空".to_string()));
                        }
                        addrs
                    }
                }
                None => return Err(ApiError::InvalidUrl("无效的图片主机".to_string())),
            };

            if !matches_origin && !resolved_addrs.is_empty() {
                let hop_has_public = resolved_addrs.iter().any(|addr| {
                    let ip = canonical_ip(addr.ip());
                    !is_loopback_or_always_blocked(ip) && !is_private_lan(ip)
                });
                let effective_entered_public = entered_public_internet || hop_has_public;
                for addr in &resolved_addrs {
                    let ip = canonical_ip(addr.ip());
                    if ip.is_loopback() {
                        if !origin_is_loopback || effective_entered_public {
                            return Err(ApiError::InvalidUrl(
                                "安全拦截：禁止跨源图片访问本机回环地址".to_string(),
                            ));
                        }
                    } else if is_loopback_or_always_blocked(ip) {
                        return Err(ApiError::InvalidUrl(
                            "安全拦截：禁止跨源图片访问受限链路地址".to_string(),
                        ));
                    } else if is_private_lan(ip)
                        && (effective_entered_public || (!origin_is_private && !origin_is_loopback))
                    {
                        let safe_tun_fake = crate::net_guard::is_known_tun_fake_ip_v6(ip)
                            || (self.respect_system_proxy
                                && crate::net_guard::is_active_apple_utun_vpn_ip(ip));
                        if !safe_tun_fake {
                            return Err(ApiError::InvalidUrl(
                                "安全拦截：禁止公网或外部图片访问私有内网地址".to_string(),
                            ));
                        }
                    }
                }
                if hop_has_public {
                    entered_public_internet = true;
                }
            }
            let mut sorted_addrs = resolved_addrs.clone();
            sorted_addrs.sort_unstable();
            let cache_key: ArtworkClientCacheKey = (
                clean_host.clone(),
                port,
                sorted_addrs,
                effective_hop_proxy.clone(),
            );
            let now = Instant::now();
            let cached_client = self.artwork_pinned_clients.lock().ok().and_then(|mut map| {
                map.retain(|_, (ts, _)| now.duration_since(*ts) < ARTWORK_CLIENT_IDLE_TTL);
                if let Some((ts, existing)) = map.get_mut(&cache_key) {
                    *ts = now;
                    Some(existing.clone())
                } else {
                    None
                }
            });
            let hop_client = if let Some(reused) = cached_client {
                reused
            } else {
                let mut client_builder = reqwest::Client::builder()
                    .user_agent(&ua)
                    .connect_timeout(Duration::from_secs(10))
                    .timeout(Duration::from_secs(20))
                    .redirect(Policy::none());
                if let Some(proxy_str) = effective_hop_proxy.as_deref() {
                    let proxy = reqwest::Proxy::all(proxy_str)
                        .map_err(|e| ApiError::InvalidUrl(redact_sensitive_text(&e.to_string())))?;
                    client_builder = client_builder.proxy(proxy);
                } else {
                    if !self.respect_system_proxy {
                        client_builder = client_builder.no_proxy();
                    }
                    if matches!(current.host(), Some(url::Host::Domain(_))) {
                        client_builder =
                            client_builder.resolve_to_addrs(&clean_host, &resolved_addrs);
                    }
                }
                let built = client_builder
                    .build()
                    .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
                if let Ok(mut map) = self.artwork_pinned_clients.lock() {
                    if map.len() >= MAX_CACHED_ARTWORK_CLIENTS {
                        if let Some(oldest) = map
                            .iter()
                            .min_by_key(|(_, (ts, _))| *ts)
                            .map(|(k, _)| k.clone())
                        {
                            map.remove(&oldest);
                        }
                    }
                    map.insert(cache_key, (now, built.clone()));
                }
                built
            };

            let mut req = hop_client.get(current.clone());
            if matches_origin {
                let (p_name, p_val) = primary_auth_header;
                if !p_name.trim().is_empty() && !p_val.trim().is_empty() {
                    req = req.header(p_name.trim(), sanitize_header_value(p_val));
                }
                if let Some((s_name, s_val)) = secondary_auth_header {
                    if !s_name.trim().is_empty() && !s_val.trim().is_empty() {
                        req = req.header(s_name.trim(), sanitize_header_value(s_val));
                    }
                }
                if let Some(secret) = fnos_signing_secret.filter(|s| !s.trim().is_empty()) {
                    let nonce = {
                        use rand::RngCore as _;
                        let mut b = [0u8; 3];
                        rand::rngs::OsRng.fill_bytes(&mut b);
                        format!(
                            "{:06}",
                            (u32::from_be_bytes([0, b[0], b[1], b[2]]) % 900_000) + 100_000
                        )
                    };
                    let ts_ms = std::time::SystemTime::now()
                        .duration_since(std::time::UNIX_EPOCH)
                        .map(|d| d.as_millis() as u64)
                        .unwrap_or(0);
                    let q_mat = crate::fnos::fnos_sorted_query_material(&current);
                    let authx = crate::fnos::fnos_build_authx_header(
                        secret,
                        current.path(),
                        &q_mat,
                        &nonce,
                        ts_ms,
                    );
                    req = req
                        .header("X-Trim-Client-Version", crate::fnos::FNOS_CLIENT_VERSION)
                        .header("authx", authx);
                }
            }

            let mut resp = req
                .send()
                .await
                .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;

            let has_unrecognized_env_proxy = self.respect_system_proxy
                && effective_hop_proxy.is_none()
                && [
                    "HTTP_PROXY",
                    "HTTPS_PROXY",
                    "ALL_PROXY",
                    "http_proxy",
                    "https_proxy",
                    "all_proxy",
                ]
                .iter()
                .any(|k| std::env::var_os(k).is_some_and(|v| !v.is_empty()));
            if let Some(proxy_str) = effective_hop_proxy.as_deref() {
                if self.configured_proxy_url.is_none() {
                    if let (Some(peer), Ok(parsed_proxy)) =
                        (resp.remote_addr(), Url::parse(proxy_str))
                    {
                        if let (Some(p_host), Some(p_port)) =
                            (parsed_proxy.host_str(), parsed_proxy.port())
                        {
                            let clean_p_host =
                                p_host.trim().trim_start_matches('[').trim_end_matches(']');
                            let proxy_addrs: Vec<std::net::SocketAddr> =
                                if let Ok(ip) = clean_p_host.parse::<std::net::IpAddr>() {
                                    vec![std::net::SocketAddr::new(ip, p_port)]
                                } else {
                                    tokio::net::lookup_host((clean_p_host, p_port))
                                        .await
                                        .map(|it| it.collect())
                                        .unwrap_or_default()
                                };
                            if !proxy_addrs.is_empty() {
                                let peer_ip = canonical_ip(peer.ip());
                                let allowed = proxy_addrs.iter().any(|a| {
                                    canonical_ip(a.ip()) == peer_ip && a.port() == peer.port()
                                });
                                if !allowed {
                                    return Err(ApiError::InvalidUrl(
                                        "安全拦截：图片连接实际系统代理对端 IP 与系统设置不一致"
                                            .to_string(),
                                    ));
                                }
                            }
                        }
                    }
                }
            } else if !has_unrecognized_env_proxy {
                if let Some(peer) = resp.remote_addr() {
                    let peer_ip = canonical_ip(peer.ip());
                    let allowed = resolved_addrs
                        .iter()
                        .any(|a| canonical_ip(a.ip()) == peer_ip && a.port() == peer.port());
                    if !allowed {
                        return Err(ApiError::InvalidUrl(
                            "安全拦截：图片连接实际对端 IP 与校验结果不一致".to_string(),
                        ));
                    }
                }
            }

            let code = resp.status().as_u16();
            if matches!(code, 301 | 302 | 303 | 307 | 308) {
                if hop == MAX_REDIRECTS {
                    return Err(ApiError::Network("图片重定向次数过多".to_string()));
                }
                let Some(loc) = resp
                    .headers()
                    .get(reqwest::header::LOCATION)
                    .and_then(|v| v.to_str().ok())
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                else {
                    return Err(ApiError::Network("图片重定向缺少目标地址".to_string()));
                };
                let next = current
                    .join(loc)
                    .map_err(|_| ApiError::InvalidUrl("无效的图片重定向目标".to_string()))?;
                if current.scheme() == "https" && next.scheme() == "http" {
                    return Err(ApiError::InvalidUrl(
                        "安全拦截：禁止图片从 HTTPS 降级重定向至 HTTP".to_string(),
                    ));
                }
                current = next;
                continue;
            }

            if !resp.status().is_success() {
                return Err(ApiError::HttpStatus {
                    status: code,
                    message: format!("Artwork HTTP {code}"),
                });
            }
            if let Some(len) = resp.content_length() {
                if len > MAX_ARTWORK_BYTES as u64 {
                    return Err(ApiError::Network(
                        "图片体积超过 16 MiB 安全上限".to_string(),
                    ));
                }
            }
            let mut bytes = Vec::new();
            while let Some(chunk) = resp
                .chunk()
                .await
                .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?
            {
                if bytes.len().saturating_add(chunk.len()) > MAX_ARTWORK_BYTES {
                    return Err(ApiError::Network("图片流超过 16 MiB 安全上限".to_string()));
                }
                bytes.extend_from_slice(&chunk);
            }
            return Ok(bytes);
        }
        Err(ApiError::Network("图片重定向超出上限".to_string()))
    }

    /// Submit a server configuration form directly over LAN (bypassing any system HTTP proxy and
    /// blocking all redirects) to a living-room Android TV `lan-pairing` `/pair/<token>` endpoint.
    pub async fn submit_lan_tv_pairing(
        &self,
        pair_url: &str,
        form_fields: &[(&str, &str)],
    ) -> Result<(), ApiError> {
        let trimmed = pair_url.trim();
        if trimmed.is_empty() || trimmed.chars().any(|c| c.is_control() || c.is_whitespace()) {
            return Err(ApiError::InvalidUrl(
                "请输入客厅电视屏幕上显示的配对链接（例如 http://192.168.1.20:18920/pair/...）"
                    .to_string(),
            ));
        }
        let candidate = if trimmed.contains("://") {
            trimmed.to_string()
        } else {
            format!("http://{trimmed}")
        };
        let parsed = Url::parse(&candidate).map_err(|_| {
            ApiError::InvalidUrl(
                "电视配服链接格式无效，请扫描电视二维码或填写完整 HTTP 地址".to_string(),
            )
        })?;
        if parsed.scheme() != "http" {
            return Err(ApiError::InvalidUrl(
                "客厅电视局域网配对仅支持 http:// 地址".to_string(),
            ));
        }
        if !parsed.username().is_empty() || parsed.password().is_some() {
            return Err(ApiError::InvalidUrl(
                "电视配服链接不能包含内嵌账号或密码".to_string(),
            ));
        }
        if parsed.host_str().is_none() || parsed.port().is_none() {
            return Err(ApiError::InvalidUrl(
                "请填写包含显式端口的完整电视配服链接".to_string(),
            ));
        }
        let raw_host = parsed.host_str().unwrap_or_default().to_string();
        let port = parsed.port().unwrap_or(0);
        let segments: Vec<&str> = parsed
            .path_segments()
            .map(|s| s.filter(|seg| !seg.is_empty()).collect())
            .unwrap_or_default();
        if segments.len() != 2 || segments[0] != "pair" || segments[1].len() < 8 {
            return Err(ApiError::InvalidUrl(
                "电视配服链接缺少一次性 /pair/<token> 路径，请扫描电视配服二维码或复制完整地址"
                    .to_string(),
            ));
        }

        // Security redline: enforce RFC1918 / Loopback / Tailscale CGNAT / IPv6 ULA private
        // destination AND pin the resolved IP address so credentials can NEVER be exfiltrated to
        // public internet hosts, link-local cloud metadata (169.254.0.0/16, 100.100.100.200, fe80::/10),
        // or via DNS rebinding over plaintext HTTP.
        let pinned_ip = match parsed.host() {
            Some(url::Host::Ipv4(v4)) => {
                let ip = std::net::IpAddr::V4(v4);
                if !is_allowed_lan_pairing_ip(ip) {
                    return Err(ApiError::InvalidUrl(
                        "安全拦截：客厅电视局域网配服仅允许局域网或 Tailscale 私网地址，严禁向公网地址发送账号凭据"
                            .to_string(),
                    ));
                }
                ip
            }
            Some(url::Host::Ipv6(v6)) => {
                let ip = std::net::IpAddr::V6(v6);
                if !is_allowed_lan_pairing_ip(ip) {
                    return Err(ApiError::InvalidUrl(
                        "安全拦截：客厅电视局域网配服仅允许局域网或私网 IPv6 地址，严禁向公网地址发送账号凭据"
                            .to_string(),
                    ));
                }
                ip
            }
            Some(url::Host::Domain(domain)) => {
                let addrs: Vec<std::net::SocketAddr> = tokio::net::lookup_host((domain, port))
                    .await
                    .map_err(|_| {
                        ApiError::Network(
                            "无法解析客厅电视局域网主机名，请直接使用电视屏幕上显示的局域网 IP 地址"
                                .to_string(),
                        )
                    })?
                    .collect();
                if addrs.is_empty() || !addrs.iter().all(|sa| is_allowed_lan_pairing_ip(sa.ip())) {
                    return Err(ApiError::InvalidUrl(
                        "安全拦截：电视配服主机名解析出非私网地址，已阻止发送账号凭据".to_string(),
                    ));
                }
                addrs[0].ip()
            }
            None => {
                return Err(ApiError::InvalidUrl(
                    "电视配服链接缺少有效主机地址".to_string(),
                ));
            }
        };

        let mut pinned_url = parsed.clone();
        let ip_host_str = match pinned_ip {
            std::net::IpAddr::V4(v4) => v4.to_string(),
            std::net::IpAddr::V6(v6) => format!("[{v6}]"),
        };
        pinned_url
            .set_host(Some(&ip_host_str))
            .map_err(|_| ApiError::InvalidUrl("无法锁定电视局域网目标 IP 地址".to_string()))?;
        let host_header = format!("{raw_host}:{port}");

        let resp = self
            .lan_direct_http
            .post(pinned_url.as_str())
            .header(reqwest::header::HOST, host_header)
            .form(form_fields)
            .send()
            .await
            .map_err(|e| {
                ApiError::Network(format!(
                    "无法连接客厅电视（{}），请确认与电视处于同一局域网",
                    redact_sensitive_text(&e.to_string())
                ))
            })?;

        let status = resp.status().as_u16();
        match status {
            200..=299 => Ok(()),
            400 => Err(ApiError::InvalidUrl(
                "客厅电视拒绝了该服务器配置参数，请检查服务器地址、账号与认证凭据".to_string(),
            )),
            404 => Err(ApiError::HttpStatus {
                status,
                message: "电视配对链接已失效或过期，请在电视端点击「刷新二维码」后重试".to_string(),
            }),
            409 => Err(ApiError::HttpStatus {
                status,
                message:
                    "该电视配对二维码已被使用（一次性消费），如需推送下一台请在电视端刷新二维码"
                        .to_string(),
            }),
            _ => Err(ApiError::HttpStatus {
                status,
                message: format!("电视配服服务返回异常状态码 HTTP {status}"),
            }),
        }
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
        self.search_items_in_parent(
            base_url,
            user_id,
            access_token,
            keyword,
            limit,
            include_item_types,
            None,
        )
        .await
    }

    #[allow(clippy::too_many_arguments)]
    pub async fn search_items_in_parent(
        &self,
        base_url: &Url,
        user_id: &str,
        access_token: &str,
        keyword: &str,
        limit: u32,
        include_item_types: Option<&str>,
        parent_id: Option<&str>,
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
            if let Some(pid) = parent_id.map(str::trim).filter(|s| !s.is_empty()) {
                q.append_pair("ParentId", pid);
            }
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
        self.get_playback_info_with_options(
            base_url,
            user_id,
            access_token,
            item_id,
            media_source_id,
            None,
            false,
        )
        .await
    }

    #[allow(clippy::too_many_arguments)]
    pub async fn get_playback_info_with_options(
        &self,
        base_url: &Url,
        user_id: &str,
        access_token: &str,
        item_id: &str,
        media_source_id: Option<&str>,
        max_streaming_bitrate: Option<u64>,
        avplayer_containers_only: bool,
    ) -> Result<PlaybackInfoResponse, ApiError> {
        let effective_bitrate = max_streaming_bitrate
            .filter(|&b| b > 0)
            .unwrap_or(140_000_000);
        let mut url = base_url
            .join(&format!("Items/{item_id}/PlaybackInfo"))
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        url.query_pairs_mut()
            .append_pair("UserId", user_id)
            .append_pair("IsPlayback", "true")
            .append_pair("AutoOpenLiveStream", "true");
        if let Some(cap) = max_streaming_bitrate.filter(|&b| b > 0) {
            url.query_pairs_mut()
                .append_pair("MaxStreamingBitrate", &cap.to_string());
        }
        if let Some(source_id) = media_source_id.filter(|s| !s.trim().is_empty()) {
            url.query_pairs_mut()
                .append_pair("MediaSourceId", source_id);
        }

        let body = PlaybackInfoRequestBody {
            user_id,
            media_source_id: media_source_id.filter(|s| !s.trim().is_empty()),
            is_playback: true,
            auto_open_live_stream: true,
            device_profile: build_device_profile(effective_bitrate, avplayer_containers_only),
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

fn is_allowed_lan_pairing_ip_with_loopback(ip: std::net::IpAddr, allow_loopback: bool) -> bool {
    match ip {
        std::net::IpAddr::V4(v4) => {
            let octets = v4.octets();
            let is_aliyun_metadata = octets == [100, 100, 100, 200];
            let is_tailscale_cgnat =
                octets[0] == 100 && (octets[1] & 0b1100_0000) == 64 && !is_aliyun_metadata;
            !v4.is_unspecified()
                && !v4.is_broadcast()
                && !v4.is_link_local()
                && (v4.is_private() || (allow_loopback && v4.is_loopback()) || is_tailscale_cgnat)
        }
        std::net::IpAddr::V6(v6) => {
            if let Some(mapped_v4) = v6.to_ipv4_mapped() {
                return is_allowed_lan_pairing_ip_with_loopback(
                    std::net::IpAddr::V4(mapped_v4),
                    allow_loopback,
                );
            }
            let segs = v6.segments();
            let is_aws_imds_v6 = segs == [0xfd00, 0x0ec2, 0, 0, 0, 0, 0, 0x0254];
            let is_ula = (segs[0] & 0xfe00) == 0xfc00 && !is_aws_imds_v6;
            !v6.is_unspecified() && ((allow_loopback && v6.is_loopback()) || is_ula)
        }
    }
}

fn is_allowed_lan_pairing_ip(ip: std::net::IpAddr) -> bool {
    // Production builds strictly block loopback targets so phone->TV LAN pairing can never
    // reach local loopback services on the phone itself; unit & integration tests opt in via
    // dev-dependency feature `allow-loopback-pairing-test` for local axum mock TV servers.
    is_allowed_lan_pairing_ip_with_loopback(
        ip,
        cfg!(any(test, feature = "allow-loopback-pairing-test")),
    )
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

    #[test]
    fn device_header_with_unicode_and_smart_quotes_builds_valid_http_headers() {
        let info = DeviceHeaderInfo {
            client_name: "Frama macOS".to_string(),
            device_name: "Suarez’s 书房 MacBook Pro".to_string(),
            device_id: "mac-dev-01".to_string(),
            app_version: "0.2.0".to_string(),
        };
        let auth_hdr = info.authorization_header(Some("tok_abc123"));
        assert!(
            HeaderValue::from_str(&auth_hdr).is_ok(),
            "X-Emby-Authorization with Unicode/smart-quote macOS hostName must be a valid HTTP HeaderValue: {auth_hdr}"
        );
        let safe_dev = sanitize_header_value(&info.device_name);
        assert!(
            HeaderValue::from_str(&safe_dev).is_ok(),
            "Sanitized device name for X-Plex-Device must be a valid HTTP HeaderValue: {safe_dev}"
        );
        assert!(safe_dev.contains("Suarez's"));
    }

    #[test]
    fn redacts_colon_headers_and_fnos_cookie_tokens() {
        let raw_headers = concat!(
            "GET /Videos/1/stream HTTP/1.1\r\n",
            "X-Emby-Token: EMBY_COLON_SECRET_111\r\n",
            "X-Plex-Token: PLEX_COLON_SECRET_222\r\n",
            "Authorization: Bearer BEARER_JWT_SECRET_333\r\n",
            "X-Emby-Authorization: MediaBrowser Client=\"Frama\", Token=\"MB_SECRET_444\"\r\n",
            "authx: nonce=123&sign=AUTHX_SECRET_555\r\n",
            "Cookie: Trim-MC-token=FNOS_COOKIE_SECRET_666; theme=dark\r\n"
        );
        let cleaned = redact_sensitive_text(raw_headers);
        for leaked in [
            "EMBY_COLON_SECRET_111",
            "PLEX_COLON_SECRET_222",
            "BEARER_JWT_SECRET_333",
            "MB_SECRET_444",
            "AUTHX_SECRET_555",
            "FNOS_COOKIE_SECRET_666",
        ] {
            assert!(
                !cleaned.contains(leaked),
                "sensitive header/cookie token `{leaked}` leaked in `{cleaned}`"
            );
        }
        assert!(cleaned.contains("theme=dark"));
    }

    #[test]
    fn apple_proxy_exceptions_list_matches_wildcards_and_cidr() {
        assert!(host_matches_apple_proxy_exception("localhost", "localhost"));
        assert!(host_matches_apple_proxy_exception("nas.local", "*.local"));
        assert!(host_matches_apple_proxy_exception(
            "192.168.1.50",
            "192.168.*"
        ));
        assert!(host_matches_apple_proxy_exception(
            "169.254.12.3",
            "169.254/16"
        ));
        assert!(host_matches_apple_proxy_exception("10.0.0.8", "10.0.0.0/8"));
        assert!(!host_matches_apple_proxy_exception(
            "emby.example.com",
            "*.local"
        ));
        assert!(!host_matches_apple_proxy_exception(
            "93.184.216.34",
            "192.168.*"
        ));
    }

    #[test]
    fn lan_pairing_ip_guard_blocks_metadata_link_local_and_public_ips() {
        use std::net::IpAddr;
        for allowed in [
            "127.0.0.1",
            "10.0.0.8",
            "172.16.10.2",
            "192.168.1.88",
            "100.64.0.10",
            "100.100.100.199",
            "::1",
            "fd12:3456:789a::1",
            "::ffff:192.168.1.20",
        ] {
            let ip: IpAddr = allowed.parse().unwrap();
            assert!(
                is_allowed_lan_pairing_ip(ip),
                "expected private LAN/Tailscale IP {allowed} to be allowed"
            );
        }
        for blocked_prod_loopback in ["127.0.0.1", "::1", "::ffff:127.0.0.1"] {
            let ip: IpAddr = blocked_prod_loopback.parse().unwrap();
            assert!(
                !is_allowed_lan_pairing_ip_with_loopback(ip, false),
                "production LAN pairing guard must reject loopback {blocked_prod_loopback}"
            );
        }
        for blocked in [
            "169.254.169.254",
            "169.254.1.1",
            "100.100.100.200",
            "fe80::1",
            "fe80::dead:beef",
            "fd00:ec2::254",
            "::ffff:169.254.169.254",
            "::ffff:100.100.100.200",
            "8.8.8.8",
            "0.0.0.0",
            "255.255.255.255",
            "::",
        ] {
            let ip: IpAddr = blocked.parse().unwrap();
            assert!(
                !is_allowed_lan_pairing_ip(ip),
                "expected metadata/link-local/public IP {blocked} to be rejected"
            );
        }
    }
}
