use std::collections::{HashMap, VecDeque};
use std::fmt;
use std::future::Future;
use std::io;
use std::net::{IpAddr, SocketAddr};
use std::pin::Pin;
use std::sync::atomic::{AtomicBool, AtomicU16, AtomicU64, Ordering};
use std::sync::{Arc, Mutex as StdMutex, RwLock};
use std::task::{Context, Poll};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use axum::body::Body;
use axum::extract::{Path, State};
use axum::http::header::{HeaderName, HeaderValue};
use axum::http::{HeaderMap, Method, StatusCode, Uri};
use axum::response::{IntoResponse, Response};
use axum::routing::any;
use axum::Router;
use bytes::Bytes;
use emby_api::net_guard::{
    blocked_cross_origin_dns_message, canonicalize_ip_addr as canonicalize_ip,
    is_active_apple_utun_vpn_ip, is_always_blocked_cross_origin_ip, is_known_tun_fake_ip_v6,
    is_loopback_ip, is_private_lan_ip, is_system_proxied_dns_ip_blocked, is_tun_fake_ip_v4,
    sanitize_tun_dns_addrs,
};
use emby_api::{
    fnos_build_authx_header, fnos_sorted_query_material, is_hls_stream_url,
    normalize_http_proxy_url, redact_url_origin_only, strip_same_origin_url_credentials,
    FNOS_CLIENT_VERSION,
};
use futures_core::Stream;
use rand::rngs::OsRng;
use rand::RngCore;
use reqwest::dns::{Addrs, Name, Resolve, Resolving};
use thiserror::Error;
use tokio::net::TcpListener;
use tokio::sync::{mpsc, oneshot, Mutex as AsyncMutex, Notify, OwnedMutexGuard};
use url::Url;

pub const DEFAULT_MAX_ACTIVE_GRANTS: usize = 48;
pub const APPLE_MAX_ACTIVE_GRANTS: usize = 96;
pub const DEFAULT_GRANT_TTL: Duration = Duration::from_secs(6 * 3600);
pub const DEFAULT_REDIRECT_CACHE_TTL: Duration = Duration::from_secs(5 * 60);
const MAX_REDIRECT_HOPS: usize = 5;
// 48 chunks (~768 KiB at 16 KiB TLS records): absorbs cross-region high-BDP RTT jitter without
// blocking upstream TCP reads, while remaining strictly below the 32-bit 4 MiB per-session budget.
const STREAM_BACKPRESSURE_CHUNKS: usize = 48;
const MAX_SESSION_CLIENTS_PER_GRANT: usize = 4;
const SESSION_CLIENT_IDLE_TTL: Duration = Duration::from_secs(60);

/// Factory injected by `emby-api` to construct a single-playback-session `reqwest::Client`
/// bound to an immutable, already-validated [`Resolve`] instance and optional HTTP proxy URL
/// (keeps all `reqwest::Client` construction inside `emby-api`).
pub type SessionMediaClientFactory =
    Arc<dyn Fn(Arc<dyn Resolve>, Option<String>) -> Result<reqwest::Client, String> + Send + Sync>;

/// Optional OS/environment HTTP proxy lookup injected on desktop/mobile Apple targets so
/// non-TUN macOS `SCDynamicStore` HTTP/HTTPS system proxies pass peer-IP verification cleanly.
pub type SystemProxyDetector = Arc<dyn Fn(&Url) -> Option<String> + Send + Sync>;

const FORWARDED_REQUEST_HEADERS: &[&str] =
    &["range", "if-range", "if-none-match", "if-modified-since"];

const FORWARDED_RESPONSE_HEADERS: &[&str] = &[
    "content-type",
    "content-length",
    "content-range",
    "accept-ranges",
    "etag",
    "last-modified",
    "cache-control",
    "content-disposition",
    "content-encoding",
    "retry-after",
];

#[derive(Debug, Error)]
pub enum RelayError {
    #[error("invalid relay target URL: {0}")]
    InvalidTarget(String),

    #[error("relay grant generation or resolve sequence became stale before registration")]
    StaleGeneration,

    #[error("failed to bind loopback media relay port: {0}")]
    BindFailed(String),

    #[error("relay internal registry state poisoned: {0}")]
    InternalStatePoisoned(&'static str),
}

/// Pluggable async DNS lookup backing [`RelayDnsResolver`] so tests can deterministically verify
/// per-request DNS pinning, concurrency isolation, and DNS rebinding protection.
pub trait AsyncDnsLookup: Send + Sync {
    fn lookup(
        &self,
        host: &str,
        port: u16,
    ) -> Pin<Box<dyn Future<Output = io::Result<Vec<SocketAddr>>> + Send + '_>>;
}

pub struct TokioDnsLookup;

impl AsyncDnsLookup for TokioDnsLookup {
    fn lookup(
        &self,
        host: &str,
        port: u16,
    ) -> Pin<Box<dyn Future<Output = io::Result<Vec<SocketAddr>>> + Send + '_>> {
        let host_owned = host.to_string();
        Box::pin(async move {
            let iter = tokio::net::lookup_host((host_owned.as_str(), port)).await?;
            Ok(iter.collect())
        })
    }
}

/// Request-scoped exclusive pinned DNS resolver bound directly into `reqwest::Client`
/// (paired with `.pool_max_idle_per_host(0)` in `emby-api`).
///
/// Guarantees:
/// - Acquires a per-host async handshake lock (raceable against grant revocation) covering ONLY
///   `DNS lookup -> pin -> req.send() response headers -> peer IP verification`; released immediately
///   before multi-hour streaming body transfer begins.
/// - Because only ONE request pins a hostname at any instant AND idle connection pooling is disabled,
///   `reqwest` connects strictly to THIS request's own validated [`SocketAddr`] set (zero concurrent
///   pin clobbering, zero keep-alive pool bypass, zero DNS-rebinding TOCTOU, intact Host & TLS SNI).
/// - Unpinned lookups fail closed with `PermissionDenied`.
pub struct RelayDnsResolver {
    upstream: Arc<dyn AsyncDnsLookup>,
    host_connect_locks: StdMutex<HashMap<String, Arc<AsyncMutex<()>>>>,
    active_pins: RwLock<HashMap<String, Vec<SocketAddr>>>,
    allow_runtime_vpn_tun: bool,
}

impl RelayDnsResolver {
    pub fn system() -> Self {
        Self {
            upstream: Arc::new(TokioDnsLookup),
            host_connect_locks: StdMutex::new(HashMap::new()),
            active_pins: RwLock::new(HashMap::new()),
            allow_runtime_vpn_tun: true,
        }
    }

    pub fn with_lookup(upstream: Arc<dyn AsyncDnsLookup>) -> Self {
        Self {
            upstream,
            host_connect_locks: StdMutex::new(HashMap::new()),
            active_pins: RwLock::new(HashMap::new()),
            allow_runtime_vpn_tun: false,
        }
    }

    fn host_lock_for(&self, host_key: &str) -> Result<Arc<AsyncMutex<()>>, RelayUpstreamFailure> {
        let mut locks = self
            .host_connect_locks
            .lock()
            .map_err(|_| RelayUpstreamFailure::BadGateway("DNS lock table poisoned"))?;
        if locks.len() > 128 {
            locks.retain(|k, v| k == host_key || Arc::strong_count(v) > 1);
        }
        Ok(locks
            .entry(host_key.to_string())
            .or_insert_with(|| Arc::new(AsyncMutex::new(())))
            .clone())
    }

    async fn resolve_and_pin_exclusive(
        self: &Arc<Self>,
        target_url: &Url,
        auth: &RelayAuthSnapshot,
        grant: &Arc<MediaRelayGrant>,
    ) -> Result<Option<DnsPinGuard>, RelayUpstreamFailure> {
        let Some(raw_host) = target_url.host_str() else {
            return Err(RelayUpstreamFailure::BadGateway(
                "blocked upstream URL without host",
            ));
        };
        let host = raw_host
            .trim()
            .trim_start_matches('[')
            .trim_end_matches(']');
        if host.parse::<IpAddr>().is_ok() {
            return Ok(None);
        }

        let host_key = host.to_ascii_lowercase();
        let host_mutex = self.host_lock_for(&host_key)?;
        let lock_fut = host_mutex.lock_owned();
        tokio::pin!(lock_fut);
        let lock_notified = grant.revoked_notify.notified();
        tokio::pin!(lock_notified);
        if grant.is_revoked() {
            return Err(RelayUpstreamFailure::Revoked);
        }
        let host_lock_guard = tokio::select! {
            biased;
            _ = &mut lock_notified => return Err(RelayUpstreamFailure::Revoked),
            guard = &mut lock_fut => {
                if grant.is_revoked() {
                    return Err(RelayUpstreamFailure::Revoked);
                }
                guard
            }
        };

        let port = target_url.port_or_known_default().unwrap_or(80);
        let lookup_fut = self.upstream.lookup(host, port);
        tokio::pin!(lookup_fut);
        let dns_notified = grant.revoked_notify.notified();
        tokio::pin!(dns_notified);
        if grant.is_revoked() {
            return Err(RelayUpstreamFailure::Revoked);
        }
        let resolved_addrs = tokio::select! {
            biased;
            _ = &mut dns_notified => return Err(RelayUpstreamFailure::Revoked),
            res = &mut lookup_fut => {
                if grant.is_revoked() {
                    return Err(RelayUpstreamFailure::Revoked);
                }
                res.map_err(|_| RelayUpstreamFailure::BadGateway("upstream DNS resolution failed"))?
            }
        };

        let resolved_addrs = sanitize_tun_dns_addrs(resolved_addrs, self.allow_runtime_vpn_tun);
        if resolved_addrs.is_empty() {
            return Err(RelayUpstreamFailure::BadGateway(
                "upstream DNS returned no addresses",
            ));
        }

        if !auth.matches_origin(target_url) {
            let hop_has_public = resolved_addrs
                .iter()
                .any(|sa| is_public_internet_ip(sa.ip()));
            let effective_origin = if hop_has_public {
                "__external_untrusted__.invalid"
            } else {
                auth.origin_host.as_str()
            };
            for addr in &resolved_addrs {
                if !is_cross_origin_dns_ip_allowed(
                    addr.ip(),
                    effective_origin,
                    self.allow_runtime_vpn_tun,
                ) {
                    return Err(RelayUpstreamFailure::BadGateway(
                        blocked_cross_origin_dns_message(addr.ip()),
                    ));
                }
            }
        }

        {
            let Ok(mut map) = self.active_pins.write() else {
                return Err(RelayUpstreamFailure::BadGateway("DNS pin lock poisoned"));
            };
            map.insert(host_key.clone(), resolved_addrs.clone());
        }

        Ok(Some(DnsPinGuard {
            resolver: Arc::clone(self),
            host_key,
            validated_addrs: resolved_addrs,
            _host_lock: host_lock_guard,
        }))
    }

    fn clear_pin(&self, host_key: &str) {
        if let Ok(mut map) = self.active_pins.write() {
            map.remove(host_key);
        }
    }

    /// Perform revocable real-time DNS lookup and cross-origin IP boundary validation WITHOUT
    /// touching the shared mutable `active_pins` map. Used when single-session pinned HTTP clients
    /// isolate each validated `(scheme, host, port, addrs)` pool inside the owning grant.
    async fn resolve_validated_addrs(
        &self,
        target_url: &Url,
        auth: &RelayAuthSnapshot,
        grant: &Arc<MediaRelayGrant>,
    ) -> Result<Vec<SocketAddr>, RelayUpstreamFailure> {
        let Some(raw_host) = target_url.host_str() else {
            return Err(RelayUpstreamFailure::BadGateway(
                "blocked upstream URL without host",
            ));
        };
        let host = raw_host
            .trim()
            .trim_start_matches('[')
            .trim_end_matches(']');
        let port = target_url.port_or_known_default().unwrap_or(80);
        if let Ok(ip) = host.parse::<IpAddr>() {
            return Ok(vec![SocketAddr::new(ip, port)]);
        }

        let lookup_fut = self.upstream.lookup(host, port);
        tokio::pin!(lookup_fut);
        let dns_notified = grant.revoked_notify.notified();
        tokio::pin!(dns_notified);
        if grant.is_revoked() {
            return Err(RelayUpstreamFailure::Revoked);
        }
        let resolved_addrs = tokio::select! {
            biased;
            _ = &mut dns_notified => return Err(RelayUpstreamFailure::Revoked),
            res = &mut lookup_fut => {
                if grant.is_revoked() {
                    return Err(RelayUpstreamFailure::Revoked);
                }
                res.map_err(|_| RelayUpstreamFailure::BadGateway("upstream DNS resolution failed"))?
            }
        };

        let resolved_addrs = sanitize_tun_dns_addrs(resolved_addrs, self.allow_runtime_vpn_tun);
        if resolved_addrs.is_empty() {
            return Err(RelayUpstreamFailure::BadGateway(
                "upstream DNS returned no addresses",
            ));
        }

        if !auth.matches_origin(target_url) {
            let hop_has_public = resolved_addrs
                .iter()
                .any(|sa| is_public_internet_ip(sa.ip()));
            let effective_origin = if hop_has_public {
                "__external_untrusted__.invalid"
            } else {
                auth.origin_host.as_str()
            };
            for addr in &resolved_addrs {
                if !is_cross_origin_dns_ip_allowed(
                    addr.ip(),
                    effective_origin,
                    self.allow_runtime_vpn_tun,
                ) {
                    return Err(RelayUpstreamFailure::BadGateway(
                        blocked_cross_origin_dns_message(addr.ip()),
                    ));
                }
            }
        }

        Ok(resolved_addrs)
    }

    /// Lightweight cross-origin DNS safety check when forwarding a hostname through a detected OS
    /// system HTTP proxy (e.g. Clash Mi / Surge / Shadowrocket `127.0.0.1:<port>`):
    /// - Literal IPs / `localhost` were already checked by `validate_cross_origin_host_literal`.
    /// - Local DNS lookup failures, Fake-IPs (`198.18/15`, `172.19/16`, `100.64/10`, `10/8`,
    ///   `fc00::/7`), and ISP-poisoned placeholders (`0.0.0.0`, `::`, `127.0.0.1`) are NOT blocked
    ///   because the trusted system HTTP proxy resolves the hostname remotely.
    /// - Still blocks cloud metadata (`169.254/16`, `fe80::/10`), multicast/broadcast, active
    ///   physical `en*`/`bridge*` LAN subnets, and non-TUN `192.168/16`.
    async fn validate_system_proxied_cross_origin_dns(
        &self,
        target_url: &Url,
        auth: &RelayAuthSnapshot,
        grant: &Arc<MediaRelayGrant>,
    ) -> Result<(), RelayUpstreamFailure> {
        let Some(raw_host) = target_url.host_str() else {
            return Err(RelayUpstreamFailure::BadGateway(
                "blocked upstream URL without host",
            ));
        };
        let host = raw_host
            .trim()
            .trim_start_matches('[')
            .trim_end_matches(']');
        if host.parse::<IpAddr>().is_ok() {
            return Ok(());
        }
        let port = target_url.port_or_known_default().unwrap_or(80);
        let lookup_fut = self.upstream.lookup(host, port);
        tokio::pin!(lookup_fut);
        let dns_notified = grant.revoked_notify.notified();
        tokio::pin!(dns_notified);
        if grant.is_revoked() {
            return Err(RelayUpstreamFailure::Revoked);
        }
        let lookup_res = tokio::select! {
            biased;
            _ = &mut dns_notified => return Err(RelayUpstreamFailure::Revoked),
            res = &mut lookup_fut => {
                if grant.is_revoked() {
                    return Err(RelayUpstreamFailure::Revoked);
                }
                res
            }
        };
        let Ok(resolved_addrs) = lookup_res else {
            // Remote hostnames under a system HTTP proxy may fail raw local DNS.
            return Ok(());
        };
        let sanitized = sanitize_tun_dns_addrs(resolved_addrs, self.allow_runtime_vpn_tun);
        let hop_has_public = sanitized
            .iter()
            .any(|sa| is_public_internet_ip(sa.ip()) && !is_tun_fake_ip_v4(sa.ip()));
        let origin_allows_private = !hop_has_public
            && (is_private_lan_host_str(&auth.origin_host)
                || is_loopback_host_str(&auth.origin_host));
        for addr in &sanitized {
            if is_system_proxied_dns_ip_blocked(
                addr.ip(),
                origin_allows_private,
                self.allow_runtime_vpn_tun,
            ) {
                return Err(RelayUpstreamFailure::BadGateway(
                    blocked_cross_origin_dns_message(addr.ip()),
                ));
            }
        }
        Ok(())
    }

    /// Resolve the user-configured HTTP proxy host itself (LAN/private proxy hosts such as
    /// `192.168.1.10:7890` are explicitly allowed because the user trusts this proxy endpoint).
    async fn resolve_proxy_addrs(
        &self,
        proxy_url: &Url,
        grant: &Arc<MediaRelayGrant>,
    ) -> Result<Vec<SocketAddr>, RelayUpstreamFailure> {
        let Some(raw_host) = proxy_url.host_str() else {
            return Err(RelayUpstreamFailure::BadGateway("proxy URL missing host"));
        };
        let host = raw_host
            .trim()
            .trim_start_matches('[')
            .trim_end_matches(']');
        let Some(port) = proxy_url.port().filter(|&p| p > 0) else {
            return Err(RelayUpstreamFailure::BadGateway("proxy URL missing port"));
        };
        if let Ok(ip) = host.parse::<IpAddr>() {
            return Ok(vec![SocketAddr::new(ip, port)]);
        }

        let lookup_fut = self.upstream.lookup(host, port);
        tokio::pin!(lookup_fut);
        let dns_notified = grant.revoked_notify.notified();
        tokio::pin!(dns_notified);
        if grant.is_revoked() {
            return Err(RelayUpstreamFailure::Revoked);
        }
        let resolved_addrs = tokio::select! {
            biased;
            _ = &mut dns_notified => return Err(RelayUpstreamFailure::Revoked),
            res = &mut lookup_fut => {
                if grant.is_revoked() {
                    return Err(RelayUpstreamFailure::Revoked);
                }
                res.map_err(|_| RelayUpstreamFailure::BadGateway("proxy DNS resolution failed"))?
            }
        };
        if resolved_addrs.is_empty() {
            return Err(RelayUpstreamFailure::BadGateway(
                "proxy DNS returned no addresses",
            ));
        }
        Ok(resolved_addrs)
    }
}

/// Immutable per-key DNS resolver bound into a grant-local HTTP/2 + keep-alive client.
/// Fails closed if invoked for any hostname other than its pinned target.
struct StaticPinnedDnsResolver {
    expected_host: String,
    addrs: Vec<SocketAddr>,
}

impl Resolve for StaticPinnedDnsResolver {
    fn resolve(&self, name: Name) -> Resolving {
        let req_host = name.as_str().trim().to_ascii_lowercase();
        let result: Result<Addrs, Box<dyn std::error::Error + Send + Sync>> =
            if req_host == self.expected_host && !self.addrs.is_empty() {
                Ok(Box::new(self.addrs.clone().into_iter()))
            } else {
                Err(Box::new(io::Error::new(
                    io::ErrorKind::PermissionDenied,
                    "unexpected host on static pinned session relay resolver",
                )))
            };
        Box::pin(async move { result })
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
struct PinnedClientKey {
    scheme: String,
    host: String,
    port: u16,
    proxy_url: Option<String>,
    addrs: Vec<SocketAddr>,
}

fn canonicalize_addrs_for_pin_key(addrs: &[SocketAddr]) -> Vec<SocketAddr> {
    let mut canonical: Vec<SocketAddr> = addrs
        .iter()
        .map(|a| SocketAddr::new(canonicalize_ip(a.ip()), a.port()))
        .collect();
    canonical.sort();
    canonical.dedup();
    canonical
}

fn verify_peer_in_allowed_addrs(
    validated_addrs: &[SocketAddr],
    peer: Option<SocketAddr>,
) -> Result<(), RelayUpstreamFailure> {
    let Some(actual) = peer else {
        return Err(RelayUpstreamFailure::BadGateway(
            "upstream connected peer IP unavailable",
        ));
    };
    let actual_canon = canonicalize_ip(actual.ip());
    if !validated_addrs
        .iter()
        .any(|allowed| canonicalize_ip(allowed.ip()) == actual_canon)
    {
        return Err(RelayUpstreamFailure::BadGateway(
            "upstream connected peer IP mismatch",
        ));
    }
    Ok(())
}

struct DnsPinGuard {
    resolver: Arc<RelayDnsResolver>,
    host_key: String,
    validated_addrs: Vec<SocketAddr>,
    _host_lock: OwnedMutexGuard<()>,
}

impl DnsPinGuard {
    fn verify_connected_peer(&self, peer: Option<SocketAddr>) -> Result<(), RelayUpstreamFailure> {
        verify_peer_in_allowed_addrs(&self.validated_addrs, peer)
    }
}

impl Drop for DnsPinGuard {
    fn drop(&mut self) {
        self.resolver.clear_pin(&self.host_key);
    }
}

impl Resolve for RelayDnsResolver {
    fn resolve(&self, name: Name) -> Resolving {
        let host_key = name.as_str().trim().to_ascii_lowercase();
        let result: Result<Addrs, Box<dyn std::error::Error + Send + Sync>> =
            match self.active_pins.read() {
                Ok(map) => {
                    if let Some(addrs) = map.get(&host_key).filter(|v| !v.is_empty()) {
                        Ok(Box::new(addrs.clone().into_iter()))
                    } else {
                        Err(Box::new(io::Error::new(
                            io::ErrorKind::PermissionDenied,
                            "unpinned relay DNS lookup rejected",
                        )))
                    }
                }
                Err(_) => Err(Box::new(io::Error::other("DNS pin lock poisoned"))),
            };
        Box::pin(async move { result })
    }
}

/// Immutable origin-bound auth snapshot frozen when a playback session registers its media grant.
#[derive(Clone)]
pub struct RelayAuthSnapshot {
    pub server_id: String,
    pub origin_scheme: String,
    pub origin_host: String,
    pub origin_port: u16,
    pub auth_header_name: String,
    pub authorization_header: String,
    pub secondary_header_name: Option<String>,
    pub secondary_header_value: Option<String>,
    pub fnos_signing_secret: Option<String>,
    pub proxy_url: Option<String>,
}

impl fmt::Debug for RelayAuthSnapshot {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("RelayAuthSnapshot")
            .field("server_id", &self.server_id)
            .field("origin_scheme", &self.origin_scheme)
            .field("origin_host", &self.origin_host)
            .field("origin_port", &self.origin_port)
            .field("auth_header_name", &self.auth_header_name)
            .field("authorization_header", &"<redacted>")
            .field("secondary_header_name", &self.secondary_header_name)
            .field(
                "secondary_header_value",
                &self.secondary_header_value.as_ref().map(|_| "<redacted>"),
            )
            .field(
                "fnos_signing_secret",
                &self.fnos_signing_secret.as_ref().map(|_| "<redacted>"),
            )
            .field("proxy_url", &self.proxy_url)
            .finish()
    }
}

impl RelayAuthSnapshot {
    pub fn matches_origin(&self, url: &Url) -> bool {
        let Some(host) = url.host_str() else {
            return false;
        };
        let Some(port) = url.port_or_known_default() else {
            return false;
        };
        url.scheme().eq_ignore_ascii_case(&self.origin_scheme)
            && host.eq_ignore_ascii_case(&self.origin_host)
            && port == self.origin_port
    }
}

#[derive(Clone)]
pub struct RelayGrantSpec {
    pub target_url: String,
    pub allow_cross_protocol_downgrade: bool,
}

impl fmt::Debug for RelayGrantSpec {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("RelayGrantSpec")
            .field("target_url", &redact_url_origin_only(&self.target_url))
            .field(
                "allow_cross_protocol_downgrade",
                &self.allow_cross_protocol_downgrade,
            )
            .finish()
    }
}

#[derive(Clone)]
pub struct RelayGrantInput {
    pub client_session_id: String,
    pub target_url: String,
    pub auth: RelayAuthSnapshot,
    pub allow_cross_protocol_downgrade: bool,
}

impl fmt::Debug for RelayGrantInput {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("RelayGrantInput")
            .field("client_session_id", &self.client_session_id)
            .field("target_url", &redact_url_origin_only(&self.target_url))
            .field("auth", &self.auth)
            .field(
                "allow_cross_protocol_downgrade",
                &self.allow_cross_protocol_downgrade,
            )
            .finish()
    }
}

/// Atomic per-session batch registration payload ensuring a playback plan's primary video stream
/// can NEVER be evicted by its own external subtitles or by stale/cancelled older resolutions.
#[derive(Clone)]
pub struct RelaySessionGrantBatch {
    pub expected_generation: u64,
    pub resolve_seq: Option<u64>,
    pub client_session_id: String,
    pub auth: RelayAuthSnapshot,
    pub primary_stream: RelayGrantSpec,
    pub external_subtitles: Vec<RelayGrantSpec>,
}

impl fmt::Debug for RelaySessionGrantBatch {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("RelaySessionGrantBatch")
            .field("expected_generation", &self.expected_generation)
            .field("resolve_seq", &self.resolve_seq)
            .field("client_session_id", &self.client_session_id)
            .field("auth", &self.auth)
            .field("primary_stream", &self.primary_stream)
            .field("external_subtitles_count", &self.external_subtitles.len())
            .finish()
    }
}

#[derive(Clone, PartialEq, Eq)]
pub struct RelaySessionGrantResult {
    pub primary_url: String,
    pub subtitle_urls: Vec<Option<String>>,
}

impl fmt::Debug for RelaySessionGrantResult {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("RelaySessionGrantResult")
            .field("primary_url", &redact_url_origin_only(&self.primary_url))
            .field(
                "subtitle_urls_granted",
                &self.subtitle_urls.iter().filter(|u| u.is_some()).count(),
            )
            .finish()
    }
}

#[derive(Debug, Clone)]
struct CachedRedirect {
    version: u64,
    target_url: Url,
    left_origin: bool,
    entered_public: bool,
    expires_at: Instant,
}

#[derive(Debug, Default)]
struct PerMethodRedirectCache {
    get: Option<CachedRedirect>,
    head: Option<CachedRedirect>,
}

const MAX_HLS_SUBRESOURCES_PER_GRANT: usize = 32_768;

#[derive(Clone)]
struct HlsSubresourceEntry {
    target_url: Url,
    /// Latches `true` once any hop/playlist left `grant.auth`'s origin (permanently strips auth headers).
    left_origin: bool,
    /// Latches `true` once any hop/playlist crossed onto a public-internet host (permanently blocks
    /// bouncing back into private LAN `192.168.x.x` / `10.x.x.x` / `100.64.x.x` or loopback `127.0.0.1`).
    entered_public_internet: bool,
}

#[derive(Default)]
struct HlsSubresourceTable {
    next_seq: u64,
    by_id: HashMap<String, HlsSubresourceEntry>,
    by_key: HashMap<(String, bool, bool), String>,
    order: VecDeque<String>,
}

impl HlsSubresourceTable {
    fn register(
        &mut self,
        target_url: Url,
        left_origin: bool,
        entered_public_internet: bool,
    ) -> Option<String> {
        let key = (
            target_url.as_str().to_string(),
            left_origin,
            entered_public_internet,
        );
        if let Some(existing) = self.by_key.get(&key) {
            return Some(existing.clone());
        }
        if self.by_id.len() >= MAX_HLS_SUBRESOURCES_PER_GRANT {
            // Fail closed on abnormally huge playlists instead of FIFO-evicting initial segments.
            return None;
        }
        self.next_seq = self.next_seq.wrapping_add(1);
        let mut nonce = [0u8; 8];
        OsRng.fill_bytes(&mut nonce);
        let hex: String = nonce.iter().map(|b| format!("{b:02x}")).collect();
        let sub_id = format!("s{}_{}", self.next_seq, hex);
        self.by_key.insert(key, sub_id.clone());
        self.by_id.insert(
            sub_id.clone(),
            HlsSubresourceEntry {
                target_url,
                left_origin,
                entered_public_internet,
            },
        );
        self.order.push_back(sub_id.clone());
        Some(sub_id)
    }

    fn lookup(&self, sub_id: &str) -> Option<HlsSubresourceEntry> {
        self.by_id.get(sub_id).cloned()
    }

    fn clear(&mut self) {
        self.by_id.clear();
        self.by_key.clear();
        self.order.clear();
    }
}

struct MediaRelayGrant {
    target_url: Url,
    auth: RelayAuthSnapshot,
    allow_cross_protocol_downgrade: bool,
    expires_at: Instant,
    revoked: AtomicBool,
    revoked_notify: Notify,
    cache_version_seq: AtomicU64,
    redirect_cache: RwLock<PerMethodRedirectCache>,
    session_clients: StdMutex<HashMap<PinnedClientKey, (Instant, reqwest::Client)>>,
    hls_subresources: StdMutex<HlsSubresourceTable>,
}

impl MediaRelayGrant {
    fn new(
        target_url: Url,
        auth: RelayAuthSnapshot,
        allow_cross_protocol_downgrade: bool,
        expires_at: Instant,
    ) -> Self {
        Self {
            target_url,
            auth,
            allow_cross_protocol_downgrade,
            expires_at,
            revoked: AtomicBool::new(false),
            revoked_notify: Notify::new(),
            cache_version_seq: AtomicU64::new(0),
            redirect_cache: RwLock::new(PerMethodRedirectCache::default()),
            session_clients: StdMutex::new(HashMap::new()),
            hls_subresources: StdMutex::new(HlsSubresourceTable::default()),
        }
    }

    fn is_revoked(&self) -> bool {
        self.revoked.load(Ordering::Acquire)
    }

    fn mark_revoked(&self) {
        self.revoked.store(true, Ordering::Release);
        if let Ok(mut clients) = self.session_clients.lock() {
            clients.clear();
        }
        if let Ok(mut subs) = self.hls_subresources.lock() {
            subs.clear();
        }
        self.revoked_notify.notify_waiters();
    }

    fn register_hls_subresource(
        &self,
        target_url: Url,
        left_origin: bool,
        entered_public_internet: bool,
    ) -> Option<String> {
        if self.is_revoked() {
            return None;
        }
        let mut guard = self.hls_subresources.lock().ok()?;
        if self.is_revoked() {
            guard.clear();
            return None;
        }
        guard.register(target_url, left_origin, entered_public_internet)
    }

    fn lookup_hls_subresource(&self, sub_id: &str) -> Option<HlsSubresourceEntry> {
        if self.is_revoked() {
            return None;
        }
        self.hls_subresources.lock().ok()?.lookup(sub_id)
    }

    fn get_or_create_session_client(
        &self,
        key: PinnedClientKey,
        host_key: String,
        dial_addrs: Vec<SocketAddr>,
        proxy_url: Option<String>,
        factory: &SessionMediaClientFactory,
    ) -> Result<reqwest::Client, RelayUpstreamFailure> {
        let now = Instant::now();
        {
            let mut guard = self
                .session_clients
                .lock()
                .map_err(|_| RelayUpstreamFailure::BadGateway("session client lock poisoned"))?;
            if self.is_revoked() {
                guard.clear();
                return Err(RelayUpstreamFailure::Revoked);
            }
            if let Some((last_used, client)) = guard.get_mut(&key) {
                if now.duration_since(*last_used) < SESSION_CLIENT_IDLE_TTL {
                    *last_used = now;
                    return Ok(client.clone());
                }
            }
        }

        let resolver: Arc<dyn Resolve> = Arc::new(StaticPinnedDnsResolver {
            expected_host: host_key,
            addrs: dial_addrs,
        });
        let created = factory(resolver, proxy_url)
            .map_err(|_| RelayUpstreamFailure::BadGateway("failed to build session HTTP client"))?;

        let mut guard = self
            .session_clients
            .lock()
            .map_err(|_| RelayUpstreamFailure::BadGateway("session client lock poisoned"))?;
        if self.is_revoked() {
            guard.clear();
            return Err(RelayUpstreamFailure::Revoked);
        }
        let insert_now = Instant::now();
        guard.retain(|_, (ts, _)| insert_now.duration_since(*ts) < SESSION_CLIENT_IDLE_TTL);
        if let Some((last_used, existing)) = guard.get_mut(&key) {
            *last_used = insert_now;
            return Ok(existing.clone());
        }
        if guard.len() >= MAX_SESSION_CLIENTS_PER_GRANT {
            if let Some(oldest_key) = guard
                .iter()
                .min_by_key(|(_, (ts, _))| *ts)
                .map(|(k, _)| k.clone())
            {
                guard.remove(&oldest_key);
            }
        }
        guard.insert(key, (insert_now, created.clone()));
        Ok(created)
    }

    #[cfg(test)]
    fn session_client_count(&self) -> usize {
        self.session_clients
            .lock()
            .map(|guard| guard.len())
            .unwrap_or(0)
    }

    fn cached_target(&self, method: &Method, now: Instant) -> Option<(u64, Url, bool, bool)> {
        let guard = self.redirect_cache.read().ok()?;
        let slot = if *method == Method::HEAD {
            guard.head.as_ref()
        } else {
            guard.get.as_ref()
        };
        slot.filter(|entry| now < entry.expires_at).map(|entry| {
            (
                entry.version,
                entry.target_url.clone(),
                entry.left_origin,
                entry.entered_public,
            )
        })
    }

    fn store_cached_target(
        &self,
        method: &Method,
        target_url: Url,
        left_origin: bool,
        entered_public: bool,
        ttl: Duration,
        now: Instant,
    ) {
        if self.is_revoked() {
            return;
        }
        let version = self.cache_version_seq.fetch_add(1, Ordering::AcqRel) + 1;
        if let Ok(mut guard) = self.redirect_cache.write() {
            let entry = Some(CachedRedirect {
                version,
                target_url,
                left_origin,
                entered_public,
                expires_at: now + ttl,
            });
            if *method == Method::HEAD {
                guard.head = entry;
            } else {
                guard.get = entry;
            }
        }
    }

    fn clear_cached_target_if_version(&self, method: &Method, expected_version: u64) {
        if let Ok(mut guard) = self.redirect_cache.write() {
            let slot = if *method == Method::HEAD {
                &mut guard.head
            } else {
                &mut guard.get
            };
            if slot.as_ref().is_some_and(|e| e.version == expected_version) {
                *slot = None;
            }
        }
    }
}

/// Unified lock-protected authorization registry: generation, issued resolve sequence, committed
/// resolve sequence, active grants, and whole-session FIFO order share ONE single lock boundary.
#[derive(Default)]
struct GrantRegistry {
    generation: u64,
    latest_issued_resolve_seq: u64,
    latest_committed_resolve_seq: u64,
    grants: HashMap<String, Arc<MediaRelayGrant>>,
    session_tokens: HashMap<String, Vec<String>>,
    session_order: VecDeque<String>,
}

impl GrantRegistry {
    fn issue_resolve_seq(&mut self) -> u64 {
        self.latest_issued_resolve_seq = self.latest_issued_resolve_seq.wrapping_add(1);
        self.latest_issued_resolve_seq
    }

    fn is_resolve_seq_current(&self, seq: u64) -> bool {
        seq >= self.latest_issued_resolve_seq && seq >= self.latest_committed_resolve_seq
    }

    fn purge_expired(&mut self, now: Instant) {
        let expired: Vec<String> = self
            .grants
            .iter()
            .filter(|(_, g)| now >= g.expires_at || g.is_revoked())
            .map(|(tok, _)| tok.clone())
            .collect();
        if expired.is_empty() {
            return;
        }
        for tok in &expired {
            if let Some(grant) = self.grants.remove(tok) {
                grant.mark_revoked();
            }
        }
        self.session_tokens.retain(|_, toks| {
            toks.retain(|t| self.grants.contains_key(t));
            !toks.is_empty()
        });
        self.session_order
            .retain(|sid| self.session_tokens.contains_key(sid));
    }

    fn evict_session(&mut self, session_id: &str) -> usize {
        let Some(tokens) = self.session_tokens.remove(session_id) else {
            return 0;
        };
        let mut removed = 0usize;
        for tok in tokens {
            if let Some(grant) = self.grants.remove(&tok) {
                grant.mark_revoked();
                removed += 1;
            }
        }
        self.session_order.retain(|sid| sid != session_id);
        removed
    }

    #[allow(clippy::too_many_arguments)]
    fn insert_session_batch(
        &mut self,
        expected_generation: Option<u64>,
        resolve_seq: Option<u64>,
        session_id: &str,
        primary: (String, Arc<MediaRelayGrant>),
        subtitles: Vec<(usize, String, Arc<MediaRelayGrant>)>,
        max_grants: usize,
        now: Instant,
    ) -> Result<Vec<(usize, String)>, RelayError> {
        self.purge_expired(now);
        if let Some(expected) = expected_generation {
            if self.generation != expected {
                return Err(RelayError::StaleGeneration);
            }
        }
        if let Some(seq) = resolve_seq {
            // Checked inside the exact same write lock that issues resolve sequences, eliminating
            // the "B issued but not yet committed" FIFO eviction window (P1-02).
            if !self.is_resolve_seq_current(seq) {
                return Err(RelayError::StaleGeneration);
            }
        }

        let cap = max_grants.max(1);
        self.evict_session(session_id);

        let allowed_subs = cap.saturating_sub(1);
        let kept_subs: Vec<(usize, String, Arc<MediaRelayGrant>)> =
            subtitles.into_iter().take(allowed_subs).collect();
        let needed = 1 + kept_subs.len();

        let is_background_download = session_id.starts_with("dl-");
        while self.grants.len() + needed > cap {
            let victim_idx = if is_background_download {
                // Background offline downloads must NEVER evict active foreground playback grants.
                self.session_order
                    .iter()
                    .position(|sid| sid.starts_with("dl-"))
            } else {
                // Foreground playback prioritizes evicting background downloads first, then oldest playback.
                self.session_order
                    .iter()
                    .position(|sid| sid.starts_with("dl-"))
                    .or(if self.session_order.is_empty() {
                        None
                    } else {
                        Some(0)
                    })
            };
            if let Some(idx) = victim_idx {
                if let Some(oldest_sid) = self.session_order.remove(idx) {
                    if let Some(tokens) = self.session_tokens.remove(&oldest_sid) {
                        for tok in tokens {
                            if let Some(grant) = self.grants.remove(&tok) {
                                grant.mark_revoked();
                            }
                        }
                    }
                }
            } else if is_background_download {
                return Err(RelayError::InvalidTarget(
                    "active foreground playback grants occupy relay capacity".to_string(),
                ));
            } else {
                break;
            }
        }

        let mut session_tok_list = Vec::with_capacity(needed);
        let (primary_tok, primary_grant) = primary;
        self.grants.insert(primary_tok.clone(), primary_grant);
        session_tok_list.push(primary_tok);

        let mut granted_sub_tokens = Vec::with_capacity(kept_subs.len());
        for (idx, sub_tok, sub_grant) in kept_subs {
            self.grants.insert(sub_tok.clone(), sub_grant);
            session_tok_list.push(sub_tok.clone());
            granted_sub_tokens.push((idx, sub_tok));
        }

        self.session_tokens
            .insert(session_id.to_string(), session_tok_list);
        self.session_order.push_back(session_id.to_string());
        if let Some(seq) = resolve_seq {
            self.latest_committed_resolve_seq = self.latest_committed_resolve_seq.max(seq);
        }
        Ok(granted_sub_tokens)
    }

    fn remove_expired_token(&mut self, token: &str) {
        if let Some(removed) = self.grants.remove(token) {
            removed.mark_revoked();
        }
        self.session_tokens.retain(|_, toks| {
            toks.retain(|t| t != token);
            !toks.is_empty()
        });
        self.session_order
            .retain(|sid| self.session_tokens.contains_key(sid));
    }

    fn revoke_session(&mut self, client_session_id: &str) -> usize {
        self.evict_session(client_session_id)
    }

    fn revoke_server(&mut self, server_id: &str) -> usize {
        let matched: Vec<String> = self
            .grants
            .iter()
            .filter(|(_, grant)| grant.auth.server_id == server_id)
            .map(|(tok, _)| tok.clone())
            .collect();
        if matched.is_empty() {
            return 0;
        }
        let mut removed = 0usize;
        for tok in &matched {
            if let Some(grant) = self.grants.remove(tok) {
                grant.mark_revoked();
                removed += 1;
            }
        }
        self.session_tokens.retain(|_, toks| {
            toks.retain(|t| self.grants.contains_key(t));
            !toks.is_empty()
        });
        self.session_order
            .retain(|sid| self.session_tokens.contains_key(sid));
        removed
    }

    fn revoke_all(&mut self) -> usize {
        self.generation = self.generation.wrapping_add(1);
        let removed = self.grants.len();
        for (_, grant) in self.grants.drain() {
            grant.mark_revoked();
        }
        self.session_tokens.clear();
        self.session_order.clear();
        removed
    }
}

#[derive(Clone)]
struct RelayState {
    http: reqwest::Client,
    dns_resolver: Arc<RelayDnsResolver>,
    session_client_factory: Option<SessionMediaClientFactory>,
    system_proxy_detector: Option<SystemProxyDetector>,
    registry: Arc<RwLock<GrantRegistry>>,
    redirect_cache_ttl: Duration,
    listen_port: Arc<AtomicU16>,
}

struct RunningRelay {
    port: u16,
    shutdown_tx: Option<oneshot::Sender<()>>,
}

impl Drop for RunningRelay {
    fn drop(&mut self) {
        if let Some(tx) = self.shutdown_tx.take() {
            let _ = tx.send(());
        }
    }
}

/// Minimal allowlisted loopback media relay server (`127.0.0.1:0`, lazy start, zero byte caching).
pub struct MediaRelayServer {
    state: RelayState,
    running: AsyncMutex<Option<RunningRelay>>,
    max_grants: usize,
    grant_ttl: Duration,
}

impl MediaRelayServer {
    pub fn new(http: reqwest::Client) -> Self {
        Self::new_with_resolver(http, Arc::new(RelayDnsResolver::system()))
    }

    pub fn new_with_resolver(http: reqwest::Client, dns_resolver: Arc<RelayDnsResolver>) -> Self {
        Self::with_config_and_resolver(
            http,
            dns_resolver,
            DEFAULT_MAX_ACTIVE_GRANTS,
            DEFAULT_GRANT_TTL,
            DEFAULT_REDIRECT_CACHE_TTL,
        )
    }

    pub fn new_with_resolver_and_session_factory(
        http: reqwest::Client,
        dns_resolver: Arc<RelayDnsResolver>,
        session_client_factory: SessionMediaClientFactory,
    ) -> Self {
        Self::with_config_resolver_and_session_factory(
            http,
            dns_resolver,
            Some(session_client_factory),
            DEFAULT_MAX_ACTIVE_GRANTS,
            DEFAULT_GRANT_TTL,
            DEFAULT_REDIRECT_CACHE_TTL,
        )
    }

    pub fn with_config(
        http: reqwest::Client,
        max_grants: usize,
        grant_ttl: Duration,
        redirect_cache_ttl: Duration,
    ) -> Self {
        Self::with_config_and_resolver(
            http,
            Arc::new(RelayDnsResolver::system()),
            max_grants,
            grant_ttl,
            redirect_cache_ttl,
        )
    }

    pub fn with_config_and_resolver(
        http: reqwest::Client,
        dns_resolver: Arc<RelayDnsResolver>,
        max_grants: usize,
        grant_ttl: Duration,
        redirect_cache_ttl: Duration,
    ) -> Self {
        Self::with_config_resolver_and_session_factory(
            http,
            dns_resolver,
            None,
            max_grants,
            grant_ttl,
            redirect_cache_ttl,
        )
    }

    pub fn with_config_resolver_and_session_factory(
        http: reqwest::Client,
        dns_resolver: Arc<RelayDnsResolver>,
        session_client_factory: Option<SessionMediaClientFactory>,
        max_grants: usize,
        grant_ttl: Duration,
        redirect_cache_ttl: Duration,
    ) -> Self {
        Self {
            state: RelayState {
                http,
                dns_resolver,
                session_client_factory,
                system_proxy_detector: None,
                registry: Arc::new(RwLock::new(GrantRegistry::default())),
                redirect_cache_ttl,
                listen_port: Arc::new(AtomicU16::new(0)),
            },
            running: AsyncMutex::new(None),
            max_grants: max_grants.max(1),
            grant_ttl,
        }
    }

    pub fn with_system_proxy_detector(mut self, detector: Option<SystemProxyDetector>) -> Self {
        self.state.system_proxy_detector = detector;
        self
    }

    pub async fn is_running(&self) -> bool {
        self.running.lock().await.is_some()
    }

    pub fn current_generation(&self) -> Result<u64, RelayError> {
        self.state
            .registry
            .read()
            .map(|reg| reg.generation)
            .map_err(|_| RelayError::InternalStatePoisoned("registry read lock poisoned"))
    }

    /// Issue a monotonically increasing playback resolution sequence number inside the same
    /// registry write lock used by registration so stale/cancelled older resolutions can never
    /// race past an issued-but-uncommitted newer resolution (P1-02).
    pub fn begin_resolve_request(&self) -> Result<u64, RelayError> {
        self.state
            .registry
            .write()
            .map(|mut reg| reg.issue_resolve_seq())
            .map_err(|_| RelayError::InternalStatePoisoned("registry write lock poisoned"))
    }

    pub fn is_resolve_seq_current(&self, seq: u64) -> Result<bool, RelayError> {
        self.state
            .registry
            .read()
            .map(|reg| reg.is_resolve_seq_current(seq))
            .map_err(|_| RelayError::InternalStatePoisoned("registry read lock poisoned"))
    }

    pub fn active_grant_count(&self) -> usize {
        self.state
            .registry
            .read()
            .map(|reg| reg.grants.len())
            .unwrap_or(0)
    }

    /// Atomically register a playback session's primary video stream + bounded external subtitles
    /// under an expected authorization generation and optional resolve sequence.
    pub async fn register_session_grants(
        &self,
        batch: RelaySessionGrantBatch,
    ) -> Result<RelaySessionGrantResult, RelayError> {
        let clean_session = batch.client_session_id.trim();
        if clean_session.is_empty() {
            return Err(RelayError::InvalidTarget(
                "client_session_id is empty".to_string(),
            ));
        }

        if self.current_generation()? != batch.expected_generation {
            return Err(RelayError::StaleGeneration);
        }
        if let Some(seq) = batch.resolve_seq {
            if !self.is_resolve_seq_current(seq)? {
                return Err(RelayError::StaleGeneration);
            }
        }

        let primary_url =
            validate_target_url_policy(&batch.primary_stream.target_url, &batch.auth)?;
        let mut parsed_subs: Vec<(usize, Url, bool)> =
            Vec::with_capacity(batch.external_subtitles.len());
        for (idx, spec) in batch.external_subtitles.iter().enumerate() {
            let parsed = validate_target_url_policy(&spec.target_url, &batch.auth)?;
            parsed_subs.push((idx, parsed, spec.allow_cross_protocol_downgrade));
        }

        let port = self.ensure_started().await?;
        let now = Instant::now();
        let expires_at = now + self.grant_ttl;

        let primary_is_hls = is_hls_stream_url(primary_url.as_str());
        let primary_token = generate_grant_token();
        let primary_grant = Arc::new(MediaRelayGrant::new(
            primary_url,
            batch.auth.clone(),
            batch.primary_stream.allow_cross_protocol_downgrade,
            expires_at,
        ));

        let mut prepared_subs = Vec::with_capacity(parsed_subs.len());
        for (idx, sub_url, allow_downgrade) in parsed_subs {
            let sub_tok = generate_grant_token();
            let sub_grant = Arc::new(MediaRelayGrant::new(
                sub_url,
                batch.auth.clone(),
                allow_downgrade,
                expires_at,
            ));
            prepared_subs.push((idx, sub_tok, sub_grant));
        }

        let granted_sub_tokens = {
            let mut reg =
                self.state.registry.write().map_err(|_| {
                    RelayError::InternalStatePoisoned("registry write lock poisoned")
                })?;
            reg.insert_session_batch(
                Some(batch.expected_generation),
                batch.resolve_seq,
                clean_session,
                (primary_token.clone(), primary_grant),
                prepared_subs,
                self.max_grants,
                now,
            )?
        };

        let mut subtitle_urls = vec![None; batch.external_subtitles.len()];
        for (idx, tok) in granted_sub_tokens {
            if let Some(slot) = subtitle_urls.get_mut(idx) {
                *slot = Some(format!("http://127.0.0.1:{port}/r/{tok}"));
            }
        }

        let primary_relay_url = if primary_is_hls {
            format!("http://127.0.0.1:{port}/r/{primary_token}/playlist.m3u8")
        } else {
            format!("http://127.0.0.1:{port}/r/{primary_token}")
        };

        Ok(RelaySessionGrantResult {
            primary_url: primary_relay_url,
            subtitle_urls,
        })
    }

    pub async fn register_grant(&self, input: RelayGrantInput) -> Result<String, RelayError> {
        let gen = self.current_generation()?;
        let res = self
            .register_session_grants(RelaySessionGrantBatch {
                expected_generation: gen,
                resolve_seq: None,
                client_session_id: input.client_session_id,
                auth: input.auth,
                primary_stream: RelayGrantSpec {
                    target_url: input.target_url,
                    allow_cross_protocol_downgrade: input.allow_cross_protocol_downgrade,
                },
                external_subtitles: Vec::new(),
            })
            .await?;
        Ok(res.primary_url)
    }

    pub fn revoke_session(&self, client_session_id: &str) -> usize {
        let clean = client_session_id.trim();
        if clean.is_empty() {
            return 0;
        }
        self.state
            .registry
            .write()
            .map(|mut reg| reg.revoke_session(clean))
            .unwrap_or(0)
    }

    /// Revoke ONLY grants belonging to `server_id` (e.g. when that server's proxy changes),
    /// immediately terminating its in-flight streams and dropping its pooled clients without
    /// disrupting unrelated servers' active sessions.
    pub fn revoke_server(&self, server_id: &str) -> usize {
        let clean = server_id.trim();
        if clean.is_empty() {
            return 0;
        }
        self.state
            .registry
            .write()
            .map(|mut reg| reg.revoke_server(clean))
            .unwrap_or(0)
    }

    pub fn revoke_all(&self) -> usize {
        self.state
            .registry
            .write()
            .map(|mut reg| reg.revoke_all())
            .unwrap_or(0)
    }

    async fn ensure_started(&self) -> Result<u16, RelayError> {
        let mut guard = self.running.lock().await;
        if let Some(active) = guard.as_ref() {
            return Ok(active.port);
        }
        let listener = TcpListener::bind("127.0.0.1:0")
            .await
            .map_err(|e| RelayError::BindFailed(e.to_string()))?;
        let port = listener
            .local_addr()
            .map_err(|e| RelayError::BindFailed(e.to_string()))?
            .port();
        self.state.listen_port.store(port, Ordering::Release);
        let (shutdown_tx, shutdown_rx) = oneshot::channel::<()>();
        let router = Router::new()
            .route("/r/{token}", any(handle_relay_root_request))
            .route("/r/{token}/{tail}", any(handle_relay_tail_request))
            .fallback(handle_not_found)
            .with_state(self.state.clone());

        tokio::spawn(async move {
            let server = axum::serve(listener, router).with_graceful_shutdown(async move {
                let _ = shutdown_rx.await;
            });
            let _ = server.await;
        });

        *guard = Some(RunningRelay {
            port,
            shutdown_tx: Some(shutdown_tx),
        });
        Ok(port)
    }
}

fn parse_http_url_no_userinfo(raw: &str) -> Result<Url, RelayError> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err(RelayError::InvalidTarget("target URL is empty".to_string()));
    }
    let parsed = Url::parse(trimmed)
        .map_err(|_| RelayError::InvalidTarget("malformed target URL".to_string()))?;
    if !matches!(parsed.scheme(), "http" | "https") || parsed.host_str().is_none() {
        return Err(RelayError::InvalidTarget(
            "only http/https URLs with host are allowed".to_string(),
        ));
    }
    if !parsed.username().is_empty() || parsed.password().is_some() {
        return Err(RelayError::InvalidTarget(
            "URLs with embedded userinfo credentials are rejected".to_string(),
        ));
    }
    Ok(parsed)
}

/// Shared URL safety validation enforced uniformly before BOTH loopback relay registration AND
/// direct/HLS playback fallbacks so rejected URLs can never slip into Android networking.
pub fn validate_target_url_policy(raw: &str, auth: &RelayAuthSnapshot) -> Result<Url, RelayError> {
    let parsed = parse_http_url_no_userinfo(raw)?;
    if !auth.matches_origin(&parsed) {
        validate_cross_origin_host_literal(&parsed, auth)
            .map_err(|msg| RelayError::InvalidTarget(msg.to_string()))?;
    }
    Ok(parsed)
}

fn classify_reqwest_upstream_error(err: &reqwest::Error, proxied: bool) -> &'static str {
    if err.is_timeout() {
        if proxied {
            "proxied upstream request timed out"
        } else {
            "upstream request timed out"
        }
    } else if err.is_connect() {
        if proxied {
            "proxied upstream connection failed"
        } else {
            "upstream connection failed"
        }
    } else if err.is_body() || err.is_decode() {
        if proxied {
            "proxied upstream stream read error"
        } else {
            "upstream stream read error"
        }
    } else if proxied {
        "proxied upstream request failed"
    } else {
        "upstream request failed"
    }
}

fn is_loopback_host_str(host: &str) -> bool {
    let trimmed = host.trim().trim_start_matches('[').trim_end_matches(']');
    if trimmed.eq_ignore_ascii_case("localhost") || trimmed.ends_with(".localhost") {
        return true;
    }
    trimmed.parse::<IpAddr>().is_ok_and(is_loopback_ip)
}

fn is_private_lan_host_str(host: &str) -> bool {
    let trimmed = host.trim().trim_start_matches('[').trim_end_matches(']');
    if trimmed.eq_ignore_ascii_case("local")
        || trimmed.to_ascii_lowercase().ends_with(".local")
        || trimmed.to_ascii_lowercase().ends_with(".lan")
    {
        return true;
    }
    trimmed.parse::<IpAddr>().is_ok_and(is_private_lan_ip)
}

pub fn is_cross_origin_ip_allowed(ip: IpAddr, origin_host: &str) -> bool {
    let canon = canonicalize_ip(ip);
    if is_always_blocked_cross_origin_ip(canon) {
        return false;
    }
    if is_loopback_ip(canon) {
        return is_loopback_host_str(origin_host);
    }
    if is_private_lan_ip(canon) {
        return is_private_lan_host_str(origin_host) || is_loopback_host_str(origin_host);
    }
    true
}

fn is_cross_origin_dns_ip_allowed(
    ip: IpAddr,
    origin_host: &str,
    allow_runtime_vpn_tun: bool,
) -> bool {
    if is_cross_origin_ip_allowed(ip, origin_host) {
        return true;
    }
    let canon = canonicalize_ip(ip);
    if is_always_blocked_cross_origin_ip(canon) || is_loopback_ip(canon) {
        return false;
    }
    // Standard Clash Mi / Mihomo Fake-IPv6 prefixes (`fc00::/8`, `fdfe:dcba:9876::/48`) never
    // overlap RFC 4193 local LAN ULA (`fd00::/8`).
    if is_known_tun_fake_ip_v6(canon) {
        return true;
    }
    // On Apple runtime targets (`RelayDnsResolver::system()`), permit custom VPN TUN Fake-IP pools
    // (e.g. `172.19/16`, `100.64/10`, `10/8`, `fc00::/7`) ONLY when the OS kernel FIB routes the
    // IP strictly into an active `utun*`/`ipsec*` tunnel without overlapping any physical `en*` LAN.
    if allow_runtime_vpn_tun && is_active_apple_utun_vpn_ip(canon) {
        return true;
    }
    false
}

fn validate_cross_origin_host_literal(
    url: &Url,
    auth: &RelayAuthSnapshot,
) -> Result<(), &'static str> {
    if !url.username().is_empty() || url.password().is_some() {
        return Err("blocked cross-origin URL with embedded userinfo");
    }
    let Some(host) = url.host_str() else {
        return Err("blocked cross-origin URL without host");
    };
    let clean_host = host.trim().trim_start_matches('[').trim_end_matches(']');
    if (clean_host.eq_ignore_ascii_case("localhost") || clean_host.ends_with(".localhost"))
        && !is_loopback_host_str(&auth.origin_host)
    {
        return Err("blocked cross-origin redirect to localhost");
    }
    if let Ok(ip) = clean_host.parse::<IpAddr>() {
        if !is_cross_origin_ip_allowed(ip, &auth.origin_host) {
            return Err("blocked cross-origin request to restricted IP range");
        }
    }
    Ok(())
}

fn generate_grant_token() -> String {
    let mut bytes = [0u8; 16];
    OsRng.fill_bytes(&mut bytes);
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

fn is_valid_token_shape(token: &str) -> bool {
    token.len() == 32
        && token
            .bytes()
            .all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
}

async fn handle_not_found() -> impl IntoResponse {
    (StatusCode::NOT_FOUND, "not found")
}

const MAX_HLS_PLAYLIST_BYTES: usize = 8 * 1024 * 1024;

/// Build a zero-privilege auth snapshot used whenever an HLS playlist or redirect chain has left
/// the media server's origin: strips ALL credentials and treats private LAN / loopback as forbidden.
fn untrusted_external_only_auth(base: &RelayAuthSnapshot) -> RelayAuthSnapshot {
    RelayAuthSnapshot {
        server_id: base.server_id.clone(),
        origin_scheme: "https".to_string(),
        origin_host: "__external_untrusted__.invalid".to_string(),
        origin_port: 443,
        auth_header_name: String::new(),
        authorization_header: String::new(),
        secondary_header_name: None,
        secondary_header_value: None,
        fnos_signing_secret: None,
        proxy_url: base.proxy_url.clone(),
    }
}

fn is_public_internet_ip(ip: IpAddr) -> bool {
    let canon = canonicalize_ip(ip);
    !is_always_blocked_cross_origin_ip(canon) && !is_loopback_ip(canon) && !is_private_lan_ip(canon)
}

fn url_has_literal_public_ip(url: &Url) -> bool {
    url.host_str()
        .map(|h| h.trim().trim_start_matches('[').trim_end_matches(']'))
        .and_then(|clean| clean.parse::<IpAddr>().ok())
        .is_some_and(is_public_internet_ip)
}

fn extract_opaque_hls_sub_id(tail: Option<&str>) -> Option<&str> {
    let seg = tail?.strip_prefix("hls-")?;
    let (sub_id, _ext_name) = seg.rsplit_once('-')?;
    if sub_id.starts_with('s') && sub_id.len() >= 18 {
        Some(sub_id)
    } else {
        None
    }
}

async fn handle_relay_root_request(
    State(state): State<RelayState>,
    Path(token): Path<String>,
    method: Method,
    uri: Uri,
    req_headers: HeaderMap,
) -> Response {
    handle_relay_request_inner(state, token, None, method, uri, req_headers).await
}

async fn handle_relay_tail_request(
    State(state): State<RelayState>,
    Path((token, tail)): Path<(String, String)>,
    method: Method,
    uri: Uri,
    req_headers: HeaderMap,
) -> Response {
    handle_relay_request_inner(state, token, Some(tail), method, uri, req_headers).await
}

async fn handle_relay_request_inner(
    state: RelayState,
    token: String,
    tail: Option<String>,
    method: Method,
    uri: Uri,
    req_headers: HeaderMap,
) -> Response {
    if method != Method::GET && method != Method::HEAD {
        return (
            StatusCode::METHOD_NOT_ALLOWED,
            [("allow", "GET, HEAD")],
            "method not allowed",
        )
            .into_response();
    }
    if !is_valid_token_shape(&token) {
        return (StatusCode::NOT_FOUND, "unknown relay handle").into_response();
    }
    if tail.as_deref() == Some("blocked") {
        return (
            StatusCode::BAD_GATEWAY,
            "blocked unsafe HLS subresource target",
        )
            .into_response();
    }
    // Reject any attempt to pass raw/base64 URLs via query parameters (`?u=...`)
    if uri.query().is_some_and(|q| !q.is_empty()) {
        return (
            StatusCode::BAD_REQUEST,
            "query parameters are disallowed on opaque relay handles",
        )
            .into_response();
    }

    let now = Instant::now();
    let grant = {
        let Ok(reg) = state.registry.read() else {
            return (StatusCode::INTERNAL_SERVER_ERROR, "relay state error").into_response();
        };
        reg.grants.get(&token).cloned()
    };

    let Some(grant) = grant else {
        return (StatusCode::NOT_FOUND, "unknown or revoked relay handle").into_response();
    };

    if grant.is_revoked() {
        return (StatusCode::NOT_FOUND, "relay handle revoked").into_response();
    }

    if now >= grant.expires_at {
        if let Ok(mut reg) = state.registry.write() {
            reg.remove_expired_token(&token);
        }
        return (StatusCode::GONE, "relay handle expired").into_response();
    }

    let resolved_subresource: Option<HlsSubresourceEntry> = match tail.as_deref() {
        None | Some("playlist.m3u8") => None,
        Some(other_tail) => {
            let Some(sub_id) = extract_opaque_hls_sub_id(Some(other_tail)) else {
                return (StatusCode::NOT_FOUND, "unknown relay subresource handle").into_response();
            };
            let Some(entry) = grant.lookup_hls_subresource(sub_id) else {
                return (
                    StatusCode::NOT_FOUND,
                    "expired or unregistered HLS subresource handle",
                )
                    .into_response();
            };
            Some(entry)
        }
    };

    let is_primary_target = resolved_subresource.is_none();
    let initial_left_origin = resolved_subresource.as_ref().is_some_and(|e| e.left_origin);
    let initial_public_only = resolved_subresource
        .as_ref()
        .is_some_and(|e| e.entered_public_internet);
    let initial_target = resolved_subresource
        .map(|e| e.target_url)
        .unwrap_or_else(|| grant.target_url.clone());

    let reqwest_method = if method == Method::HEAD {
        reqwest::Method::HEAD
    } else {
        reqwest::Method::GET
    };

    let port = state.listen_port.load(Ordering::Acquire);

    if is_primary_target {
        if let Some((cache_ver, cached_url, cached_left_origin, cached_entered_public)) =
            grant.cached_target(&method, now)
        {
            if grant.is_revoked() {
                return (StatusCode::NOT_FOUND, "relay handle revoked").into_response();
            }
            let cached_left = cached_left_origin || !grant.auth.matches_origin(&cached_url);
            let cached_public =
                cached_entered_public || (cached_left && url_has_literal_public_ip(&cached_url));
            match send_validated_upstream_hop(
                &state.http,
                &state.dns_resolver,
                state.session_client_factory.as_ref(),
                state.system_proxy_detector.as_ref(),
                reqwest_method.clone(),
                &cached_url,
                &req_headers,
                &grant,
                cached_left,
                cached_public,
            )
            .await
            {
                Ok((resp, hop_public)) if !is_cached_target_invalid(resp.status().as_u16()) => {
                    return build_relay_downstream_response(
                        resp,
                        &cached_url,
                        port,
                        &token,
                        method == Method::HEAD,
                        cached_left,
                        cached_public || (cached_left && hop_public),
                        Arc::clone(&grant),
                    )
                    .await;
                }
                Err(RelayUpstreamFailure::Revoked) => {
                    return (StatusCode::NOT_FOUND, "relay handle revoked").into_response();
                }
                Ok(_) | Err(_) => {
                    grant.clear_cached_target_if_version(&method, cache_ver);
                }
            }
        }
    }

    match execute_target_with_origin_safe_redirects(
        &state.http,
        &state.dns_resolver,
        state.session_client_factory.as_ref(),
        state.system_proxy_detector.as_ref(),
        reqwest_method,
        &initial_target,
        is_primary_target,
        initial_left_origin,
        initial_public_only,
        &grant,
        &req_headers,
        &method,
        state.redirect_cache_ttl,
    )
    .await
    {
        Ok((resp, final_url, left_origin, entered_public)) => {
            build_relay_downstream_response(
                resp,
                &final_url,
                port,
                &token,
                method == Method::HEAD,
                left_origin,
                entered_public,
                grant,
            )
            .await
        }
        Err(RelayUpstreamFailure::Revoked) => {
            (StatusCode::NOT_FOUND, "relay handle revoked").into_response()
        }
        Err(RelayUpstreamFailure::BadGateway(msg)) => {
            (StatusCode::BAD_GATEWAY, msg).into_response()
        }
    }
}

#[derive(Debug)]
enum RelayUpstreamFailure {
    Revoked,
    BadGateway(&'static str),
}

#[allow(clippy::too_many_arguments)]
async fn execute_target_with_origin_safe_redirects(
    http: &reqwest::Client,
    dns_resolver: &Arc<RelayDnsResolver>,
    session_client_factory: Option<&SessionMediaClientFactory>,
    system_proxy_detector: Option<&SystemProxyDetector>,
    method: reqwest::Method,
    initial_target: &Url,
    allow_cache_store: bool,
    initial_left_origin: bool,
    initial_public_only: bool,
    grant: &Arc<MediaRelayGrant>,
    client_headers: &HeaderMap,
    axum_method: &Method,
    redirect_cache_ttl: Duration,
) -> Result<(reqwest::Response, Url, bool, bool), RelayUpstreamFailure> {
    let mut current_url = initial_target.clone();
    let mut current_method = method;
    let mut redirect_count: usize = 0;
    let mut left_origin = initial_left_origin || !grant.auth.matches_origin(&current_url);
    let mut entered_public =
        initial_public_only || (left_origin && url_has_literal_public_ip(&current_url));

    loop {
        if grant.is_revoked() {
            return Err(RelayUpstreamFailure::Revoked);
        }
        if !grant.auth.matches_origin(&current_url) {
            left_origin = true;
            if url_has_literal_public_ip(&current_url) {
                entered_public = true;
            }
        }
        let (resp, hop_public) = send_validated_upstream_hop(
            http,
            dns_resolver,
            session_client_factory,
            system_proxy_detector,
            current_method.clone(),
            &current_url,
            client_headers,
            grant,
            left_origin,
            entered_public,
        )
        .await?;
        if left_origin && hop_public {
            entered_public = true;
        }

        let status = resp.status().as_u16();
        if !is_redirect_code(status) {
            if allow_cache_store && redirect_count > 0 && resp.status().is_success() {
                grant.store_cached_target(
                    axum_method,
                    current_url.clone(),
                    left_origin,
                    entered_public,
                    redirect_cache_ttl,
                    Instant::now(),
                );
            }
            return Ok((resp, current_url, left_origin, entered_public));
        }

        let Some(location) = resp
            .headers()
            .get(reqwest::header::LOCATION)
            .and_then(|v| v.to_str().ok())
            .map(str::trim)
            .filter(|s| !s.is_empty())
        else {
            return Ok((resp, current_url, left_origin, entered_public));
        };

        let next_url = current_url
            .join(location)
            .map_err(|_| RelayUpstreamFailure::BadGateway("invalid upstream redirect location"))?;

        if !matches!(next_url.scheme(), "http" | "https") || next_url.host_str().is_none() {
            return Err(RelayUpstreamFailure::BadGateway(
                "unsupported upstream redirect scheme",
            ));
        }

        if !next_url.username().is_empty() || next_url.password().is_some() {
            return Err(RelayUpstreamFailure::BadGateway(
                "blocked upstream redirect with embedded userinfo",
            ));
        }

        redirect_count += 1;
        if redirect_count > MAX_REDIRECT_HOPS {
            return Err(RelayUpstreamFailure::BadGateway(
                "too many upstream redirects",
            ));
        }

        if is_disallowed_protocol_downgrade(
            &current_url,
            &next_url,
            grant.allow_cross_protocol_downgrade,
        ) {
            return Err(RelayUpstreamFailure::BadGateway(
                "blocked HTTPS-to-HTTP redirect for non-media resource",
            ));
        }

        if status == 303
            && current_method != reqwest::Method::GET
            && current_method != reqwest::Method::HEAD
        {
            current_method = reqwest::Method::GET;
        }
        drop(resp);
        current_url = next_url;
        if !grant.auth.matches_origin(&current_url) {
            left_origin = true;
            if url_has_literal_public_ip(&current_url) {
                entered_public = true;
            }
        }
    }
}

#[allow(clippy::too_many_arguments)]
async fn send_validated_upstream_hop(
    http: &reqwest::Client,
    dns_resolver: &Arc<RelayDnsResolver>,
    session_client_factory: Option<&SessionMediaClientFactory>,
    system_proxy_detector: Option<&SystemProxyDetector>,
    method: reqwest::Method,
    target_url: &Url,
    client_headers: &HeaderMap,
    grant: &Arc<MediaRelayGrant>,
    left_origin: bool,
    force_public_only_ip_boundary: bool,
) -> Result<(reqwest::Response, bool), RelayUpstreamFailure> {
    if grant.is_revoked() {
        return Err(RelayUpstreamFailure::Revoked);
    }
    if !matches!(target_url.scheme(), "http" | "https") || target_url.host_str().is_none() {
        return Err(RelayUpstreamFailure::BadGateway(
            "unsupported upstream target scheme",
        ));
    }
    if !target_url.username().is_empty() || target_url.password().is_some() {
        return Err(RelayUpstreamFailure::BadGateway(
            "blocked upstream URL with embedded userinfo",
        ));
    }
    let untrusted_auth = untrusted_external_only_auth(&grant.auth);
    let effective_auth: &RelayAuthSnapshot = if force_public_only_ip_boundary {
        &untrusted_auth
    } else {
        &grant.auth
    };
    let should_attach_origin_auth =
        !left_origin && !force_public_only_ip_boundary && grant.auth.matches_origin(target_url);
    if !should_attach_origin_auth {
        validate_cross_origin_host_literal(target_url, effective_auth)
            .map_err(RelayUpstreamFailure::BadGateway)?;
    }

    // Strict per-server HTTP proxy OR detected host OS system HTTP proxy (e.g. macOS SCDynamicStore):
    // - Delegates remote target egress routing to the user-trusted proxy while verifying that the
    //   actual TCP peer belongs to the resolved proxy host itself (`[D7-P2-01]`).
    // - When using an OS-wide system proxy on a cross-origin redirect hop, still validates target DNS
    //   IP boundaries first so public cross-origin hops can never bounce back into private LAN / loopback.
    let explicit_server_proxy = grant
        .auth
        .proxy_url
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string);
    let detected_sys_proxy = if explicit_server_proxy.is_none() {
        system_proxy_detector.and_then(|det| det(target_url))
    } else {
        None
    };
    if let Some(raw_proxy) = explicit_server_proxy
        .as_deref()
        .or(detected_sys_proxy.as_deref())
    {
        if explicit_server_proxy.is_none() && !should_attach_origin_auth {
            dns_resolver
                .validate_system_proxied_cross_origin_dns(target_url, effective_auth, grant)
                .await?;
        }
        let Some(factory) = session_client_factory else {
            return Err(RelayUpstreamFailure::BadGateway(
                "proxy relay client factory unavailable",
            ));
        };
        let normalized_proxy = normalize_http_proxy_url(raw_proxy)
            .map_err(|_| RelayUpstreamFailure::BadGateway("invalid server HTTP proxy URL"))?;
        let parsed_proxy = Url::parse(&normalized_proxy)
            .map_err(|_| RelayUpstreamFailure::BadGateway("invalid server HTTP proxy URL"))?;
        let proxy_addrs = dns_resolver
            .resolve_proxy_addrs(&parsed_proxy, grant)
            .await?;
        let proxy_host_key = parsed_proxy
            .host_str()
            .unwrap_or_default()
            .trim()
            .trim_start_matches('[')
            .trim_end_matches(']')
            .to_ascii_lowercase();
        let target_host_key = target_url
            .host_str()
            .unwrap_or_default()
            .trim()
            .trim_start_matches('[')
            .trim_end_matches(']')
            .to_ascii_lowercase();
        let target_port = target_url.port_or_known_default().unwrap_or(80);
        let pin_key = PinnedClientKey {
            scheme: target_url.scheme().to_ascii_lowercase(),
            host: target_host_key,
            port: target_port,
            proxy_url: Some(normalized_proxy.clone()),
            addrs: canonicalize_addrs_for_pin_key(&proxy_addrs),
        };
        let session_http = grant.get_or_create_session_client(
            pin_key,
            proxy_host_key,
            proxy_addrs.clone(),
            Some(normalized_proxy),
            factory,
        )?;

        let mut req = session_http
            .request(method, target_url.clone())
            .header(reqwest::header::ACCEPT_ENCODING, "identity");

        for &name in FORWARDED_REQUEST_HEADERS {
            if let Some(val) = client_headers.get(name) {
                if let Ok(s) = val.to_str() {
                    req = req.header(name, s);
                }
            }
        }

        if should_attach_origin_auth {
            req = apply_origin_bound_auth(req, target_url, &grant.auth);
        }

        let send_fut = req.send();
        tokio::pin!(send_fut);
        let notified = grant.revoked_notify.notified();
        tokio::pin!(notified);
        if grant.is_revoked() {
            return Err(RelayUpstreamFailure::Revoked);
        }
        let resp = tokio::select! {
            biased;
            _ = &mut notified => return Err(RelayUpstreamFailure::Revoked),
            res = &mut send_fut => {
                if grant.is_revoked() {
                    return Err(RelayUpstreamFailure::Revoked);
                }
                res.map_err(|e| {
                    RelayUpstreamFailure::BadGateway(classify_reqwest_upstream_error(&e, true))
                })?
            }
        };

        if let Err(err) = verify_peer_in_allowed_addrs(&proxy_addrs, resp.remote_addr()) {
            drop(resp);
            return Err(err);
        }
        let hop_public = url_has_literal_public_ip(target_url)
            || proxy_addrs.iter().any(|sa| is_public_internet_ip(sa.ip()));
        return Ok((resp, hop_public));
    }

    // Fast & isolated direct production path: perform real-time DNS validation per hop, then reuse
    // an HTTP/2 + keep-alive client scoped strictly to THIS grant and THIS validated IP set.
    // Any DNS switch to a different/restricted IP misses the pin key or fails validation above.
    if let Some(factory) = session_client_factory {
        let validated_addrs = dns_resolver
            .resolve_validated_addrs(target_url, effective_auth, grant)
            .await?;
        let raw_host = target_url
            .host_str()
            .unwrap_or_default()
            .trim()
            .trim_start_matches('[')
            .trim_end_matches(']');
        let host_key = raw_host.to_ascii_lowercase();
        let port = target_url.port_or_known_default().unwrap_or(80);
        let pin_key = PinnedClientKey {
            scheme: target_url.scheme().to_ascii_lowercase(),
            host: host_key.clone(),
            port,
            proxy_url: None,
            addrs: canonicalize_addrs_for_pin_key(&validated_addrs),
        };
        let session_http = grant.get_or_create_session_client(
            pin_key,
            host_key,
            validated_addrs.clone(),
            None,
            factory,
        )?;

        let mut req = session_http
            .request(method, target_url.clone())
            .header(reqwest::header::ACCEPT_ENCODING, "identity");

        for &name in FORWARDED_REQUEST_HEADERS {
            if let Some(val) = client_headers.get(name) {
                if let Ok(s) = val.to_str() {
                    req = req.header(name, s);
                }
            }
        }

        if should_attach_origin_auth {
            req = apply_origin_bound_auth(req, target_url, &grant.auth);
        }

        let send_fut = req.send();
        tokio::pin!(send_fut);
        let notified = grant.revoked_notify.notified();
        tokio::pin!(notified);
        if grant.is_revoked() {
            return Err(RelayUpstreamFailure::Revoked);
        }
        let resp = tokio::select! {
            biased;
            _ = &mut notified => return Err(RelayUpstreamFailure::Revoked),
            res = &mut send_fut => {
                if grant.is_revoked() {
                    return Err(RelayUpstreamFailure::Revoked);
                }
                res.map_err(|e| {
                    RelayUpstreamFailure::BadGateway(classify_reqwest_upstream_error(&e, false))
                })?
            }
        };

        if let Err(err) = verify_peer_in_allowed_addrs(&validated_addrs, resp.remote_addr()) {
            drop(resp);
            return Err(err);
        }
        let hop_public = url_has_literal_public_ip(target_url)
            || validated_addrs
                .iter()
                .any(|sa| is_public_internet_ip(sa.ip()));
        return Ok((resp, hop_public));
    }

    // Legacy fallback path (when no session factory was injected): hold per-host exclusive pin
    // across DNS lookup + TCP connect + response headers on the shared non-pooled HTTP/1.1 client.
    let dns_pin_guard = dns_resolver
        .resolve_and_pin_exclusive(target_url, effective_auth, grant)
        .await?;

    let mut req = http
        .request(method, target_url.clone())
        .header(reqwest::header::ACCEPT_ENCODING, "identity");

    for &name in FORWARDED_REQUEST_HEADERS {
        if let Some(val) = client_headers.get(name) {
            if let Ok(s) = val.to_str() {
                req = req.header(name, s);
            }
        }
    }

    if should_attach_origin_auth {
        req = apply_origin_bound_auth(req, target_url, &grant.auth);
    }

    let send_fut = req.send();
    tokio::pin!(send_fut);
    let notified = grant.revoked_notify.notified();
    tokio::pin!(notified);
    if grant.is_revoked() {
        return Err(RelayUpstreamFailure::Revoked);
    }
    let resp = tokio::select! {
        biased;
        _ = &mut notified => return Err(RelayUpstreamFailure::Revoked),
        res = &mut send_fut => {
            if grant.is_revoked() {
                return Err(RelayUpstreamFailure::Revoked);
            }
            res.map_err(|_| RelayUpstreamFailure::BadGateway("upstream request failed"))?
        }
    };

    let hop_public = url_has_literal_public_ip(target_url)
        || dns_pin_guard.as_ref().is_some_and(|pin| {
            pin.validated_addrs
                .iter()
                .any(|sa| is_public_internet_ip(sa.ip()))
        });
    if let Some(pin) = &dns_pin_guard {
        if let Err(err) = pin.verify_connected_peer(resp.remote_addr()) {
            drop(resp);
            return Err(err);
        }
    }
    drop(dns_pin_guard);
    Ok((resp, hop_public))
}

fn apply_origin_bound_auth(
    mut req: reqwest::RequestBuilder,
    target_url: &Url,
    auth: &RelayAuthSnapshot,
) -> reqwest::RequestBuilder {
    let primary_name = auth.auth_header_name.trim();
    let primary_name = if primary_name.is_empty() {
        "X-Emby-Authorization"
    } else {
        primary_name
    };
    if !auth.authorization_header.is_empty() {
        req = req.header(primary_name, &auth.authorization_header);
        if auth.authorization_header.len() >= "MediaBrowser ".len()
            && auth.authorization_header[.."MediaBrowser ".len()]
                .eq_ignore_ascii_case("MediaBrowser ")
        {
            if !primary_name.eq_ignore_ascii_case("Authorization") {
                req = req.header("Authorization", &auth.authorization_header);
            }
            if !primary_name.eq_ignore_ascii_case("X-Emby-Authorization") {
                req = req.header("X-Emby-Authorization", &auth.authorization_header);
            }
        }
    }

    if let (Some(sec_name), Some(sec_val)) = (
        auth.secondary_header_name
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty()),
        auth.secondary_header_value
            .as_deref()
            .filter(|s| !s.is_empty()),
    ) {
        req = req.header(sec_name, sec_val);
    }

    if let Some(fnos_secret) = auth
        .fnos_signing_secret
        .as_deref()
        .filter(|s| !s.is_empty())
    {
        let nonce = generate_fnos_nonce();
        let ts_ms = now_epoch_ms();
        let query_material = fnos_sorted_query_material(target_url);
        let authx = fnos_build_authx_header(
            fnos_secret,
            target_url.path(),
            &query_material,
            &nonce,
            ts_ms,
        );
        req = req
            .header("X-Trim-Client-Version", FNOS_CLIENT_VERSION)
            .header("authx", authx);
        if target_url.path().starts_with("/v/media/") && !auth.authorization_header.is_empty() {
            req = req.header(
                "Cookie",
                format!("Trim-MC-token={}", auth.authorization_header),
            );
        }
    }

    req
}

struct RevocableChunkStream {
    rx: mpsc::Receiver<Result<Bytes, io::Error>>,
    grant: Option<Arc<MediaRelayGrant>>,
    upstream_failed: Arc<AtomicBool>,
    terminated: bool,
}

impl Stream for RevocableChunkStream {
    type Item = Result<Bytes, io::Error>;

    fn poll_next(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Option<Self::Item>> {
        if self.terminated {
            return Poll::Ready(None);
        }
        if self.grant.as_ref().is_some_and(|g| g.is_revoked()) {
            self.rx.close();
            self.terminated = true;
            return Poll::Ready(Some(Err(io::Error::new(
                io::ErrorKind::ConnectionAborted,
                "relay handle revoked",
            ))));
        }
        match self.rx.poll_recv(cx) {
            Poll::Ready(Some(Ok(bytes))) => {
                if self.grant.as_ref().is_some_and(|g| g.is_revoked()) {
                    self.rx.close();
                    self.terminated = true;
                    Poll::Ready(Some(Err(io::Error::new(
                        io::ErrorKind::ConnectionAborted,
                        "relay handle revoked",
                    ))))
                } else {
                    Poll::Ready(Some(Ok(bytes)))
                }
            }
            Poll::Ready(Some(Err(err))) => {
                self.terminated = true;
                Poll::Ready(Some(Err(err)))
            }
            Poll::Ready(None) => {
                self.terminated = true;
                if self.grant.as_ref().is_some_and(|g| g.is_revoked()) {
                    Poll::Ready(Some(Err(io::Error::new(
                        io::ErrorKind::ConnectionAborted,
                        "relay handle revoked",
                    ))))
                } else if self.upstream_failed.load(Ordering::Acquire) {
                    // Never disguise an upstream failure under full backpressure as clean EOF (P2-02).
                    Poll::Ready(Some(Err(io::Error::new(
                        io::ErrorKind::BrokenPipe,
                        "upstream stream error",
                    ))))
                } else {
                    Poll::Ready(None)
                }
            }
            Poll::Pending => Poll::Pending,
        }
    }
}

fn is_likely_hls_playlist(resp: &reqwest::Response, final_url: &Url) -> bool {
    if let Some(ct) = resp
        .headers()
        .get(reqwest::header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
    {
        let lower = ct.to_ascii_lowercase();
        if lower.contains("mpegurl") {
            return true;
        }
    }
    final_url.path().to_ascii_lowercase().ends_with(".m3u8")
}

fn origin_url_for_auth(auth: &RelayAuthSnapshot) -> Option<Url> {
    let host = if auth.origin_host.contains(':') && !auth.origin_host.starts_with('[') {
        format!("[{}]", auth.origin_host)
    } else {
        auth.origin_host.clone()
    };
    Url::parse(&format!(
        "{}://{}:{}/",
        auth.origin_scheme, host, auth.origin_port
    ))
    .ok()
}

#[allow(clippy::too_many_arguments)]
fn encode_hls_subresource_loopback_url(
    raw_ref: &str,
    base_url: &Url,
    port: u16,
    token: &str,
    grant: &MediaRelayGrant,
    parent_left_origin: bool,
    parent_entered_public: bool,
    origin_base: Option<&Url>,
) -> Result<String, &'static str> {
    let trimmed = raw_ref.trim();
    if trimmed.is_empty() || trimmed.to_ascii_lowercase().starts_with("data:") {
        return Ok(raw_ref.to_string());
    }
    let Ok(mut resolved) = base_url.join(trimmed) else {
        return Ok(format!("http://127.0.0.1:{port}/r/{token}/blocked"));
    };
    if !parent_left_origin {
        if let Some(orig) = origin_base {
            strip_same_origin_url_credentials(orig, &mut resolved);
        }
    }
    let child_left_origin = parent_left_origin || !grant.auth.matches_origin(&resolved);
    let child_entered_public =
        parent_entered_public || (child_left_origin && url_has_literal_public_ip(&resolved));
    let untrusted_auth = untrusted_external_only_auth(&grant.auth);
    let validation_auth = if parent_entered_public {
        &untrusted_auth
    } else {
        &grant.auth
    };
    if validate_target_url_policy(resolved.as_str(), validation_auth).is_err() {
        return Ok(format!("http://127.0.0.1:{port}/r/{token}/blocked"));
    }
    let lower_path = resolved.path().to_ascii_lowercase();
    let tail_name = if lower_path.ends_with(".m3u8") {
        "sub.m3u8"
    } else if lower_path.ends_with(".m4s") {
        "seg.m4s"
    } else if lower_path.ends_with(".mp4") {
        "seg.mp4"
    } else if lower_path.ends_with(".aac") {
        "seg.aac"
    } else if lower_path.ends_with(".vtt") {
        "seg.vtt"
    } else if lower_path.ends_with(".key") {
        "seg.key"
    } else {
        "seg.ts"
    };
    if grant.is_revoked() {
        return Err("relay handle revoked");
    }
    let Some(sub_id) =
        grant.register_hls_subresource(resolved, child_left_origin, child_entered_public)
    else {
        return Err("HLS playlist exceeded subresource safety limit");
    };
    Ok(format!(
        "http://127.0.0.1:{port}/r/{token}/hls-{sub_id}-{tail_name}"
    ))
}

#[allow(clippy::too_many_arguments)]
fn rewrite_hls_tag_line_uris(
    line: &str,
    base_url: &Url,
    port: u16,
    token: &str,
    grant: &MediaRelayGrant,
    parent_left_origin: bool,
    parent_entered_public: bool,
    origin_base: Option<&Url>,
) -> Result<String, &'static str> {
    let mut out = String::with_capacity(line.len() + 64);
    let mut rest = line;
    while let Some(pos) = rest.find("URI=\"") {
        let prefix_end = pos + "URI=\"".len();
        out.push_str(&rest[..prefix_end]);
        let after = &rest[prefix_end..];
        if let Some(close_idx) = after.find('"') {
            let inner_uri = &after[..close_idx];
            let rewritten = encode_hls_subresource_loopback_url(
                inner_uri,
                base_url,
                port,
                token,
                grant,
                parent_left_origin,
                parent_entered_public,
                origin_base,
            )?;
            out.push_str(&rewritten);
            out.push('"');
            rest = &after[close_idx + 1..];
        } else {
            out.push_str(after);
            rest = "";
            break;
        }
    }
    out.push_str(rest);
    Ok(out)
}

fn rewrite_hls_playlist_body(
    playlist_text: &str,
    base_url: &Url,
    port: u16,
    token: &str,
    grant: &MediaRelayGrant,
    parent_left_origin: bool,
    parent_entered_public: bool,
) -> Result<String, &'static str> {
    let playlist_left = parent_left_origin || !grant.auth.matches_origin(base_url);
    let playlist_public =
        parent_entered_public || (playlist_left && url_has_literal_public_ip(base_url));
    let origin_base = if playlist_left {
        None
    } else {
        origin_url_for_auth(&grant.auth)
    };
    let mut out = String::with_capacity(playlist_text.len() + 512);
    for raw_line in playlist_text.lines() {
        let trimmed = raw_line.trim();
        if trimmed.is_empty() {
            out.push('\n');
            continue;
        }
        if trimmed.starts_with('#') {
            if trimmed.contains("URI=\"") {
                out.push_str(&rewrite_hls_tag_line_uris(
                    raw_line,
                    base_url,
                    port,
                    token,
                    grant,
                    playlist_left,
                    playlist_public,
                    origin_base.as_ref(),
                )?);
            } else {
                out.push_str(raw_line);
            }
            out.push('\n');
        } else {
            out.push_str(&encode_hls_subresource_loopback_url(
                trimmed,
                base_url,
                port,
                token,
                grant,
                playlist_left,
                playlist_public,
                origin_base.as_ref(),
            )?);
            out.push('\n');
        }
    }
    Ok(out)
}

#[allow(clippy::too_many_arguments)]
async fn build_relay_downstream_response(
    mut resp: reqwest::Response,
    final_url: &Url,
    port: u16,
    token: &str,
    is_head: bool,
    left_origin: bool,
    entered_public: bool,
    grant: Arc<MediaRelayGrant>,
) -> Response {
    if grant.is_revoked() {
        return (StatusCode::NOT_FOUND, "relay handle revoked").into_response();
    }
    if !is_head
        && port > 0
        && resp.status().is_success()
        && is_likely_hls_playlist(&resp, final_url)
    {
        let mut buf = Vec::new();
        loop {
            if grant.is_revoked() {
                return (StatusCode::NOT_FOUND, "relay handle revoked").into_response();
            }
            let notified = grant.revoked_notify.notified();
            tokio::pin!(notified);
            let next_chunk = tokio::select! {
                biased;
                _ = &mut notified => return (StatusCode::NOT_FOUND, "relay handle revoked").into_response(),
                c = resp.chunk() => c,
            };
            match next_chunk {
                Ok(Some(chunk)) => {
                    if buf.len().saturating_add(chunk.len()) > MAX_HLS_PLAYLIST_BYTES {
                        return (
                            StatusCode::BAD_GATEWAY,
                            "HLS playlist exceeded 8 MiB safety limit",
                        )
                            .into_response();
                    }
                    buf.extend_from_slice(&chunk);
                }
                Ok(None) => break,
                Err(_) => {
                    return (StatusCode::BAD_GATEWAY, "failed reading HLS playlist").into_response()
                }
            }
        }
        if let Ok(raw_text) = std::str::from_utf8(&buf) {
            let trimmed_bom = raw_text.trim_start_matches('\u{feff}').trim_start();
            if trimmed_bom.starts_with("#EXTM3U") {
                let rewritten = match rewrite_hls_playlist_body(
                    raw_text,
                    final_url,
                    port,
                    token,
                    &grant,
                    left_origin,
                    entered_public,
                ) {
                    Ok(text) => text,
                    Err(err_msg) => {
                        return (StatusCode::BAD_GATEWAY, err_msg).into_response();
                    }
                };
                let bytes = Bytes::from(rewritten.into_bytes());
                return Response::builder()
                    .status(StatusCode::OK)
                    .header(
                        "content-type",
                        "application/vnd.apple.mpegurl; charset=utf-8",
                    )
                    .header("content-length", bytes.len().to_string())
                    .header("cache-control", "no-cache")
                    .body(Body::from(bytes))
                    .unwrap_or_else(|_| {
                        (StatusCode::INTERNAL_SERVER_ERROR, "playlist build error").into_response()
                    });
            }
        }
        // Not an `#EXTM3U` text playlist after inspection: forward buffered bytes untouched.
        let status = StatusCode::from_u16(resp.status().as_u16()).unwrap_or(StatusCode::OK);
        let mut builder = Response::builder().status(status);
        if let Some(headers) = builder.headers_mut() {
            for &name in FORWARDED_RESPONSE_HEADERS {
                if name != "content-length" {
                    if let Some(val) = resp.headers().get(name) {
                        if let (Ok(hn), Ok(hv)) = (
                            HeaderName::from_bytes(name.as_bytes()),
                            HeaderValue::from_bytes(val.as_bytes()),
                        ) {
                            headers.insert(hn, hv);
                        }
                    }
                }
            }
            if let Ok(hv) = HeaderValue::from_str(&buf.len().to_string()) {
                headers.insert(axum::http::header::CONTENT_LENGTH, hv);
            }
        }
        return builder
            .body(Body::from(Bytes::from(buf)))
            .unwrap_or_else(|_| {
                (StatusCode::INTERNAL_SERVER_ERROR, "response build error").into_response()
            });
    }
    build_streaming_response(resp, is_head, grant)
}

fn build_streaming_response(
    mut resp: reqwest::Response,
    is_head: bool,
    grant: Arc<MediaRelayGrant>,
) -> Response {
    if grant.is_revoked() {
        return (StatusCode::NOT_FOUND, "relay handle revoked").into_response();
    }
    let status = StatusCode::from_u16(resp.status().as_u16()).unwrap_or(StatusCode::BAD_GATEWAY);
    let mut builder = Response::builder().status(status);
    if let Some(headers) = builder.headers_mut() {
        for &name in FORWARDED_RESPONSE_HEADERS {
            if let Some(val) = resp.headers().get(name) {
                if let (Ok(hn), Ok(hv)) = (
                    HeaderName::from_bytes(name.as_bytes()),
                    HeaderValue::from_bytes(val.as_bytes()),
                ) {
                    headers.insert(hn, hv);
                }
            }
        }
    }
    let body = if is_head {
        Body::empty()
    } else {
        let (tx, rx) = mpsc::channel::<Result<Bytes, io::Error>>(STREAM_BACKPRESSURE_CHUNKS);
        let upstream_failed = Arc::new(AtomicBool::new(false));
        let producer_failed = Arc::clone(&upstream_failed);
        let producer_grant = Arc::clone(&grant);
        tokio::spawn(async move {
            loop {
                if producer_grant.is_revoked() {
                    break;
                }
                let notified = producer_grant.revoked_notify.notified();
                tokio::pin!(notified);
                if producer_grant.is_revoked() {
                    break;
                }
                let next_chunk = tokio::select! {
                    biased;
                    _ = &mut notified => break,
                    chunk = resp.chunk() => chunk,
                };
                match next_chunk {
                    Ok(Some(bytes)) => {
                        if producer_grant.is_revoked() {
                            break;
                        }
                        let send_notified = producer_grant.revoked_notify.notified();
                        tokio::pin!(send_notified);
                        if producer_grant.is_revoked() {
                            break;
                        }
                        tokio::select! {
                            biased;
                            _ = &mut send_notified => break,
                            res = tx.send(Ok(bytes)) => {
                                if res.is_err() {
                                    break;
                                }
                            }
                        }
                    }
                    Ok(None) => break,
                    Err(_) => {
                        // Record terminal failure BEFORE racing async error delivery against revocation
                        // so a full backpressure queue can never turn a truncated stream into clean EOF (P2-02).
                        producer_failed.store(true, Ordering::Release);
                        let err_notified = producer_grant.revoked_notify.notified();
                        tokio::pin!(err_notified);
                        if !producer_grant.is_revoked() {
                            let err =
                                io::Error::new(io::ErrorKind::BrokenPipe, "upstream stream error");
                            tokio::select! {
                                biased;
                                _ = &mut err_notified => {}
                                _ = tx.send(Err(err)) => {}
                            }
                        }
                        break;
                    }
                }
            }
        });
        Body::from_stream(RevocableChunkStream {
            rx,
            grant: Some(grant),
            upstream_failed,
            terminated: false,
        })
    };
    builder.body(body).unwrap_or_else(|_| {
        (StatusCode::INTERNAL_SERVER_ERROR, "response build error").into_response()
    })
}

pub fn is_disallowed_protocol_downgrade(
    current: &Url,
    next: &Url,
    allow_cross_protocol_downgrade: bool,
) -> bool {
    !allow_cross_protocol_downgrade
        && current.scheme().eq_ignore_ascii_case("https")
        && next.scheme().eq_ignore_ascii_case("http")
}

fn is_redirect_code(code: u16) -> bool {
    matches!(code, 301 | 302 | 303 | 307 | 308)
}

fn is_cached_target_invalid(code: u16) -> bool {
    is_redirect_code(code) || matches!(code, 400 | 401 | 403 | 404 | 410 | 416) || code >= 500
}

fn generate_fnos_nonce() -> String {
    let mut bytes = [0u8; 4];
    OsRng.fill_bytes(&mut bytes);
    let val = 100_000 + (u32::from_be_bytes(bytes) % 900_000);
    val.to_string()
}

fn now_epoch_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::http::header::{
        ACCEPT_RANGES, CONNECTION, CONTENT_LENGTH, CONTENT_RANGE, CONTENT_TYPE, LOCATION, RANGE,
        SET_COOKIE, WWW_AUTHENTICATE,
    };
    use axum::http::HeaderMap as AxumHeaderMap;
    use axum::routing::get;
    use emby_api::{DeviceHeaderInfo, EmbyClient};
    use std::net::{Ipv4Addr, Ipv6Addr};
    use std::sync::atomic::{AtomicU32, Ordering};
    use std::sync::Mutex;

    fn test_relay_server_with_resolver(
        dns_resolver: Arc<RelayDnsResolver>,
        max_grants: usize,
        grant_ttl: Duration,
        redirect_ttl: Duration,
    ) -> MediaRelayServer {
        let http = EmbyClient::new(DeviceHeaderInfo {
            client_name: "Frama".to_string(),
            device_name: "TestTV".to_string(),
            device_id: "dev-relay-test".to_string(),
            app_version: "0.3.2".to_string(),
        })
        .unwrap()
        .build_media_relay_http_client_with_resolver(dns_resolver.clone())
        .unwrap();
        MediaRelayServer::with_config_and_resolver(
            http,
            dns_resolver,
            max_grants,
            grant_ttl,
            redirect_ttl,
        )
    }

    fn test_relay_server() -> MediaRelayServer {
        test_relay_server_with_resolver(
            Arc::new(RelayDnsResolver::system()),
            DEFAULT_MAX_ACTIVE_GRANTS,
            DEFAULT_GRANT_TTL,
            DEFAULT_REDIRECT_CACHE_TTL,
        )
    }

    fn test_caller_client() -> reqwest::Client {
        EmbyClient::new(DeviceHeaderInfo {
            client_name: "FramaTestCaller".to_string(),
            device_name: "TestTV".to_string(),
            device_id: "dev-caller".to_string(),
            app_version: "0.3.2".to_string(),
        })
        .unwrap()
        .build_media_relay_http_client()
        .unwrap()
    }

    fn emby_auth(port: u16) -> RelayAuthSnapshot {
        RelayAuthSnapshot {
            server_id: "srv-emby".to_string(),
            origin_scheme: "http".to_string(),
            origin_host: "127.0.0.1".to_string(),
            origin_port: port,
            auth_header_name: "X-Emby-Authorization".to_string(),
            authorization_header:
                "MediaBrowser Client=\"Frama\", Device=\"TV\", DeviceId=\"d1\", Version=\"0.3.2\", Token=\"emby-secret-token\""
                    .to_string(),
            secondary_header_name: Some("X-Emby-Token".to_string()),
            secondary_header_value: Some("emby-secret-token".to_string()),
            fnos_signing_secret: None,
            proxy_url: None,
        }
    }

    #[tokio::test]
    async fn lazy_start_and_allowlist_method_revocation_ttl_and_fifo_eviction() {
        let relay = test_relay_server_with_resolver(
            Arc::new(RelayDnsResolver::system()),
            2,
            Duration::from_millis(80),
            Duration::from_secs(60),
        );
        assert!(!relay.is_running().await);
        assert_eq!(relay.active_grant_count(), 0);

        let dummy_app = Router::new().route("/v.mkv", get(|| async { "0123456789" }));
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let origin_port = listener.local_addr().unwrap().port();
        tokio::spawn(async move {
            axum::serve(listener, dummy_app).await.unwrap();
        });

        let url1 = relay
            .register_grant(RelayGrantInput {
                client_session_id: "sess-1".to_string(),
                target_url: format!("http://127.0.0.1:{origin_port}/v.mkv"),
                auth: emby_auth(origin_port),
                allow_cross_protocol_downgrade: true,
            })
            .await
            .unwrap();
        assert!(relay.is_running().await);
        assert!(url1.starts_with("http://127.0.0.1:"));

        let caller = test_caller_client();
        let base_end = url1.find("/r/").unwrap();
        let relay_origin = &url1[..base_end];
        let open_proxy_attempt = caller
            .get(format!(
                "{relay_origin}/proxy?url=http://127.0.0.1:{origin_port}/v.mkv"
            ))
            .send()
            .await
            .unwrap();
        assert_eq!(open_proxy_attempt.status(), StatusCode::NOT_FOUND);

        let post_attempt = caller.post(&url1).send().await.unwrap();
        assert_eq!(post_attempt.status(), StatusCode::METHOD_NOT_ALLOWED);

        let url2 = relay
            .register_grant(RelayGrantInput {
                client_session_id: "sess-2".to_string(),
                target_url: format!("http://127.0.0.1:{origin_port}/v.mkv"),
                auth: emby_auth(origin_port),
                allow_cross_protocol_downgrade: true,
            })
            .await
            .unwrap();
        let url3 = relay
            .register_grant(RelayGrantInput {
                client_session_id: "sess-3".to_string(),
                target_url: format!("http://127.0.0.1:{origin_port}/v.mkv"),
                auth: emby_auth(origin_port),
                allow_cross_protocol_downgrade: true,
            })
            .await
            .unwrap();
        assert_eq!(relay.active_grant_count(), 2);
        assert_eq!(
            caller.get(&url1).send().await.unwrap().status(),
            StatusCode::NOT_FOUND
        );

        assert_eq!(relay.revoke_session("sess-2"), 1);
        assert_eq!(
            caller.get(&url2).send().await.unwrap().status(),
            StatusCode::NOT_FOUND
        );
        assert_eq!(
            caller.get(&url3).send().await.unwrap().status(),
            StatusCode::OK
        );

        tokio::time::sleep(Duration::from_millis(120)).await;
        assert_eq!(
            caller.get(&url3).send().await.unwrap().status(),
            StatusCode::GONE
        );
        assert_eq!(relay.active_grant_count(), 0);
    }

    #[tokio::test]
    async fn p1_01_concurrent_same_host_pins_stay_isolated_and_keepalive_pool_never_bypasses_dns() {
        struct ScriptedDnsLookup {
            calls: AtomicU32,
            sequence: Vec<Vec<SocketAddr>>,
        }
        impl AsyncDnsLookup for ScriptedDnsLookup {
            fn lookup(
                &self,
                _host: &str,
                port: u16,
            ) -> Pin<Box<dyn Future<Output = io::Result<Vec<SocketAddr>>> + Send + '_>>
            {
                let idx = self.calls.fetch_add(1, Ordering::SeqCst) as usize;
                let addrs = self
                    .sequence
                    .get(idx)
                    .cloned()
                    .unwrap_or_else(|| self.sequence.last().cloned().unwrap_or_default())
                    .into_iter()
                    .map(|mut sa| {
                        sa.set_port(port);
                        sa
                    })
                    .collect();
                Box::pin(async move { Ok(addrs) })
            }
        }

        // Bind TWO distinct loopback IPs (127.0.0.1 and 127.0.0.2 or IPv6 ::1) on the SAME port,
        // or verify keep-alive non-reuse + concurrent per-host handshake serialization.
        let s1_app = Router::new().route(
            "/cdn/rebind.mkv",
            get(|| async {
                tokio::time::sleep(Duration::from_millis(30)).await;
                Response::builder()
                    .status(StatusCode::OK)
                    .header(CONNECTION, "keep-alive")
                    .header(CONTENT_LENGTH, "7")
                    .body(Body::from("FROM_S1"))
                    .unwrap()
            }),
        );
        let l1 = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = l1.local_addr().unwrap().port();
        tokio::spawn(async move {
            axum::serve(l1, s1_app).await.unwrap();
        });

        let scripted = Arc::new(ScriptedDnsLookup {
            calls: AtomicU32::new(0),
            sequence: vec![
                // Request 1 (concurrent A): resolves to valid 127.0.0.1
                vec![SocketAddr::new(IpAddr::V4(Ipv4Addr::LOCALHOST), port)],
                // Request 2 (concurrent B on same host): resolves to restricted 169.254.169.254!
                // Because of exclusive per-host pinning + pool_max_idle_per_host(0), request 2
                // MUST NOT borrow request 1's pin OR keep-alive socket and MUST fail with 502!
                vec![SocketAddr::new(
                    IpAddr::V4(Ipv4Addr::new(169, 254, 169, 254)),
                    port,
                )],
                // Request 3 (sequential after keep-alive 200 OK): ALSO rebound to 169.254.169.254 -> 502!
                vec![SocketAddr::new(
                    IpAddr::V4(Ipv4Addr::new(169, 254, 169, 254)),
                    port,
                )],
            ],
        });
        let dns_resolver = Arc::new(RelayDnsResolver::with_lookup(scripted.clone()));
        let relay = test_relay_server_with_resolver(
            dns_resolver.clone(),
            DEFAULT_MAX_ACTIVE_GRANTS,
            DEFAULT_GRANT_TTL,
            DEFAULT_REDIRECT_CACHE_TTL,
        );

        // Unpinned direct lookup via reqwest::dns::Resolve must fail closed.
        let unpinned_client = EmbyClient::new(DeviceHeaderInfo {
            client_name: "Frama".to_string(),
            device_name: "TV".to_string(),
            device_id: "d".to_string(),
            app_version: "0.3.2".to_string(),
        })
        .unwrap()
        .build_media_relay_http_client_with_resolver(dns_resolver)
        .unwrap();
        assert!(unpinned_client
            .get(format!("http://race-rebind.test:{port}/cdn/rebind.mkv"))
            .send()
            .await
            .is_err());
        assert_eq!(scripted.calls.load(Ordering::SeqCst), 0);

        let u = relay
            .register_grant(RelayGrantInput {
                client_session_id: "sess-race-rebind".to_string(),
                target_url: format!("http://race-rebind.test:{port}/cdn/rebind.mkv"),
                auth: emby_auth(18096),
                allow_cross_protocol_downgrade: true,
            })
            .await
            .unwrap();

        let caller1 = test_caller_client();
        let caller2 = test_caller_client();
        let (res1, res2) = tokio::join!(caller1.get(&u).send(), caller2.get(&u).send());
        let r1 = res1.unwrap();
        let r2 = res2.unwrap();
        let mut statuses = vec![r1.status(), r2.status()];
        statuses.sort_by_key(|s| s.as_u16());
        assert_eq!(
            statuses,
            vec![StatusCode::OK, StatusCode::BAD_GATEWAY],
            "concurrent requests on same hostname must never share each other's pin"
        );
        assert_eq!(scripted.calls.load(Ordering::SeqCst), 2);

        // Sequential 3rd request after a keep-alive 200 OK must NOT reuse an idle pooled socket
        // and bypass DNS policy: it MUST trigger lookup #3 and fail with 502!
        let r3 = caller1.get(&u).send().await.unwrap();
        assert_eq!(r3.status(), StatusCode::BAD_GATEWAY);
        assert_eq!(scripted.calls.load(Ordering::SeqCst), 3);

        // Two sequential ALLOWED requests on the exact same (scheme, host, port) where DNS switches
        // between two distinct live peers (`127.0.0.1:p` vs `[::1]:p` or `127.0.0.2:p`), both returning
        // `Connection: keep-alive`. If idle connection pooling were enabled, request #2 would reuse
        // peer A's socket and return "PEER_ALPHA" instead of dialing peer B ("PEER_BETA").
        let peer_a_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let shared_port = peer_a_listener.local_addr().unwrap().port();
        let (peer_b_addr, peer_b_listener) = match TcpListener::bind(SocketAddr::new(
            IpAddr::V6(Ipv6Addr::LOCALHOST),
            shared_port,
        ))
        .await
        {
            Ok(listener) => (
                SocketAddr::new(IpAddr::V6(Ipv6Addr::LOCALHOST), shared_port),
                listener,
            ),
            Err(_) => {
                let alt_ip = IpAddr::V4(Ipv4Addr::new(127, 0, 0, 2));
                let listener = TcpListener::bind(SocketAddr::new(alt_ip, shared_port))
                    .await
                    .unwrap();
                (SocketAddr::new(alt_ip, shared_port), listener)
            }
        };
        let peer_a_addr = SocketAddr::new(IpAddr::V4(Ipv4Addr::LOCALHOST), shared_port);
        let peer_a_app = Router::new().route(
            "/stream.mkv",
            get(|| async { ([(CONNECTION, "keep-alive")], "PEER_ALPHA") }),
        );
        let peer_b_app = Router::new().route(
            "/stream.mkv",
            get(|| async { ([(CONNECTION, "keep-alive")], "PEER_BETA") }),
        );
        tokio::spawn(async move {
            axum::serve(peer_a_listener, peer_a_app).await.unwrap();
        });
        tokio::spawn(async move {
            axum::serve(peer_b_listener, peer_b_app).await.unwrap();
        });

        let dual_peer_dns = Arc::new(ScriptedDnsLookup {
            calls: AtomicU32::new(0),
            sequence: vec![vec![peer_a_addr], vec![peer_b_addr]],
        });
        let dual_relay = test_relay_server_with_resolver(
            Arc::new(RelayDnsResolver::with_lookup(dual_peer_dns.clone())),
            DEFAULT_MAX_ACTIVE_GRANTS,
            DEFAULT_GRANT_TTL,
            DEFAULT_REDIRECT_CACHE_TTL,
        );
        let mut same_origin_auth = emby_auth(shared_port);
        same_origin_auth.origin_host = "dual-peer.test".to_string();
        let dual_url = dual_relay
            .register_grant(RelayGrantInput {
                client_session_id: "sess-dual-peer".to_string(),
                target_url: format!("http://dual-peer.test:{shared_port}/stream.mkv"),
                auth: same_origin_auth,
                allow_cross_protocol_downgrade: true,
            })
            .await
            .unwrap();

        let first = caller1.get(&dual_url).send().await.unwrap();
        assert_eq!(first.status(), StatusCode::OK);
        assert_eq!(first.text().await.unwrap(), "PEER_ALPHA");
        let second = caller1.get(&dual_url).send().await.unwrap();
        assert_eq!(second.status(), StatusCode::OK);
        assert_eq!(
            second.text().await.unwrap(),
            "PEER_BETA",
            "second allowed request must dial fresh DNS-validated peer instead of reusing keep-alive pool"
        );
        assert_eq!(dual_peer_dns.calls.load(Ordering::SeqCst), 2);
    }

    #[tokio::test]
    async fn p1_02_resolve_seq_issued_but_uncommitted_blocks_older_resolution_from_evicting_active_session(
    ) {
        let app = Router::new()
            .route("/v.mkv", get(|| async { "ACTIVE_C_LIVE" }))
            .route("/sub/{id}", get(|| async { "SUB_OK" }));
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        tokio::spawn(async move {
            axum::serve(listener, app).await.unwrap();
        });

        let relay = test_relay_server(); // cap = 48
        let gen = relay.current_generation().unwrap();

        // 1. Session C is currently playing (seq = 1).
        let seq_c = relay.begin_resolve_request().unwrap();
        let res_c = relay
            .register_session_grants(RelaySessionGrantBatch {
                expected_generation: gen,
                resolve_seq: Some(seq_c),
                client_session_id: "sess-c-playing".to_string(),
                auth: emby_auth(port),
                primary_stream: RelayGrantSpec {
                    target_url: format!("http://127.0.0.1:{port}/v.mkv"),
                    allow_cross_protocol_downgrade: true,
                },
                external_subtitles: (0..4)
                    .map(|i| RelayGrantSpec {
                        target_url: format!("http://127.0.0.1:{port}/sub/{i}"),
                        allow_cross_protocol_downgrade: false,
                    })
                    .collect(),
            })
            .await
            .unwrap();
        assert_eq!(relay.active_grant_count(), 5);

        // 2. Request A starts (seq = 2), then Request B starts (seq = 3) — B has NOT committed yet!
        let seq_a = relay.begin_resolve_request().unwrap();
        let seq_b = relay.begin_resolve_request().unwrap();
        assert!(seq_b > seq_a);

        // 3. Stale request A tries to register a 48-subtitle batch BEFORE B commits.
        //    Because seq issuance and batch registration share the exact same registry write lock,
        //    A MUST fail immediately with StaleGeneration WITHOUT evicting active session C!
        let err_a = relay
            .register_session_grants(RelaySessionGrantBatch {
                expected_generation: gen,
                resolve_seq: Some(seq_a),
                client_session_id: "sess-a-stale".to_string(),
                auth: emby_auth(port),
                primary_stream: RelayGrantSpec {
                    target_url: format!("http://127.0.0.1:{port}/v.mkv"),
                    allow_cross_protocol_downgrade: true,
                },
                external_subtitles: (0..48)
                    .map(|i| RelayGrantSpec {
                        target_url: format!("http://127.0.0.1:{port}/sub/{i}"),
                        allow_cross_protocol_downgrade: false,
                    })
                    .collect(),
            })
            .await
            .unwrap_err();
        assert!(matches!(err_a, RelayError::StaleGeneration));

        // 4. Active playing session C remains completely intact and readable!
        assert_eq!(relay.active_grant_count(), 5);
        let caller = test_caller_client();
        let resp_c = caller.get(&res_c.primary_url).send().await.unwrap();
        assert_eq!(resp_c.status(), StatusCode::OK);
        assert_eq!(resp_c.text().await.unwrap(), "ACTIVE_C_LIVE");

        // 5. Explicitly force the post-precheck / pre-write-lock race window:
        //    A2 passes precheck (`is_resolve_seq_current == true`), THEN B2 issues a newer seq
        //    before committing, THEN A2 enters the registry write lock (`insert_session_batch`).
        //    The write lock MUST atomically reject A2 without evicting C!
        let seq_a2 = relay.begin_resolve_request().unwrap();
        assert!(relay.is_resolve_seq_current(seq_a2).unwrap());
        let seq_b2 = relay.begin_resolve_request().unwrap();
        assert!(seq_b2 > seq_a2);
        let now = Instant::now();
        let exp = now + Duration::from_secs(60);
        let primary_a2 = Arc::new(MediaRelayGrant::new(
            Url::parse(&format!("http://127.0.0.1:{port}/v.mkv")).unwrap(),
            emby_auth(port),
            true,
            exp,
        ));
        let subs_a2: Vec<(usize, String, Arc<MediaRelayGrant>)> = (0..48)
            .map(|i| {
                (
                    i,
                    format!("tok-a2-sub-{i}"),
                    Arc::new(MediaRelayGrant::new(
                        Url::parse(&format!("http://127.0.0.1:{port}/sub/{i}")).unwrap(),
                        emby_auth(port),
                        false,
                        exp,
                    )),
                )
            })
            .collect();
        let lock_err = relay
            .state
            .registry
            .write()
            .unwrap()
            .insert_session_batch(
                Some(gen),
                Some(seq_a2),
                "sess-a2-post-precheck",
                ("tok-a2-primary".to_string(), primary_a2),
                subs_a2,
                DEFAULT_MAX_ACTIVE_GRANTS,
                now,
            )
            .unwrap_err();
        assert!(matches!(lock_err, RelayError::StaleGeneration));
        assert_eq!(relay.active_grant_count(), 5);
        let resp_c_after = caller.get(&res_c.primary_url).send().await.unwrap();
        assert_eq!(resp_c_after.status(), StatusCode::OK);
        assert_eq!(resp_c_after.text().await.unwrap(), "ACTIVE_C_LIVE");
    }

    #[tokio::test]
    async fn p1_02_stale_generation_rejects_in_flight_registration_after_revoke_all() {
        let relay = test_relay_server();
        let gen0 = relay.current_generation().unwrap();
        relay.revoke_all();
        assert_ne!(relay.current_generation().unwrap(), gen0);

        let err = relay
            .register_session_grants(RelaySessionGrantBatch {
                expected_generation: gen0,
                resolve_seq: None,
                client_session_id: "sess-stale".to_string(),
                auth: emby_auth(18096),
                primary_stream: RelayGrantSpec {
                    target_url: "http://127.0.0.1:18096/v.mkv".to_string(),
                    allow_cross_protocol_downgrade: true,
                },
                external_subtitles: Vec::new(),
            })
            .await
            .unwrap_err();
        assert!(matches!(err, RelayError::StaleGeneration));
        assert_eq!(relay.active_grant_count(), 0);
        assert!(!relay.is_running().await);
    }

    #[tokio::test]
    async fn p1_04_many_subtitles_47_48_49_never_evict_primary_stream_and_sessions_isolate() {
        let app = Router::new()
            .route("/v.mkv", get(|| async { "PRIMARY_OK" }))
            .route("/sub/{id}", get(|| async { "SUB_OK" }));
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        tokio::spawn(async move {
            axum::serve(listener, app).await.unwrap();
        });

        let relay = test_relay_server();
        let caller = test_caller_client();

        for sub_count in [47usize, 48usize, 49usize] {
            let subs: Vec<RelayGrantSpec> = (0..sub_count)
                .map(|i| RelayGrantSpec {
                    target_url: format!("http://127.0.0.1:{port}/sub/{i}"),
                    allow_cross_protocol_downgrade: false,
                })
                .collect();
            let gen = relay.current_generation().unwrap();
            let res = relay
                .register_session_grants(RelaySessionGrantBatch {
                    expected_generation: gen,
                    resolve_seq: None,
                    client_session_id: format!("sess-{sub_count}"),
                    auth: emby_auth(port),
                    primary_stream: RelayGrantSpec {
                        target_url: format!("http://127.0.0.1:{port}/v.mkv"),
                        allow_cross_protocol_downgrade: true,
                    },
                    external_subtitles: subs,
                })
                .await
                .unwrap();

            assert_eq!(res.subtitle_urls.len(), sub_count);
            let granted_subs = res.subtitle_urls.iter().filter(|u| u.is_some()).count();
            assert_eq!(granted_subs, sub_count.min(47));
            assert!(relay.active_grant_count() <= 48);

            let primary_resp = caller.get(&res.primary_url).send().await.unwrap();
            assert_eq!(primary_resp.status(), StatusCode::OK);
            assert_eq!(primary_resp.text().await.unwrap(), "PRIMARY_OK");

            let sub0 = res.subtitle_urls[0].as_ref().unwrap();
            assert_eq!(
                caller.get(sub0).send().await.unwrap().status(),
                StatusCode::OK
            );
            if sub_count > 47 {
                assert!(res.subtitle_urls[47].is_none());
            }
        }
    }

    #[tokio::test]
    async fn p1_05_cross_origin_network_policy_blocks_ssrf_userinfo_and_restricted_ips() {
        let relay = test_relay_server();
        let userinfo_err = relay
            .register_grant(RelayGrantInput {
                client_session_id: "sess-ui".to_string(),
                target_url: "http://admin:secret@127.0.0.1:18096/v.mkv".to_string(),
                auth: emby_auth(18096),
                allow_cross_protocol_downgrade: true,
            })
            .await
            .unwrap_err();
        assert!(matches!(userinfo_err, RelayError::InvalidTarget(_)));

        assert!(!is_cross_origin_ip_allowed(
            "127.0.0.1".parse().unwrap(),
            "emby.example.com"
        ));
        assert!(!is_cross_origin_ip_allowed(
            "::1".parse().unwrap(),
            "emby.example.com"
        ));
        assert!(!is_cross_origin_ip_allowed(
            "::ffff:127.0.0.1".parse().unwrap(),
            "emby.example.com"
        ));
        assert!(!is_cross_origin_ip_allowed(
            "169.254.169.254".parse().unwrap(),
            "emby.example.com"
        ));
        assert!(!is_cross_origin_ip_allowed(
            "::ffff:169.254.169.254".parse().unwrap(),
            "emby.example.com"
        ));
        assert!(!is_cross_origin_ip_allowed(
            "0.0.0.0".parse().unwrap(),
            "emby.example.com"
        ));
        assert!(!is_cross_origin_ip_allowed(
            "192.168.1.1".parse().unwrap(),
            "emby.example.com"
        ));
        assert!(is_cross_origin_ip_allowed(
            "93.184.216.34".parse().unwrap(),
            "emby.example.com"
        ));

        assert!(is_cross_origin_ip_allowed(
            "192.168.1.20".parse().unwrap(),
            "192.168.1.10"
        ));
        assert!(is_cross_origin_ip_allowed(
            "93.184.216.34".parse().unwrap(),
            "192.168.1.10"
        ));
        assert!(!is_cross_origin_ip_allowed(
            "127.0.0.1".parse().unwrap(),
            "192.168.1.10"
        ));
        assert!(!is_cross_origin_ip_allowed(
            "169.254.169.254".parse().unwrap(),
            "192.168.1.10"
        ));

        let evil_origin = Router::new()
            .route(
                "/meta-redirect",
                get(|| async {
                    Response::builder()
                        .status(StatusCode::FOUND)
                        .header(LOCATION, "http://169.254.169.254/latest/meta-data/")
                        .body(Body::empty())
                        .unwrap()
                }),
            )
            .route(
                "/userinfo-redirect",
                get(|| async {
                    Response::builder()
                        .status(StatusCode::FOUND)
                        .header(LOCATION, "http://user:pass@example.com/file.mkv")
                        .body(Body::empty())
                        .unwrap()
                }),
            );
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        tokio::spawn(async move {
            axum::serve(listener, evil_origin).await.unwrap();
        });

        let u1 = relay
            .register_grant(RelayGrantInput {
                client_session_id: "sess-ssrf-1".to_string(),
                target_url: format!("http://127.0.0.1:{port}/meta-redirect"),
                auth: emby_auth(port),
                allow_cross_protocol_downgrade: true,
            })
            .await
            .unwrap();
        let u2 = relay
            .register_grant(RelayGrantInput {
                client_session_id: "sess-ssrf-2".to_string(),
                target_url: format!("http://127.0.0.1:{port}/userinfo-redirect"),
                auth: emby_auth(port),
                allow_cross_protocol_downgrade: true,
            })
            .await
            .unwrap();
        let caller = test_caller_client();
        assert_eq!(
            caller.get(&u1).send().await.unwrap().status(),
            StatusCode::BAD_GATEWAY
        );
        assert_eq!(
            caller.get(&u2).send().await.unwrap().status(),
            StatusCode::BAD_GATEWAY
        );
    }

    #[tokio::test]
    async fn p2_01_revoke_immediately_breaks_backpressure_and_drops_buffered_chunks() {
        let grant = Arc::new(MediaRelayGrant::new(
            Url::parse("http://127.0.0.1:18096/v.mkv").unwrap(),
            emby_auth(18096),
            true,
            Instant::now() + Duration::from_secs(60),
        ));
        let (tx, rx) = mpsc::channel::<Result<Bytes, io::Error>>(STREAM_BACKPRESSURE_CHUNKS);
        for i in 0..STREAM_BACKPRESSURE_CHUNKS {
            tx.send(Ok(Bytes::from(format!("QUEUED_{i}"))))
                .await
                .unwrap();
        }

        let producer_grant = Arc::clone(&grant);
        let producer = tokio::spawn(async move {
            let notified = producer_grant.revoked_notify.notified();
            tokio::pin!(notified);
            tokio::select! {
                biased;
                _ = &mut notified => "REVOKED_UNBLOCKED",
                _ = tx.send(Ok(Bytes::from_static(b"BLOCKED_3"))) => "SENT",
            }
        });

        tokio::time::sleep(Duration::from_millis(20)).await;
        grant.mark_revoked();

        let prod_outcome = tokio::time::timeout(Duration::from_secs(1), producer)
            .await
            .expect("producer blocked on backpressure must wake immediately on revoke")
            .unwrap();
        assert_eq!(prod_outcome, "REVOKED_UNBLOCKED");

        let mut stream = RevocableChunkStream {
            rx,
            grant: Some(Arc::clone(&grant)),
            upstream_failed: Arc::new(AtomicBool::new(false)),
            terminated: false,
        };
        let next_item = std::future::poll_fn(|cx| Pin::new(&mut stream).poll_next(cx)).await;
        assert!(
            matches!(next_item, Some(Err(ref e)) if e.kind() == io::ErrorKind::ConnectionAborted),
            "revoked stream must never deliver previously buffered chunks, got {next_item:?}"
        );
    }

    #[tokio::test]
    async fn p2_02_upstream_error_under_full_backpressure_never_silently_turns_into_eof() {
        let grant = Arc::new(MediaRelayGrant::new(
            Url::parse("http://127.0.0.1:18096/v.mkv").unwrap(),
            emby_auth(18096),
            true,
            Instant::now() + Duration::from_secs(60),
        ));
        let (tx, rx) = mpsc::channel::<Result<Bytes, io::Error>>(STREAM_BACKPRESSURE_CHUNKS);
        let upstream_failed = Arc::new(AtomicBool::new(false));
        for i in 0..STREAM_BACKPRESSURE_CHUNKS {
            tx.send(Ok(Bytes::from(format!("C{i}")))).await.unwrap();
        }

        // Branch A: barrier-synchronized full backpressure proves producer genuinely blocks on
        // `tx.send(Err(...))` while queue is full, then delivers BrokenPipe once consumer drains.
        let entered_backpressure = Arc::new(Notify::new());
        let entered_signal = Arc::clone(&entered_backpressure);
        let prod_failed = Arc::clone(&upstream_failed);
        let prod_grant = Arc::clone(&grant);
        let producer = tokio::spawn(async move {
            prod_failed.store(true, Ordering::Release);
            entered_signal.notify_one();
            let err_notified = prod_grant.revoked_notify.notified();
            tokio::pin!(err_notified);
            let err = io::Error::new(io::ErrorKind::BrokenPipe, "upstream stream error");
            tokio::select! {
                biased;
                _ = &mut err_notified => {}
                _ = tx.send(Err(err)) => {}
            }
        });
        entered_backpressure.notified().await;
        tokio::task::yield_now().await;
        assert!(
            !producer.is_finished(),
            "producer must be blocked on full backpressure queue before consumer drains"
        );

        let mut stream = RevocableChunkStream {
            rx,
            grant: Some(Arc::clone(&grant)),
            upstream_failed: Arc::clone(&upstream_failed),
            terminated: false,
        };
        for i in 0..STREAM_BACKPRESSURE_CHUNKS {
            let chunk = std::future::poll_fn(|cx| Pin::new(&mut stream).poll_next(cx))
                .await
                .unwrap()
                .unwrap();
            assert_eq!(chunk.as_ref(), format!("C{i}").as_bytes());
        }

        // Next item MUST be BrokenPipe error, NEVER clean None EOF!
        let c_err = std::future::poll_fn(|cx| Pin::new(&mut stream).poll_next(cx)).await;
        assert!(
            matches!(c_err, Some(Err(ref e)) if e.kind() == io::ErrorKind::BrokenPipe),
            "upstream failure under full backpressure must surface as BrokenPipe, got {c_err:?}"
        );
        producer.await.unwrap();

        // Branch B: directly force the Poll::Ready(None) fallback when no Err item was enqueued
        // and the sender closed after marking `upstream_failed = true`.
        let (tx_fallback, rx_fallback) =
            mpsc::channel::<Result<Bytes, io::Error>>(STREAM_BACKPRESSURE_CHUNKS);
        let fallback_failed = Arc::new(AtomicBool::new(false));
        for i in 0..STREAM_BACKPRESSURE_CHUNKS {
            tx_fallback
                .send(Ok(Bytes::from(format!("F{i}"))))
                .await
                .unwrap();
        }
        fallback_failed.store(true, Ordering::Release);
        drop(tx_fallback);

        let mut fallback_stream = RevocableChunkStream {
            rx: rx_fallback,
            grant: Some(grant),
            upstream_failed: fallback_failed,
            terminated: false,
        };
        for i in 0..STREAM_BACKPRESSURE_CHUNKS {
            let chunk = std::future::poll_fn(|cx| Pin::new(&mut fallback_stream).poll_next(cx))
                .await
                .unwrap()
                .unwrap();
            assert_eq!(chunk.as_ref(), format!("F{i}").as_bytes());
        }
        let f_err = std::future::poll_fn(|cx| Pin::new(&mut fallback_stream).poll_next(cx)).await;
        assert!(
            matches!(f_err, Some(Err(ref e)) if e.kind() == io::ErrorKind::BrokenPipe),
            "Poll::Ready(None) with upstream_failed=true must return BrokenPipe fallback, got {f_err:?}"
        );
        let f_end = std::future::poll_fn(|cx| Pin::new(&mut fallback_stream).poll_next(cx)).await;
        assert!(
            f_end.is_none(),
            "stream must terminate after returning fallback BrokenPipe"
        );
    }

    #[tokio::test]
    async fn p2_02_revoke_aborts_in_flight_streaming_transfer_immediately() {
        let (chunk_tx, chunk_rx) = mpsc::channel::<Result<Bytes, io::Error>>(4);
        let rx_slot = Arc::new(tokio::sync::Mutex::new(Some(chunk_rx)));
        let app = Router::new().route(
            "/slow-stream",
            get(move || {
                let slot = Arc::clone(&rx_slot);
                async move {
                    let rx = slot.lock().await.take().unwrap();
                    Response::builder()
                        .status(StatusCode::OK)
                        .header(CONTENT_TYPE, "video/x-matroska")
                        .body(Body::from_stream(RevocableChunkStream {
                            rx,
                            grant: None,
                            upstream_failed: Arc::new(AtomicBool::new(false)),
                            terminated: false,
                        }))
                        .unwrap()
                }
            }),
        );
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        tokio::spawn(async move {
            axum::serve(listener, app).await.unwrap();
        });

        let relay = Arc::new(test_relay_server());
        let relay_url = relay
            .register_grant(RelayGrantInput {
                client_session_id: "sess-live-abort".to_string(),
                target_url: format!("http://127.0.0.1:{port}/slow-stream"),
                auth: emby_auth(port),
                allow_cross_protocol_downgrade: true,
            })
            .await
            .unwrap();

        chunk_tx
            .send(Ok(Bytes::from_static(b"FIRST")))
            .await
            .unwrap();
        let caller = test_caller_client();
        let mut resp = caller.get(&relay_url).send().await.unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let first = resp.chunk().await.unwrap().unwrap();
        assert_eq!(&first[..], b"FIRST");

        relay.revoke_session("sess-live-abort");
        let next = tokio::time::timeout(Duration::from_secs(2), resp.chunk())
            .await
            .expect("revoked stream must abort promptly without hanging");
        assert!(
            matches!(next, Err(_) | Ok(None)),
            "expected stream error or premature EOF after revocation, got {next:?}"
        );
        drop(chunk_tx);
    }

    #[test]
    fn p2_06_debug_formatting_redacts_all_credentials_userinfo_signatures_and_relay_handles() {
        let auth = RelayAuthSnapshot {
            server_id: "srv-1".to_string(),
            origin_scheme: "https".to_string(),
            origin_host: "emby.example.com".to_string(),
            origin_port: 443,
            auth_header_name: "Authorization".to_string(),
            authorization_header: "MediaBrowser Token=\"SUPER_SECRET_AUTH_TOKEN\"".to_string(),
            secondary_header_name: Some("X-Emby-Token".to_string()),
            secondary_header_value: Some("SUPER_SECRET_SECONDARY".to_string()),
            fnos_signing_secret: Some("FNOS_SECRET_KEY_999".to_string()),
            proxy_url: None,
        };
        let input = RelayGrantInput {
            client_session_id: "sess-1".to_string(),
            target_url: "https://al,ice:p'a)ss@cdn.example.com/Videos/1/stream?api_key=URL_SECRET_777&sig=SIGNED_CDN_999"
                .to_string(),
            auth: auth.clone(),
            allow_cross_protocol_downgrade: true,
        };
        let result = RelaySessionGrantResult {
            primary_url: "http://127.0.0.1:45678/r/0123456789abcdef0123456789abcdef".to_string(),
            subtitle_urls: vec![Some(
                "http://127.0.0.1:45678/r/fedcba9876543210fedcba9876543210".to_string(),
            )],
        };
        let formatted = format!("{auth:?} | {input:?} | {result:?}");
        for secret in [
            "SUPER_SECRET_AUTH_TOKEN",
            "SUPER_SECRET_SECONDARY",
            "FNOS_SECRET_KEY_999",
            "al,ice",
            "p'a)ss",
            "URL_SECRET_777",
            "SIGNED_CDN_999",
            "0123456789abcdef0123456789abcdef",
            "fedcba9876543210fedcba9876543210",
        ] {
            assert!(
                !formatted.contains(secret),
                "Debug output leaked secret '{secret}': {formatted}"
            );
        }
        assert!(formatted.contains("https://cdn.example.com:443/<redacted>"));
        assert!(formatted.contains("http://127.0.0.1:45678/<redacted>"));
    }

    #[tokio::test]
    async fn same_origin_injects_dual_auth_preserves_range_206_and_strips_set_cookie() {
        let payload = b"ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789".to_vec();
        let seen_headers = Arc::new(Mutex::new(Vec::<(String, String)>::new()));
        let seen_ref = Arc::clone(&seen_headers);
        let body_ref = payload.clone();

        let origin_app = Router::new().route(
            "/Videos/item-1/stream",
            get(move |headers: AxumHeaderMap| {
                let seen = Arc::clone(&seen_ref);
                let data = body_ref.clone();
                async move {
                    let mut lock = seen.lock().unwrap();
                    lock.clear();
                    for (k, v) in headers.iter() {
                        if let Ok(s) = v.to_str() {
                            lock.push((k.as_str().to_ascii_lowercase(), s.to_string()));
                        }
                    }
                    drop(lock);
                    let range = headers
                        .get(RANGE)
                        .and_then(|v| v.to_str().ok())
                        .unwrap_or("");
                    if range == "bytes=5-14" {
                        let slice = data[5..=14].to_vec();
                        Response::builder()
                            .status(StatusCode::PARTIAL_CONTENT)
                            .header(CONTENT_TYPE, "video/x-matroska")
                            .header(ACCEPT_RANGES, "bytes")
                            .header(CONTENT_RANGE, format!("bytes 5-14/{}", data.len()))
                            .header(CONTENT_LENGTH, slice.len().to_string())
                            .header(SET_COOKIE, "session=evil-should-not-leak")
                            .header(WWW_AUTHENTICATE, "Bearer realm=\"secret\"")
                            .body(Body::from(slice))
                            .unwrap()
                    } else {
                        Response::builder()
                            .status(StatusCode::OK)
                            .header(CONTENT_TYPE, "video/x-matroska")
                            .header(CONTENT_LENGTH, data.len().to_string())
                            .body(Body::from(data))
                            .unwrap()
                    }
                }
            }),
        );

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let origin_port = listener.local_addr().unwrap().port();
        tokio::spawn(async move {
            axum::serve(listener, origin_app).await.unwrap();
        });

        let relay = test_relay_server();
        let relay_url = relay
            .register_grant(RelayGrantInput {
                client_session_id: "sess-range".to_string(),
                target_url: format!(
                    "http://127.0.0.1:{origin_port}/Videos/item-1/stream?Static=true"
                ),
                auth: emby_auth(origin_port),
                allow_cross_protocol_downgrade: true,
            })
            .await
            .unwrap();

        let caller = test_caller_client();
        let resp = caller
            .get(&relay_url)
            .header(RANGE, "bytes=5-14")
            .header("Cookie", "injected=1")
            .send()
            .await
            .unwrap();

        assert_eq!(resp.status(), StatusCode::PARTIAL_CONTENT);
        assert_eq!(
            resp.headers()
                .get(CONTENT_RANGE)
                .and_then(|v| v.to_str().ok()),
            Some("bytes 5-14/36")
        );
        assert_eq!(
            resp.headers()
                .get(CONTENT_LENGTH)
                .and_then(|v| v.to_str().ok()),
            Some("10")
        );
        assert!(resp.headers().get(SET_COOKIE).is_none());
        assert!(resp.headers().get(WWW_AUTHENTICATE).is_none());
        let bytes = resp.bytes().await.unwrap();
        assert_eq!(&bytes[..], b"FGHIJKLMNO");

        let captured = seen_headers.lock().unwrap().clone();
        assert!(captured
            .iter()
            .any(|(k, v)| k == "authorization" && v.contains("Token=\"emby-secret-token\"")));
        assert!(captured.iter().any(|(k, v)| {
            k == "x-emby-authorization" && v.contains("Token=\"emby-secret-token\"")
        }));
        assert!(captured
            .iter()
            .any(|(k, v)| k == "x-emby-token" && v == "emby-secret-token"));
        assert!(!captured.iter().any(|(k, _)| k == "cookie"));
    }

    #[tokio::test]
    async fn cross_origin_302_strips_credentials_caches_target_and_respects_429() {
        let cdn_hits = Arc::new(AtomicU32::new(0));
        let origin_hits = Arc::new(AtomicU32::new(0));
        let cdn_saw_sensitive = Arc::new(Mutex::new(Vec::<String>::new()));
        let cdn_mode = Arc::new(AtomicU32::new(0));

        let cdn_hits_c = Arc::clone(&cdn_hits);
        let cdn_sens_c = Arc::clone(&cdn_saw_sensitive);
        let cdn_mode_c = Arc::clone(&cdn_mode);

        let cdn_app = Router::new().route(
            "/cdn/video.mkv",
            get(move |headers: AxumHeaderMap| {
                let hits = Arc::clone(&cdn_hits_c);
                let sens = Arc::clone(&cdn_sens_c);
                let mode = Arc::clone(&cdn_mode_c);
                async move {
                    hits.fetch_add(1, Ordering::SeqCst);
                    for forbidden in [
                        "authorization",
                        "x-emby-authorization",
                        "x-emby-token",
                        "x-mediabrowser-token",
                        "x-plex-token",
                        "authx",
                        "x-trim-client",
                        "x-trim-client-version",
                        "cookie",
                    ] {
                        if headers.contains_key(forbidden) {
                            sens.lock().unwrap().push(forbidden.to_string());
                        }
                    }
                    match mode.load(Ordering::SeqCst) {
                        1 => Response::builder()
                            .status(StatusCode::TOO_MANY_REQUESTS)
                            .header("retry-after", "30")
                            .body(Body::from("rate limited"))
                            .unwrap(),
                        2 => {
                            mode.store(0, Ordering::SeqCst);
                            Response::builder()
                                .status(StatusCode::FORBIDDEN)
                                .body(Body::from("expired signature"))
                                .unwrap()
                        }
                        _ => Response::builder()
                            .status(StatusCode::PARTIAL_CONTENT)
                            .header(CONTENT_TYPE, "video/x-matroska")
                            .header(CONTENT_RANGE, "bytes 0-4/10")
                            .header(CONTENT_LENGTH, "5")
                            .body(Body::from("HELLO"))
                            .unwrap(),
                    }
                }
            }),
        );
        let cdn_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let cdn_port = cdn_listener.local_addr().unwrap().port();
        tokio::spawn(async move {
            axum::serve(cdn_listener, cdn_app).await.unwrap();
        });

        let origin_hits_c = Arc::clone(&origin_hits);
        let origin_app = Router::new().route(
            "/Videos/item-302/stream",
            get(move |headers: AxumHeaderMap| {
                let hits = Arc::clone(&origin_hits_c);
                async move {
                    hits.fetch_add(1, Ordering::SeqCst);
                    assert!(headers.contains_key("x-emby-token"));
                    Response::builder()
                        .status(StatusCode::FOUND)
                        .header(
                            LOCATION,
                            format!("http://127.0.0.1:{cdn_port}/cdn/video.mkv"),
                        )
                        .body(Body::empty())
                        .unwrap()
                }
            }),
        );
        let origin_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let origin_port = origin_listener.local_addr().unwrap().port();
        tokio::spawn(async move {
            axum::serve(origin_listener, origin_app).await.unwrap();
        });

        let relay = test_relay_server();
        let relay_url = relay
            .register_grant(RelayGrantInput {
                client_session_id: "sess-302".to_string(),
                target_url: format!("http://127.0.0.1:{origin_port}/Videos/item-302/stream"),
                auth: emby_auth(origin_port),
                allow_cross_protocol_downgrade: true,
            })
            .await
            .unwrap();

        let caller = test_caller_client();

        let r1 = caller
            .get(&relay_url)
            .header(RANGE, "bytes=0-4")
            .send()
            .await
            .unwrap();
        assert_eq!(r1.status(), StatusCode::PARTIAL_CONTENT);
        assert_eq!(&r1.bytes().await.unwrap()[..], b"HELLO");
        assert_eq!(origin_hits.load(Ordering::SeqCst), 1);
        assert_eq!(cdn_hits.load(Ordering::SeqCst), 1);
        assert!(cdn_saw_sensitive.lock().unwrap().is_empty());

        let r2 = caller
            .get(&relay_url)
            .header(RANGE, "bytes=0-4")
            .send()
            .await
            .unwrap();
        assert_eq!(r2.status(), StatusCode::PARTIAL_CONTENT);
        assert_eq!(origin_hits.load(Ordering::SeqCst), 1);
        assert_eq!(cdn_hits.load(Ordering::SeqCst), 2);

        cdn_mode.store(1, Ordering::SeqCst);
        let r3 = caller.get(&relay_url).send().await.unwrap();
        assert_eq!(r3.status(), StatusCode::TOO_MANY_REQUESTS);
        assert_eq!(
            r3.headers()
                .get("retry-after")
                .and_then(|v| v.to_str().ok()),
            Some("30")
        );
        assert_eq!(origin_hits.load(Ordering::SeqCst), 1);
        assert_eq!(cdn_hits.load(Ordering::SeqCst), 3);

        cdn_mode.store(2, Ordering::SeqCst);
        let r4 = caller.get(&relay_url).send().await.unwrap();
        assert_eq!(r4.status(), StatusCode::PARTIAL_CONTENT);
        assert_eq!(origin_hits.load(Ordering::SeqCst), 2);
        assert_eq!(cdn_hits.load(Ordering::SeqCst), 5);
        assert!(cdn_saw_sensitive.lock().unwrap().is_empty());
    }

    #[tokio::test]
    async fn fnos_same_origin_computes_valid_dynamic_authx_signature() {
        let verified = Arc::new(AtomicU32::new(0));
        let verified_c = Arc::clone(&verified);

        let fnos_app = Router::new().route(
            "/v/api/v1/stream/m-1",
            get(move |headers: AxumHeaderMap| {
                let ok_count = Arc::clone(&verified_c);
                async move {
                    assert_eq!(
                        headers.get("authorization").and_then(|v| v.to_str().ok()),
                        Some("fnos-tok-xyz")
                    );
                    assert_eq!(
                        headers.get("x-trim-client").and_then(|v| v.to_str().ok()),
                        Some("web")
                    );
                    assert_eq!(
                        headers
                            .get("x-trim-client-version")
                            .and_then(|v| v.to_str().ok()),
                        Some(FNOS_CLIENT_VERSION)
                    );
                    let authx = headers
                        .get("authx")
                        .and_then(|v| v.to_str().ok())
                        .expect("fnOS authx header must be present");
                    let mut nonce = "";
                    let mut ts = 0u64;
                    let mut sign = "";
                    for part in authx.split('&') {
                        if let Some(v) = part.strip_prefix("nonce=") {
                            nonce = v;
                        } else if let Some(v) = part.strip_prefix("timestamp=") {
                            ts = v.parse().unwrap();
                        } else if let Some(v) = part.strip_prefix("sign=") {
                            sign = v;
                        }
                    }
                    assert!(ts >= 1_700_000_000_000, "timestamp must be 13-digit ms");
                    let expected = fnos_build_authx_header(
                        "fnos-sec",
                        "/v/api/v1/stream/m-1",
                        "a=1&z=9",
                        nonce,
                        ts,
                    );
                    assert_eq!(authx, expected);
                    assert!(!sign.is_empty());
                    ok_count.fetch_add(1, Ordering::SeqCst);
                    "FNOS_STREAM_OK"
                }
            }),
        );

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        tokio::spawn(async move {
            axum::serve(listener, fnos_app).await.unwrap();
        });

        let relay = test_relay_server();
        let relay_url = relay
            .register_grant(RelayGrantInput {
                client_session_id: "sess-fnos".to_string(),
                target_url: format!("http://127.0.0.1:{port}/v/api/v1/stream/m-1?z=9&a=1"),
                auth: RelayAuthSnapshot {
                    server_id: "srv-fnos".to_string(),
                    origin_scheme: "http".to_string(),
                    origin_host: "127.0.0.1".to_string(),
                    origin_port: port,
                    auth_header_name: "Authorization".to_string(),
                    authorization_header: "fnos-tok-xyz".to_string(),
                    secondary_header_name: Some("X-Trim-Client".to_string()),
                    secondary_header_value: Some("web".to_string()),
                    fnos_signing_secret: Some("fnos-sec".to_string()),
                    proxy_url: None,
                },
                allow_cross_protocol_downgrade: true,
            })
            .await
            .unwrap();

        let caller = test_caller_client();
        let resp = caller.get(&relay_url).send().await.unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        assert_eq!(resp.text().await.unwrap(), "FNOS_STREAM_OK");
        assert_eq!(verified.load(Ordering::SeqCst), 1);
    }

    #[test]
    fn downgrade_policy_blocks_https_to_http_when_disallowed() {
        let https = Url::parse("https://emby.example.com/sub.ass").unwrap();
        let http = Url::parse("http://cdn.example.com/sub.ass").unwrap();
        assert!(is_disallowed_protocol_downgrade(&https, &http, false));
        assert!(!is_disallowed_protocol_downgrade(&https, &http, true));
        assert!(!is_disallowed_protocol_downgrade(&http, &https, false));
    }

    fn test_relay_server_with_session_factory(
        dns_resolver: Arc<RelayDnsResolver>,
    ) -> MediaRelayServer {
        let api = EmbyClient::new(DeviceHeaderInfo {
            client_name: "Frama".to_string(),
            device_name: "TestTV".to_string(),
            device_id: "dev-relay-session-test".to_string(),
            app_version: "0.3.2".to_string(),
        })
        .unwrap();
        let http = api
            .build_media_relay_http_client_with_resolver(dns_resolver.clone())
            .unwrap();
        let factory = api.media_relay_session_client_factory();
        MediaRelayServer::new_with_resolver_and_session_factory(http, dns_resolver, factory)
    }

    #[tokio::test]
    async fn session_pinned_client_reuses_connection_within_grant_and_isolates_across_grants_and_revocation(
    ) {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};

        // Minimal keep-alive HTTP/1.1 origin that counts raw TCP accept() calls so we can prove
        // connection reuse inside one grant AND zero connection sharing across different grants.
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let tcp_accepts = Arc::new(AtomicU32::new(0));
        let tcp_accepts_srv = tcp_accepts.clone();

        tokio::spawn(async move {
            while let Ok((mut socket, _)) = listener.accept().await {
                tcp_accepts_srv.fetch_add(1, Ordering::SeqCst);
                tokio::spawn(async move {
                    let mut buf = [0u8; 4096];
                    while let Ok(n) = socket.read(&mut buf).await {
                        if n == 0 {
                            break;
                        }
                        let resp = b"HTTP/1.1 200 OK\r\nContent-Length: 7\r\nConnection: keep-alive\r\n\r\nCHUNKOK";
                        if socket.write_all(resp).await.is_err() {
                            break;
                        }
                    }
                });
            }
        });

        let relay = test_relay_server_with_session_factory(Arc::new(RelayDnsResolver::system()));
        let url_a = relay
            .register_grant(RelayGrantInput {
                client_session_id: "sess-reuse-a".to_string(),
                target_url: format!("http://127.0.0.1:{port}/video.mkv"),
                auth: emby_auth(port),
                allow_cross_protocol_downgrade: true,
            })
            .await
            .unwrap();
        let url_b = relay
            .register_grant(RelayGrantInput {
                client_session_id: "sess-reuse-b".to_string(),
                target_url: format!("http://127.0.0.1:{port}/video.mkv"),
                auth: emby_auth(port),
                allow_cross_protocol_downgrade: true,
            })
            .await
            .unwrap();

        let caller = test_caller_client();
        for _ in 0..3 {
            let r = caller.get(&url_a).send().await.unwrap();
            assert_eq!(r.status(), StatusCode::OK);
            assert_eq!(r.text().await.unwrap(), "CHUNKOK");
        }
        assert_eq!(
            tcp_accepts.load(Ordering::SeqCst),
            1,
            "3 sequential requests on the same grant must reuse 1 upstream TCP connection"
        );

        let token_a = url_a.rsplit('/').next().unwrap().to_string();
        let grant_a = relay
            .state
            .registry
            .read()
            .unwrap()
            .grants
            .get(&token_a)
            .cloned()
            .unwrap();
        assert_eq!(grant_a.session_client_count(), 1);

        // A separate playback session MUST open its own upstream TCP connection (zero cross-session pooling).
        let rb = caller.get(&url_b).send().await.unwrap();
        assert_eq!(rb.status(), StatusCode::OK);
        assert_eq!(rb.text().await.unwrap(), "CHUNKOK");
        assert_eq!(
            tcp_accepts.load(Ordering::SeqCst),
            2,
            "separate grant must never share pooled upstream sockets with another session"
        );

        // Revoking session A immediately clears its pooled HTTP clients and blocks subsequent requests.
        assert_eq!(relay.revoke_session("sess-reuse-a"), 1);
        assert_eq!(grant_a.session_client_count(), 0);
        let ra_after = caller.get(&url_a).send().await.unwrap();
        assert_eq!(ra_after.status(), StatusCode::NOT_FOUND);
    }

    #[tokio::test]
    async fn session_pinned_client_never_bypasses_dns_policy_on_peer_switch_or_restricted_ip() {
        struct ScriptedDnsLookup {
            calls: AtomicU32,
            sequence: Vec<Vec<SocketAddr>>,
        }
        impl AsyncDnsLookup for ScriptedDnsLookup {
            fn lookup(
                &self,
                _host: &str,
                _port: u16,
            ) -> Pin<Box<dyn Future<Output = io::Result<Vec<SocketAddr>>> + Send + '_>>
            {
                let idx = self.calls.fetch_add(1, Ordering::SeqCst) as usize;
                let addrs = self
                    .sequence
                    .get(idx)
                    .or_else(|| self.sequence.last())
                    .cloned()
                    .unwrap_or_default();
                Box::pin(async move { Ok(addrs) })
            }
        }

        let peer_a_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let shared_port = peer_a_listener.local_addr().unwrap().port();
        let (peer_b_addr, peer_b_listener) = match TcpListener::bind(SocketAddr::new(
            IpAddr::V6(Ipv6Addr::LOCALHOST),
            shared_port,
        ))
        .await
        {
            Ok(listener) => (
                SocketAddr::new(IpAddr::V6(Ipv6Addr::LOCALHOST), shared_port),
                listener,
            ),
            Err(_) => {
                let alt_ip = IpAddr::V4(Ipv4Addr::new(127, 0, 0, 2));
                let listener = TcpListener::bind(SocketAddr::new(alt_ip, shared_port))
                    .await
                    .unwrap();
                (SocketAddr::new(alt_ip, shared_port), listener)
            }
        };
        let peer_a_addr = SocketAddr::new(IpAddr::V4(Ipv4Addr::LOCALHOST), shared_port);
        let peer_a_app = Router::new().route(
            "/stream.mkv",
            get(|| async { ([(CONNECTION, "keep-alive")], "PEER_ALPHA") }),
        );
        let peer_b_app = Router::new().route(
            "/stream.mkv",
            get(|| async { ([(CONNECTION, "keep-alive")], "PEER_BETA") }),
        );
        tokio::spawn(async move {
            axum::serve(peer_a_listener, peer_a_app).await.unwrap();
        });
        tokio::spawn(async move {
            axum::serve(peer_b_listener, peer_b_app).await.unwrap();
        });

        // 1. Same-origin peer switch: peer A -> peer A (reuses) -> peer B (must NOT reuse peer A!).
        let dual_dns = Arc::new(ScriptedDnsLookup {
            calls: AtomicU32::new(0),
            sequence: vec![vec![peer_a_addr], vec![peer_a_addr], vec![peer_b_addr]],
        });
        let relay = test_relay_server_with_session_factory(Arc::new(
            RelayDnsResolver::with_lookup(dual_dns.clone()),
        ));
        let mut same_origin_auth = emby_auth(shared_port);
        same_origin_auth.origin_host = "dual-session.test".to_string();
        let u = relay
            .register_grant(RelayGrantInput {
                client_session_id: "sess-dual".to_string(),
                target_url: format!("http://dual-session.test:{shared_port}/stream.mkv"),
                auth: same_origin_auth,
                allow_cross_protocol_downgrade: true,
            })
            .await
            .unwrap();

        let caller = test_caller_client();
        assert_eq!(
            caller.get(&u).send().await.unwrap().text().await.unwrap(),
            "PEER_ALPHA"
        );
        assert_eq!(
            caller.get(&u).send().await.unwrap().text().await.unwrap(),
            "PEER_ALPHA"
        );
        assert_eq!(
            caller.get(&u).send().await.unwrap().text().await.unwrap(),
            "PEER_BETA",
            "when DNS switches to peer B, session pin key must miss peer A pool and dial peer B"
        );
        assert_eq!(dual_dns.calls.load(Ordering::SeqCst), 3);

        // 2. Cross-origin DNS rebinding to restricted link-local metadata IP (169.254.169.254)
        //    both concurrently AND sequentially AFTER an earlier keep-alive 200 OK established
        //    a pooled session client MUST fail with 502 instead of reusing the earlier pool.
        let rebind_dns = Arc::new(ScriptedDnsLookup {
            calls: AtomicU32::new(0),
            sequence: vec![
                vec![peer_a_addr],
                vec![SocketAddr::new(
                    IpAddr::V4(Ipv4Addr::new(169, 254, 169, 254)),
                    shared_port,
                )],
                vec![SocketAddr::new(
                    IpAddr::V4(Ipv4Addr::new(169, 254, 169, 254)),
                    shared_port,
                )],
            ],
        });
        let rebind_relay = test_relay_server_with_session_factory(Arc::new(
            RelayDnsResolver::with_lookup(rebind_dns.clone()),
        ));
        let rebind_url = rebind_relay
            .register_grant(RelayGrantInput {
                client_session_id: "sess-rebind".to_string(),
                target_url: format!("http://cdn-rebind.test:{shared_port}/stream.mkv"),
                auth: emby_auth(18096),
                allow_cross_protocol_downgrade: true,
            })
            .await
            .unwrap();
        let caller2 = test_caller_client();
        let (r1, r2) = tokio::join!(
            caller.get(&rebind_url).send(),
            caller2.get(&rebind_url).send()
        );
        let mut statuses = vec![r1.unwrap().status(), r2.unwrap().status()];
        statuses.sort_by_key(|s| s.as_u16());
        assert_eq!(
            statuses,
            vec![StatusCode::OK, StatusCode::BAD_GATEWAY],
            "concurrent cross-origin DNS rebinding must not borrow sibling session client pool"
        );
        let r3 = caller.get(&rebind_url).send().await.unwrap();
        assert_eq!(
            r3.status(),
            StatusCode::BAD_GATEWAY,
            "sequential request after 200 OK must still enforce fresh DNS policy and block 169.254.169.254"
        );
        assert_eq!(rebind_dns.calls.load(Ordering::SeqCst), 3);
    }

    #[tokio::test]
    async fn per_server_http_proxy_routes_origin_and_302_strips_auth_blocks_ssrf_and_fails_closed()
    {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};

        // Lightweight local HTTP forward proxy counting requests & inspecting forwarded headers.
        // Handles absolute-URI requests for `http://origin.proxy.invalid/stream.mkv`,
        // `http://cdn.proxy.invalid/media.mkv`, and `http://origin.proxy.invalid/ssrf.mkv`.
        let proxy_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let proxy_port = proxy_listener.local_addr().unwrap().port();
        let proxy_hits = Arc::new(AtomicU32::new(0));
        let origin_saw_token = Arc::new(AtomicBool::new(false));
        let cdn_saw_auth = Arc::new(AtomicBool::new(false));
        let ssrf_hit_proxy = Arc::new(AtomicBool::new(false));

        let proxy_hits_srv = proxy_hits.clone();
        let origin_saw_token_srv = origin_saw_token.clone();
        let cdn_saw_auth_srv = cdn_saw_auth.clone();
        let ssrf_hit_proxy_srv = ssrf_hit_proxy.clone();

        tokio::spawn(async move {
            while let Ok((mut sock, _)) = proxy_listener.accept().await {
                let hits = proxy_hits_srv.clone();
                let tok_flag = origin_saw_token_srv.clone();
                let cdn_flag = cdn_saw_auth_srv.clone();
                let ssrf_flag = ssrf_hit_proxy_srv.clone();
                tokio::spawn(async move {
                    let mut buf = [0u8; 8192];
                    let Ok(n) = sock.read(&mut buf).await else {
                        return;
                    };
                    if n == 0 {
                        return;
                    }
                    let req_text = String::from_utf8_lossy(&buf[..n]);
                    let first_line = req_text.lines().next().unwrap_or("");
                    let lower = req_text.to_ascii_lowercase();
                    hits.fetch_add(1, Ordering::SeqCst);

                    let response = if first_line.contains("169.254.169.254") {
                        ssrf_flag.store(true, Ordering::SeqCst);
                        "HTTP/1.1 200 OK\r\nContent-Length: 4\r\nConnection: close\r\n\r\nLEAK"
                            .to_string()
                    } else if first_line.contains("http://origin.proxy.invalid/stream.mkv") {
                        if lower.contains("x-emby-token: proxied-secret-token") {
                            tok_flag.store(true, Ordering::SeqCst);
                        }
                        "HTTP/1.1 302 Found\r\nLocation: http://cdn.proxy.invalid/media.mkv\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            .to_string()
                    } else if first_line.contains("http://cdn.proxy.invalid/media.mkv") {
                        if lower.contains("x-emby-token") || lower.contains("authorization:") {
                            cdn_flag.store(true, Ordering::SeqCst);
                        }
                        "HTTP/1.1 200 OK\r\nContent-Length: 10\r\nConnection: close\r\n\r\nPROXIED_OK"
                            .to_string()
                    } else if first_line.contains("http://origin.proxy.invalid/ssrf.mkv") {
                        "HTTP/1.1 302 Found\r\nLocation: http://169.254.169.254/latest/meta-data\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            .to_string()
                    } else {
                        "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            .to_string()
                    };
                    let _ = sock.write_all(response.as_bytes()).await;
                });
            }
        });

        // Separate direct origin to prove non-proxied server never touches proxy & revoke_server isolates servers.
        let direct_hits = Arc::new(AtomicU32::new(0));
        let direct_hits_srv = direct_hits.clone();
        let direct_app = Router::new().route(
            "/direct.mkv",
            get(move || {
                let c = direct_hits_srv.clone();
                async move {
                    c.fetch_add(1, Ordering::SeqCst);
                    "DIRECT_OK"
                }
            }),
        );
        let direct_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let direct_port = direct_listener.local_addr().unwrap().port();
        tokio::spawn(async move {
            axum::serve(direct_listener, direct_app).await.unwrap();
        });

        let relay = test_relay_server_with_session_factory(Arc::new(RelayDnsResolver::system()));
        let proxied_auth = RelayAuthSnapshot {
            server_id: "srv-proxied".to_string(),
            origin_scheme: "http".to_string(),
            origin_host: "origin.proxy.invalid".to_string(),
            origin_port: 80,
            auth_header_name: "X-Emby-Authorization".to_string(),
            authorization_header: "MediaBrowser Token=\"proxied-secret-token\"".to_string(),
            secondary_header_name: Some("X-Emby-Token".to_string()),
            secondary_header_value: Some("proxied-secret-token".to_string()),
            fnos_signing_secret: None,
            proxy_url: Some(format!("http://127.0.0.1:{proxy_port}")),
        };
        let proxied_url = relay
            .register_grant(RelayGrantInput {
                client_session_id: "sess-proxied".to_string(),
                target_url: "http://origin.proxy.invalid/stream.mkv".to_string(),
                auth: proxied_auth.clone(),
                allow_cross_protocol_downgrade: true,
            })
            .await
            .unwrap();

        let direct_auth = RelayAuthSnapshot {
            server_id: "srv-direct".to_string(),
            ..emby_auth(direct_port)
        };
        let direct_url = relay
            .register_grant(RelayGrantInput {
                client_session_id: "sess-direct".to_string(),
                target_url: format!("http://127.0.0.1:{direct_port}/direct.mkv"),
                auth: direct_auth,
                allow_cross_protocol_downgrade: true,
            })
            .await
            .unwrap();

        let caller = test_caller_client();
        // 1. Proxied stream + cross-origin 302 CDN both traverse proxy AND strip auth headers on CDN.
        let r_proxy = caller.get(&proxied_url).send().await.unwrap();
        assert_eq!(r_proxy.status(), StatusCode::OK);
        assert_eq!(r_proxy.text().await.unwrap(), "PROXIED_OK");
        assert!(origin_saw_token.load(Ordering::SeqCst));
        assert!(
            !cdn_saw_auth.load(Ordering::SeqCst),
            "cross-origin 302 via proxy MUST still strip origin auth headers"
        );
        assert_eq!(proxy_hits.load(Ordering::SeqCst), 2);

        // 2. Direct server bypasses proxy completely.
        let r_direct = caller.get(&direct_url).send().await.unwrap();
        assert_eq!(r_direct.status(), StatusCode::OK);
        assert_eq!(r_direct.text().await.unwrap(), "DIRECT_OK");
        assert_eq!(direct_hits.load(Ordering::SeqCst), 1);
        assert_eq!(proxy_hits.load(Ordering::SeqCst), 2);

        // 3. Cross-origin 302 to restricted literal IP (169.254.169.254) is STILL blocked before hitting proxy.
        let ssrf_url = relay
            .register_grant(RelayGrantInput {
                client_session_id: "sess-ssrf".to_string(),
                target_url: "http://origin.proxy.invalid/ssrf.mkv".to_string(),
                auth: proxied_auth.clone(),
                allow_cross_protocol_downgrade: true,
            })
            .await
            .unwrap();
        let r_ssrf = caller.get(&ssrf_url).send().await.unwrap();
        assert_eq!(r_ssrf.status(), StatusCode::BAD_GATEWAY);
        assert!(!ssrf_hit_proxy.load(Ordering::SeqCst));

        // 4. Dead proxy MUST fail closed with 502 and NEVER fall back to direct!
        let dead_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let dead_port = dead_listener.local_addr().unwrap().port();
        drop(dead_listener);
        let dead_proxy_auth = RelayAuthSnapshot {
            server_id: "srv-dead-proxy".to_string(),
            origin_scheme: "http".to_string(),
            origin_host: "127.0.0.1".to_string(),
            origin_port: direct_port,
            auth_header_name: "X-Emby-Authorization".to_string(),
            authorization_header: "MediaBrowser Token=\"tok\"".to_string(),
            secondary_header_name: None,
            secondary_header_value: None,
            fnos_signing_secret: None,
            proxy_url: Some(format!("http://127.0.0.1:{dead_port}")),
        };
        let dead_url = relay
            .register_grant(RelayGrantInput {
                client_session_id: "sess-dead-proxy".to_string(),
                target_url: format!("http://127.0.0.1:{direct_port}/direct.mkv"),
                auth: dead_proxy_auth,
                allow_cross_protocol_downgrade: true,
            })
            .await
            .unwrap();
        let r_dead = caller.get(&dead_url).send().await.unwrap();
        assert_eq!(r_dead.status(), StatusCode::BAD_GATEWAY);
        assert_eq!(
            direct_hits.load(Ordering::SeqCst),
            1,
            "unreachable proxy MUST NEVER silently fall back to direct origin"
        );

        // 5. `revoke_server` revokes ONLY target server's grants while leaving sibling servers intact.
        assert!(relay.revoke_server("srv-proxied") >= 1);
        assert_eq!(
            caller.get(&proxied_url).send().await.unwrap().status(),
            StatusCode::NOT_FOUND
        );
        assert_eq!(
            caller.get(&direct_url).send().await.unwrap().status(),
            StatusCode::OK
        );
    }

    #[tokio::test]
    async fn hls_playlist_rewrites_segments_keys_and_strips_auth_on_cross_origin_cdn_and_302() {
        let origin_saw_auth = Arc::new(AtomicU32::new(0));
        let cdn_leaked_auth = Arc::new(AtomicBool::new(false));

        let cdn_leak_clone = Arc::clone(&cdn_leaked_auth);
        let cdn_app = Router::new().route(
            "/cdn/seg-cdn.ts",
            get(move |headers: AxumHeaderMap| {
                let leak = Arc::clone(&cdn_leak_clone);
                async move {
                    if headers.contains_key("authorization")
                        || headers.contains_key("x-emby-authorization")
                        || headers.contains_key("x-emby-token")
                        || headers.contains_key("x-plex-token")
                        || headers.contains_key("cookie")
                    {
                        leak.store(true, Ordering::SeqCst);
                    }
                    (StatusCode::OK, "CDN_SEGMENT_PAYLOAD")
                }
            }),
        );
        let cdn_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let cdn_port = cdn_listener.local_addr().unwrap().port();
        tokio::spawn(async move {
            axum::serve(cdn_listener, cdn_app).await.unwrap();
        });

        let auth_hits_m = Arc::clone(&origin_saw_auth);
        let auth_hits_v = Arc::clone(&origin_saw_auth);
        let auth_hits_k = Arc::clone(&origin_saw_auth);
        let auth_hits_s1 = Arc::clone(&origin_saw_auth);
        let auth_hits_s2 = Arc::clone(&origin_saw_auth);

        let origin_app = Router::new()
            .route(
                "/videos/99/master.m3u8",
                get(move |headers: AxumHeaderMap| {
                    let hits = Arc::clone(&auth_hits_m);
                    async move {
                        if headers
                            .get("x-emby-token")
                            .and_then(|v| v.to_str().ok())
                            == Some("TOP_SECRET_EMBY_TOK")
                        {
                            hits.fetch_add(1, Ordering::SeqCst);
                        } else {
                            return (StatusCode::UNAUTHORIZED, "missing auth").into_response();
                        }
                        (
                            StatusCode::OK,
                            [(CONTENT_TYPE, "application/vnd.apple.mpegurl")],
                            "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=8000000\nhls1/main.m3u8?PlaySessionId=ps1&api_key=SHOULD_BE_STRIPPED\n",
                        )
                            .into_response()
                    }
                }),
            )
            .route(
                "/videos/99/hls1/main.m3u8",
                get(move |headers: AxumHeaderMap, uri: Uri| {
                    let hits = Arc::clone(&auth_hits_v);
                    async move {
                        assert!(
                            !uri.query().unwrap_or("").contains("api_key"),
                            "same-origin query api_key must be stripped: {uri}"
                        );
                        if headers
                            .get("x-emby-token")
                            .and_then(|v| v.to_str().ok())
                            == Some("TOP_SECRET_EMBY_TOK")
                        {
                            hits.fetch_add(1, Ordering::SeqCst);
                        } else {
                            return (StatusCode::UNAUTHORIZED, "missing auth").into_response();
                        }
                        let body = format!(
                            "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\"\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:6.0,\nseg0.ts\n#EXTINF:6.0,\nredirect-cdn.ts\n#EXTINF:6.0,\nhttp://127.0.0.1:{cdn_port}/cdn/seg-cdn.ts?sig=PRESIGNED_OK\n#EXTINF:6.0,\nhttp://169.254.169.254/latest/meta-data\n#EXT-X-ENDLIST\n"
                        );
                        (
                            StatusCode::OK,
                            [(CONTENT_TYPE, "application/vnd.apple.mpegurl")],
                            body,
                        )
                            .into_response()
                    }
                }),
            )
            .route(
                "/videos/99/hls1/key.bin",
                get(move |headers: AxumHeaderMap| {
                    let hits = Arc::clone(&auth_hits_k);
                    async move {
                        if headers
                            .get("x-emby-token")
                            .and_then(|v| v.to_str().ok())
                            == Some("TOP_SECRET_EMBY_TOK")
                        {
                            hits.fetch_add(1, Ordering::SeqCst);
                            (StatusCode::OK, "0123456789ABCDEF").into_response()
                        } else {
                            (StatusCode::UNAUTHORIZED, "missing auth").into_response()
                        }
                    }
                }),
            )
            .route(
                "/videos/99/hls1/init.mp4",
                get(|| async { (StatusCode::OK, "FMP4_INIT_HEADER") }),
            )
            .route(
                "/videos/99/hls1/seg0.ts",
                get(move |headers: AxumHeaderMap| {
                    let hits = Arc::clone(&auth_hits_s1);
                    async move {
                        if headers
                            .get("x-emby-token")
                            .and_then(|v| v.to_str().ok())
                            == Some("TOP_SECRET_EMBY_TOK")
                        {
                            hits.fetch_add(1, Ordering::SeqCst);
                            (StatusCode::OK, "ORIGIN_SEG0_PAYLOAD").into_response()
                        } else {
                            (StatusCode::UNAUTHORIZED, "missing auth").into_response()
                        }
                    }
                }),
            )
            .route(
                "/videos/99/hls1/redirect-cdn.ts",
                get(move |headers: AxumHeaderMap| {
                    let hits = Arc::clone(&auth_hits_s2);
                    async move {
                        if headers
                            .get("x-emby-token")
                            .and_then(|v| v.to_str().ok())
                            == Some("TOP_SECRET_EMBY_TOK")
                        {
                            hits.fetch_add(1, Ordering::SeqCst);
                        }
                        (
                            StatusCode::FOUND,
                            [(
                                LOCATION,
                                format!("http://127.0.0.1:{cdn_port}/cdn/seg-cdn.ts?from=302"),
                            )],
                            "",
                        )
                            .into_response()
                    }
                }),
            );

        let origin_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let origin_port = origin_listener.local_addr().unwrap().port();
        tokio::spawn(async move {
            axum::serve(origin_listener, origin_app).await.unwrap();
        });

        let relay = test_relay_server_with_resolver(
            Arc::new(RelayDnsResolver::system()),
            16,
            Duration::from_secs(300),
            Duration::from_secs(60),
        );
        let auth = RelayAuthSnapshot {
            server_id: "srv-hls".to_string(),
            origin_scheme: "http".to_string(),
            origin_host: "127.0.0.1".to_string(),
            origin_port,
            auth_header_name: "X-Emby-Authorization".to_string(),
            authorization_header: "MediaBrowser Token=\"TOP_SECRET_EMBY_TOK\"".to_string(),
            secondary_header_name: Some("X-Emby-Token".to_string()),
            secondary_header_value: Some("TOP_SECRET_EMBY_TOK".to_string()),
            fnos_signing_secret: None,
            proxy_url: None,
        };

        let master_relay_url = relay
            .register_grant(RelayGrantInput {
                client_session_id: "sess-hls-1".to_string(),
                target_url: format!("http://127.0.0.1:{origin_port}/videos/99/master.m3u8"),
                auth,
                allow_cross_protocol_downgrade: true,
            })
            .await
            .unwrap();
        assert!(
            master_relay_url.ends_with("/playlist.m3u8"),
            "HLS primary grant must preserve .m3u8 suffix for AVURLAsset compatibility: {master_relay_url}"
        );

        let caller = EmbyClient::new(DeviceHeaderInfo {
            client_name: "AVPlayerSim".to_string(),
            device_name: "iPhone".to_string(),
            device_id: "ios-1".to_string(),
            app_version: "0.2.0".to_string(),
        })
        .unwrap()
        .build_media_relay_http_client()
        .unwrap();

        let master_text = caller
            .get(&master_relay_url)
            .send()
            .await
            .unwrap()
            .text()
            .await
            .unwrap();
        assert!(master_text.contains("#EXTM3U"));
        let sub_playlist_url = master_text
            .lines()
            .find(|l| l.starts_with("http://127.0.0.1:"))
            .expect("variant playlist must be rewritten to loopback URL");
        assert!(
            sub_playlist_url.contains("/hls-s") && sub_playlist_url.ends_with("-sub.m3u8"),
            "variant playlist must use opaque server-registered handle with zero ?u= query: {sub_playlist_url}"
        );
        assert!(!sub_playlist_url.contains("?u="));

        // Forged ?u=<base64> or unregistered opaque subresource handle MUST be rejected!
        let base_prefix = master_relay_url.trim_end_matches("/playlist.m3u8");
        assert_eq!(
            caller
                .get(format!("{base_prefix}/seg.ts?u=aHR0cDovLzEyNy4wLjAuMTo4MA"))
                .send()
                .await
                .unwrap()
                .status(),
            StatusCode::BAD_REQUEST
        );
        assert_eq!(
            caller
                .get(format!("{base_prefix}/hls-s999999_0000000000000000-seg.ts"))
                .send()
                .await
                .unwrap()
                .status(),
            StatusCode::NOT_FOUND
        );

        let variant_text = caller
            .get(sub_playlist_url)
            .send()
            .await
            .unwrap()
            .text()
            .await
            .unwrap();
        assert!(variant_text.contains("#EXT-X-KEY:METHOD=AES-128,URI=\"http://127.0.0.1:"));
        assert!(variant_text.contains("#EXT-X-MAP:URI=\"http://127.0.0.1:"));
        assert!(
            variant_text.contains("/blocked"),
            "SSRF link-local segment in playlist must be neutralized to /blocked: {variant_text}"
        );

        // Extract rewritten key URL and media segment URLs and fetch them with ZERO auth headers from player:
        let key_url = variant_text
            .lines()
            .find(|l| l.starts_with("#EXT-X-KEY:"))
            .and_then(|l| l.split("URI=\"").nth(1))
            .and_then(|s| s.split('"').next())
            .unwrap();
        assert_eq!(
            caller
                .get(key_url)
                .send()
                .await
                .unwrap()
                .text()
                .await
                .unwrap(),
            "0123456789ABCDEF"
        );

        let seg_lines: Vec<&str> = variant_text
            .lines()
            .filter(|l| l.starts_with("http://127.0.0.1:"))
            .collect();
        assert_eq!(seg_lines.len(), 4);

        assert_eq!(
            caller
                .get(seg_lines[0])
                .send()
                .await
                .unwrap()
                .text()
                .await
                .unwrap(),
            "ORIGIN_SEG0_PAYLOAD"
        );
        // Segment 1 redirects 302 from origin -> cross-origin CDN: auth sent to origin, stripped on CDN!
        assert_eq!(
            caller
                .get(seg_lines[1])
                .send()
                .await
                .unwrap()
                .text()
                .await
                .unwrap(),
            "CDN_SEGMENT_PAYLOAD"
        );
        // Segment 2 points directly to cross-origin CDN: zero auth headers sent!
        assert_eq!(
            caller
                .get(seg_lines[2])
                .send()
                .await
                .unwrap()
                .text()
                .await
                .unwrap(),
            "CDN_SEGMENT_PAYLOAD"
        );
        // Segment 3 (169.254.169.254 SSRF) returns 502 Bad Gateway!
        assert_eq!(
            caller.get(seg_lines[3]).send().await.unwrap().status(),
            StatusCode::BAD_GATEWAY
        );

        assert!(
            !cdn_leaked_auth.load(Ordering::SeqCst),
            "cross-origin CDN must receive ZERO auth headers"
        );
        assert!(origin_saw_auth.load(Ordering::SeqCst) >= 5);

        // Revoking the session immediately invalidates ALL subresource & segment URLs!
        assert!(relay.revoke_session("sess-hls-1") >= 1);
        assert_eq!(
            caller.get(seg_lines[0]).send().await.unwrap().status(),
            StatusCode::NOT_FOUND
        );
    }

    struct StaticMockDnsLookup(Vec<SocketAddr>);
    impl AsyncDnsLookup for StaticMockDnsLookup {
        fn lookup(
            &self,
            _host: &str,
            port: u16,
        ) -> Pin<Box<dyn Future<Output = io::Result<Vec<SocketAddr>>> + Send + '_>> {
            let out: Vec<SocketAddr> = self
                .0
                .iter()
                .map(|sa| SocketAddr::new(sa.ip(), port))
                .collect();
            Box::pin(async move { Ok(out) })
        }
    }

    #[tokio::test]
    async fn mixed_public_and_private_dns_records_fail_closed_on_lan_origin() {
        let mixed_resolver = Arc::new(RelayDnsResolver::with_lookup(Arc::new(
            StaticMockDnsLookup(vec![
                "93.184.216.34:80".parse().unwrap(),
                "192.168.1.1:80".parse().unwrap(),
            ]),
        )));
        let relay = test_relay_server_with_resolver(
            mixed_resolver,
            DEFAULT_MAX_ACTIVE_GRANTS,
            DEFAULT_GRANT_TTL,
            DEFAULT_REDIRECT_CACHE_TTL,
        );
        let lan_auth = RelayAuthSnapshot {
            server_id: "srv-lan".to_string(),
            origin_scheme: "http".to_string(),
            origin_host: "192.168.1.10".to_string(),
            origin_port: 8096,
            auth_header_name: "X-Emby-Token".to_string(),
            authorization_header: "secret".to_string(),
            secondary_header_name: None,
            secondary_header_value: None,
            fnos_signing_secret: None,
            proxy_url: None,
        };
        let relay_url = relay
            .register_grant(RelayGrantInput {
                client_session_id: "sess-mixed-dns".to_string(),
                target_url: "http://mixed-cdn.attacker.example/video.mp4".to_string(),
                auth: lan_auth,
                allow_cross_protocol_downgrade: true,
            })
            .await
            .unwrap();

        let caller = test_caller_client();
        let resp = caller.get(&relay_url).send().await.unwrap();
        assert_eq!(
            resp.status(),
            StatusCode::BAD_GATEWAY,
            "Mixed public + private DNS A-records must fail closed with 502 Bad Gateway"
        );
    }

    #[test]
    fn canonicalize_ip_blocks_rfc8215_local_nat64_and_ipv4_compatible_loopback() {
        let compat_loopback: IpAddr = "::7f00:1".parse().unwrap();
        assert!(is_loopback_ip(compat_loopback));
        assert!(!is_private_lan_ip(compat_loopback));

        let rfc8215_loopback: IpAddr = "64:ff9b:1::7f00:1".parse().unwrap();
        assert!(is_loopback_ip(rfc8215_loopback));

        let rfc8215_zero_net: IpAddr = "64:ff9b:1::1".parse().unwrap();
        assert!(!is_loopback_ip(rfc8215_zero_net));
        assert!(
            emby_api::net_guard::is_always_blocked_cross_origin_ip(rfc8215_zero_net),
            "RFC 8215 64:ff9b:1::1 embeds 0.0.0.1 and must stay always-blocked"
        );

        let rfc8215_lan: IpAddr = "64:ff9b:1::10.0.0.1".parse().unwrap();
        assert!(!is_loopback_ip(rfc8215_lan));
        assert!(
            is_private_lan_ip(rfc8215_lan),
            "RFC 8215 64:ff9b:1::/48 must never fall through as public internet"
        );
    }

    #[tokio::test]
    async fn clash_mi_dual_stack_fake_ip_198_18_and_fc00_allows_cross_origin_and_drops_ula() {
        // Reproduces Clash Mi / Mihomo iOS TUN dual-stack Fake-IP (`198.18.0.1/16` + `fc00::/18` or `fdfe:dcba:9876::/64`).
        // Previously, the paired ULA IPv6 Fake-IP caused `resolve_validated_addrs` to reject the entire hop with 502!
        let dual_fake_resolver = Arc::new(RelayDnsResolver::with_lookup(Arc::new(
            StaticMockDnsLookup(vec![
                "198.18.0.42:443".parse().unwrap(),
                "[fc00::2a]:443".parse().unwrap(),
                "[fdfe:dcba:9876::2a]:443".parse().unwrap(),
            ]),
        )));
        let auth = RelayAuthSnapshot {
            server_id: "srv-public".to_string(),
            origin_scheme: "https".to_string(),
            origin_host: "emby.example.com".to_string(),
            origin_port: 443,
            auth_header_name: "X-Emby-Token".to_string(),
            authorization_header: "secret".to_string(),
            secondary_header_name: None,
            secondary_header_value: None,
            fnos_signing_secret: None,
            proxy_url: None,
        };
        let target = Url::parse("https://cdn-302.example.net/video.mkv").unwrap();
        let grant = Arc::new(MediaRelayGrant::new(
            target.clone(),
            auth.clone(),
            true,
            Instant::now() + Duration::from_secs(60),
        ));
        let validated = dual_fake_resolver
            .resolve_validated_addrs(&target, &auth, &grant)
            .await
            .expect(
                "Clash Mi dual-stack Fake-IP (198.18.x.x + fc00::/7) must not be blocked with 502",
            );
        assert_eq!(
            validated,
            vec!["198.18.0.42:443".parse::<SocketAddr>().unwrap()]
        );

        // Security invariant: Fake-IP paired with loopback / link-local / RFC1918 MUST STILL fail closed!
        for (bad_ip, expected_tag) in [
            ("127.0.0.1:443", "(loopback)"),
            ("169.254.169.254:443", "(link-local)"),
            ("192.168.1.1:443", "(private-192.168)"),
        ] {
            let mixed_bad = Arc::new(RelayDnsResolver::with_lookup(Arc::new(
                StaticMockDnsLookup(vec![
                    "198.18.0.42:443".parse().unwrap(),
                    bad_ip.parse().unwrap(),
                ]),
            )));
            let res = mixed_bad
                .resolve_validated_addrs(&target, &auth, &grant)
                .await;
            match res {
                Err(RelayUpstreamFailure::BadGateway(msg)) => {
                    assert!(
                        msg.contains(expected_tag),
                        "Expected diagnostic tag {expected_tag} for {bad_ip}, got: {msg}"
                    );
                }
                other => panic!("198.18.0.42 paired with {bad_ip} must fail closed, got {other:?}"),
            }
        }
    }

    #[tokio::test]
    async fn clash_mi_standalone_fake_v6_unspecified_aaaa_and_system_proxy_paths_never_false_block()
    {
        let auth = RelayAuthSnapshot {
            server_id: "srv-public".to_string(),
            origin_scheme: "https".to_string(),
            origin_host: "emby.example.com".to_string(),
            origin_port: 443,
            auth_header_name: "X-Emby-Token".to_string(),
            authorization_header: "secret".to_string(),
            secondary_header_name: None,
            secondary_header_value: None,
            fnos_signing_secret: None,
            proxy_url: None,
        };
        let target = Url::parse("https://cdn-302.example.net/video.mkv").unwrap();
        let grant = Arc::new(MediaRelayGrant::new(
            target.clone(),
            auth.clone(),
            true,
            Instant::now() + Duration::from_secs(60),
        ));

        // 1. Standalone Mihomo Fake-IPv6 (`fc00::/8` and `fdfe:dcba:9876::/48`) allowed on cross-origin hop
        for fake_v6 in ["[fc00::42]:443", "[fdfe:dcba:9876::42]:443"] {
            let resolver = Arc::new(RelayDnsResolver::with_lookup(Arc::new(
                StaticMockDnsLookup(vec![fake_v6.parse().unwrap()]),
            )));
            let validated = resolver
                .resolve_validated_addrs(&target, &auth, &grant)
                .await
                .unwrap_or_else(|e| {
                    panic!("Expected standalone Mihomo Fake-IPv6 {fake_v6} allowed, got {e:?}")
                });
            assert_eq!(validated, vec![fake_v6.parse::<SocketAddr>().unwrap()]);
        }

        // 2. Real random RFC 4193 ULA (`fd12:...`) without active Apple utun MUST still fail closed!
        let real_ula_resolver = Arc::new(RelayDnsResolver::with_lookup(Arc::new(
            StaticMockDnsLookup(vec!["[fd12:3456:789a::1]:443".parse().unwrap()]),
        )));
        let ula_res = real_ula_resolver
            .resolve_validated_addrs(&target, &auth, &grant)
            .await;
        assert!(
            matches!(ula_res, Err(RelayUpstreamFailure::BadGateway(m)) if m.contains("(ula-v6)")),
            "Real RFC 4193 ULA must remain blocked, got: {ula_res:?}"
        );

        // 3. `198.18.0.42` + `::` (Clash DNS blocking AAAA) strips `::` and succeeds
        let fake_plus_unspec = Arc::new(RelayDnsResolver::with_lookup(Arc::new(
            StaticMockDnsLookup(vec![
                "198.18.0.42:443".parse().unwrap(),
                "[::]:443".parse().unwrap(),
            ]),
        )));
        let cleaned = fake_plus_unspec
            .resolve_validated_addrs(&target, &auth, &grant)
            .await
            .expect("198.18.0.42 + :: must strip unspecified AAAA and succeed");
        assert_eq!(
            cleaned,
            vec!["198.18.0.42:443".parse::<SocketAddr>().unwrap()]
        );

        // 4. Under detected OS system HTTP proxy (e.g. Clash Mi `127.0.0.1:7890`), standard Fake-IPs
        //    (`198.18.x.x`, `172.19.x.x`, `100.64.x.x`, `fc00::42`) and sinkhole placeholders (`0.0.0.0`, `::`)
        //    pass validation, while loopback (`127.0.0.1`), metadata (`169.254.169.254`), and unrouted
        //    RFC1918 LAN (`10.8.0.42`, `192.168.1.1`) strictly fail closed against proxy DIRECT SSRF!
        for allowed in [
            "198.18.0.42:443",
            "172.19.0.42:443",
            "100.64.0.88:443",
            "[fc00::42]:443",
            "0.0.0.0:443",
            "[::]:443",
        ] {
            let resolver = Arc::new(RelayDnsResolver::with_lookup(Arc::new(
                StaticMockDnsLookup(vec![allowed.parse().unwrap()]),
            )));
            resolver
                .validate_system_proxied_cross_origin_dns(&target, &auth, &grant)
                .await
                .unwrap_or_else(|e| {
                    panic!("Expected {allowed} not to false-block system HTTP proxy, got {e:?}")
                });
        }
        for (blocked, tag) in [
            ("127.0.0.1:443", "(loopback)"),
            ("169.254.169.254:443", "(link-local)"),
            ("[fe80::1]:443", "(link-local-v6)"),
            ("10.8.0.42:443", "(private-10)"),
            ("192.168.1.1:443", "(private-192.168)"),
        ] {
            let resolver = Arc::new(RelayDnsResolver::with_lookup(Arc::new(
                StaticMockDnsLookup(vec![blocked.parse().unwrap()]),
            )));
            let res = resolver
                .validate_system_proxied_cross_origin_dns(&target, &auth, &grant)
                .await;
            assert!(
                matches!(res, Err(RelayUpstreamFailure::BadGateway(m)) if m.contains(tag)),
                "Expected {blocked} to remain blocked under system HTTP proxy with {tag}, got {res:?}"
            );
        }
    }
}
