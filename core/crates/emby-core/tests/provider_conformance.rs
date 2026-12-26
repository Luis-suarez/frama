use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::{Arc, Mutex};

use axum::http::{HeaderMap, StatusCode, Uri};
use axum::response::IntoResponse;
use axum::routing::{get, post, put};
use axum::{Json, Router};
use emby_api::{fnos_build_authx_header, fnos_sorted_query_material};
use emby_core::{
    get_backend_capabilities, CoreError, DeviceInfo, EmbyCore, LibraryQuery, PlaybackEventInput,
    PlaybackEventKind, PlaybackReportResult, ServerKind, ServerLoginInput,
};
use serde_json::Value;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use url::Url;

const FIXTURE_EMBY_CUVEE: &str = include_str!("fixtures/emby_cuvee.json");
const FIXTURE_JELLYFIN_12: &str = include_str!("fixtures/jellyfin12.json");
const FIXTURE_PLEX: &str = include_str!("fixtures/plex.json");
const FIXTURE_FNOS_09: &str = include_str!("fixtures/fnos_09.json");

const MEDIA_PAYLOAD: &str = "CONFORMANCE_MEDIA_PAYLOAD";
const SUBTITLE_PAYLOAD: &str = "1\n00:00:01,000 --> 00:00:02,000\nConformance Subtitle\n";

type EmbyRecordedEvents = Arc<Mutex<Vec<(String, String, u64, bool, String)>>>;
type PlexRecordedTimelines = Arc<Mutex<Vec<(String, String, String, String)>>>;

struct TempDirGuard(PathBuf);

impl TempDirGuard {
    fn new(prefix: &str) -> Self {
        let dir = std::env::temp_dir().join(format!(
            "frama-conformance-{prefix}-{}-{}",
            std::process::id(),
            rand::random::<u64>()
        ));
        std::fs::create_dir_all(&dir).expect("create temp test dir");
        Self(dir)
    }

    fn path_string(&self) -> String {
        self.0.to_string_lossy().into_owned()
    }
}

impl Drop for TempDirGuard {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

fn test_device_info() -> DeviceInfo {
    DeviceInfo {
        client_name: "Frama".to_string(),
        device_name: "Conformance TV".to_string(),
        device_id: "conformance-device-01".to_string(),
        app_version: "0.1.0".to_string(),
    }
}

fn fixture_json(raw: &str) -> Value {
    serde_json::from_str(raw).expect("valid golden fixture JSON")
}

fn percent_decode_once(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            let hi = (bytes[i + 1] as char).to_digit(16);
            let lo = (bytes[i + 2] as char).to_digit(16);
            if let (Some(h), Some(l)) = (hi, lo) {
                out.push(((h << 4) | l) as u8);
                i += 3;
                continue;
            }
        }
        out.push(bytes[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

/// Inspect both raw and multi-layer percent-decoded forms so encoded or nested secrets never slip
/// past zero-leakage assertions.
fn assert_no_secret_leakage(context: &str, text: &str, sentinels: &[&str]) {
    let decoded1 = percent_decode_once(text);
    let decoded2 = percent_decode_once(&decoded1);
    for (stage, candidate) in [
        ("raw", text),
        ("decoded1", &decoded1),
        ("decoded2", &decoded2),
    ] {
        for sentinel in sentinels {
            assert!(
                !candidate.contains(sentinel),
                "[{context}:{stage}] leaked sentinel credential '{sentinel}' in: {candidate}"
            );
        }
        let lower = candidate.to_ascii_lowercase();
        for forbidden_param in [
            "api_key=",
            "x-plex-token=",
            "x-emby-token=",
            "authx=",
            "accesstoken=",
            "access_token=",
            "token=",
            "password=",
        ] {
            assert!(
                !lower.contains(forbidden_param),
                "[{context}:{stage}] leaked forbidden query param '{forbidden_param}' in: {candidate}"
            );
        }
    }
}

/// Minimal zero-dependency loopback HTTP/1.1 GET helper used to exercise the real `frama-proxy`
/// loopback relay without any client-side credentials.
async fn http_get_loopback(raw_url: &str) -> (u16, String) {
    let parsed = Url::parse(raw_url).expect("valid loopback url");
    let host = parsed.host_str().expect("loopback host");
    let port = parsed.port_or_known_default().expect("loopback port");
    let mut path_and_query = parsed.path().to_string();
    if let Some(q) = parsed.query() {
        path_and_query.push('?');
        path_and_query.push_str(q);
    }

    let mut stream = TcpStream::connect((host, port))
        .await
        .expect("connect to loopback relay");
    let req = format!(
        "GET {path_and_query} HTTP/1.1\r\nHost: {host}:{port}\r\nConnection: close\r\n\r\n"
    );
    stream.write_all(req.as_bytes()).await.expect("write GET");
    let mut buf = Vec::new();
    stream.read_to_end(&mut buf).await.expect("read response");
    let text = String::from_utf8_lossy(&buf).into_owned();
    let (head, body) = text.split_once("\r\n\r\n").unwrap_or((text.as_str(), ""));
    let status_line = head.lines().next().unwrap_or("");
    let status = status_line
        .split_whitespace()
        .nth(1)
        .and_then(|code| code.parse::<u16>().ok())
        .unwrap_or(0);
    (status, body.to_string())
}

fn check_emby_headers(
    headers: &HeaderMap,
    expected_token: &str,
    require_modern_auth: bool,
) -> bool {
    let token_hdr =
        headers.get("x-emby-token").and_then(|v| v.to_str().ok()) == Some(expected_token);
    let expected_tok_part = format!("Token=\"{expected_token}\"");
    if require_modern_auth {
        let modern_ok = headers
            .get("authorization")
            .and_then(|v| v.to_str().ok())
            .is_some_and(|v| v.contains("MediaBrowser") && v.contains(&expected_tok_part));
        modern_ok && token_hdr
    } else {
        let emby_ok = headers
            .get("x-emby-authorization")
            .and_then(|v| v.to_str().ok())
            .is_some_and(|v| v.contains("MediaBrowser") && v.contains(&expected_tok_part));
        emby_ok && token_hdr
    }
}

fn check_plex_headers(headers: &HeaderMap, expected_token: &str) -> bool {
    headers.get("x-plex-token").and_then(|v| v.to_str().ok()) == Some(expected_token)
}

fn fnos_query_payload(uri: &Uri) -> String {
    let parsed = Url::parse(&format!("http://localhost{uri}")).expect("valid fnos uri");
    fnos_sorted_query_material(&parsed)
}

fn verify_fnos_signed_headers(
    headers: &HeaderMap,
    expected_token: &str,
    pathname: &str,
    payload: &str,
) -> bool {
    if headers.get("authorization").and_then(|v| v.to_str().ok()) != Some(expected_token) {
        return false;
    }
    if headers
        .get("x-trim-client-version")
        .and_then(|v| v.to_str().ok())
        != Some("640")
    {
        return false;
    }
    let Some(actual_authx) = headers.get("authx").and_then(|v| v.to_str().ok()) else {
        return false;
    };
    let mut nonce = None;
    let mut timestamp = None;
    for part in actual_authx.split('&') {
        if let Some((k, v)) = part.split_once('=') {
            match k {
                "nonce" => nonce = Some(v),
                "timestamp" => timestamp = v.parse::<u64>().ok(),
                _ => {}
            }
        }
    }
    let (Some(n), Some(ts)) = (nonce, timestamp) else {
        return false;
    };
    let expected_authx = fnos_build_authx_header("", pathname, payload, n, ts);
    actual_authx == expected_authx
}

fn assert_valid_non_empty_http_url<'a>(
    context: &str,
    field: &str,
    raw: Option<&'a str>,
    sentinels: &[&str],
) -> &'a str {
    let val = raw
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| panic!("[{context}] expected non-empty URL for {field}, got {raw:?}"));
    let parsed = Url::parse(val)
        .unwrap_or_else(|e| panic!("[{context}] invalid URL for {field} ('{val}'): {e}"));
    assert!(
        matches!(parsed.scheme(), "http" | "https"),
        "[{context}] unexpected URL scheme for {field}: {val}"
    );
    assert_no_secret_leakage(context, val, sentinels);
    val
}

struct ConformanceSpec {
    label: &'static str,
    kind: ServerKind,
    base_url: String,
    username: &'static str,
    password: &'static str,
    sentinels: Vec<&'static str>,
    expected_auth_header: &'static str,
    expect_fnos_secret: bool,
    expected_library_id: &'static str,
    expected_item_id: &'static str,
    expected_title_substr: &'static str,
    search_keyword: &'static str,
    expected_min_media_sources: usize,
    expected_external_subtitle_count: usize,
    expected_subtitle_track_count: usize,
    forbidden_subtitle_indices: Vec<u32>,
    expected_play_session_id: Option<&'static str>,
    expect_backdrop: bool,
    media_upstream_hits: Arc<AtomicU32>,
    subtitle_upstream_hits: Arc<AtomicU32>,
}

/// Shared end-to-end contract suite executed identically across all 4 media server providers
/// (Emby/Cuvee, Jellyfin 12, Plex, fnOS 0.9+).
async fn run_provider_conformance_contract(spec: &ConformanceSpec) {
    let dir = TempDirGuard::new(spec.label);
    let core = EmbyCore::new(dir.path_string(), test_device_info()).expect("init EmbyCore");

    // 1. Unauthenticated verify_server
    let pub_info = core
        .verify_server(spec.base_url.clone(), spec.kind, None)
        .await
        .expect("verify_server should succeed");
    assert_eq!(pub_info.server_kind, spec.kind);
    assert!(!pub_info.server_id.trim().is_empty());
    assert!(!pub_info.server_name.trim().is_empty());
    assert_no_secret_leakage(spec.label, &format!("{pub_info:?}"), &spec.sentinels);

    // 2. Login & Auth Context
    let profile = core
        .add_and_login_server(ServerLoginInput {
            server_kind: spec.kind,
            server_url: spec.base_url.clone(),
            username: spec.username.to_string(),
            password: spec.password.to_string(),
            display_name: Some(format!("{} Test", spec.label)),
            proxy_url: None,
        })
        .await
        .expect("add_and_login_server should succeed");
    assert_eq!(profile.server_kind, spec.kind);
    assert!(profile.is_active);
    assert_no_secret_leakage(spec.label, &format!("{profile:?}"), &spec.sentinels);

    let auth_ctx = core
        .get_active_server_auth_context()
        .await
        .expect("get_active_server_auth_context should succeed");
    assert_eq!(auth_ctx.auth_header_name, spec.expected_auth_header);
    assert!(!auth_ctx.authorization_header.trim().is_empty());
    assert_eq!(
        auth_ctx.fnos_signing_secret.is_some(),
        spec.expect_fnos_secret
    );
    assert_no_secret_leakage(spec.label, &format!("{auth_ctx:?}"), &spec.sentinels);

    // 3. Library views & Home data (explicit per-field URL assertions)
    let views = core
        .get_library_views()
        .await
        .expect("get_library_views should succeed");
    assert!(
        views.iter().any(|v| v.id == spec.expected_library_id),
        "[{}] expected library '{}' in {:?}",
        spec.label,
        spec.expected_library_id,
        views
    );
    assert_no_secret_leakage(spec.label, &format!("{views:?}"), &spec.sentinels);

    let home = core
        .get_home_data()
        .await
        .expect("get_home_data should succeed");
    assert!(
        !home.latest_sections.is_empty(),
        "[{}] home latest_sections empty",
        spec.label
    );
    let first_card = &home.latest_sections[0].items[0];
    assert_eq!(first_card.id, spec.expected_item_id);
    assert!(
        first_card.title.contains(spec.expected_title_substr),
        "[{}] unexpected title '{}'",
        spec.label,
        first_card.title
    );
    assert!(
        first_card.rating.is_some(),
        "[{}] expected hydrated rating on home latest card: {first_card:?}",
        spec.label
    );
    assert_valid_non_empty_http_url(
        spec.label,
        "home.latest[0].poster_url",
        first_card.poster_url.as_deref(),
        &spec.sentinels,
    );
    assert_no_secret_leakage(spec.label, &format!("{home:?}"), &spec.sentinels);

    // 4. Library items & Detail (explicit poster/backdrop checks)
    let paged = core
        .get_library_items(LibraryQuery {
            parent_id: spec.expected_library_id.to_string(),
            start_index: 0,
            limit: 42,
            sort_by: Some("DateCreated".to_string()),
            sort_order: Some("Descending".to_string()),
            include_item_types: None,
            filters: None,
            min_year: None,
            max_year: None,
            genre: None,
        })
        .await
        .expect("get_library_items should succeed");
    assert!(
        paged.items.iter().any(|c| c.id == spec.expected_item_id),
        "[{}] expected item '{}' in library items",
        spec.label,
        spec.expected_item_id
    );
    assert_no_secret_leakage(spec.label, &format!("{paged:?}"), &spec.sentinels);

    let detail = core
        .get_item_detail(spec.expected_item_id.to_string())
        .await
        .expect("get_item_detail should succeed");
    assert_eq!(detail.id, spec.expected_item_id);
    assert!(detail.title.contains(spec.expected_title_substr));
    assert!(detail.duration_ms.unwrap_or(0) > 0);
    assert_valid_non_empty_http_url(
        spec.label,
        "detail.poster_url",
        detail.poster_url.as_deref(),
        &spec.sentinels,
    );
    if spec.expect_backdrop {
        assert_valid_non_empty_http_url(
            spec.label,
            "detail.backdrop_url",
            detail.backdrop_url.as_deref(),
            &spec.sentinels,
        );
    } else {
        assert!(
            detail.backdrop_url.is_none(),
            "[{}] backend without backdrop must NOT synthesize fake Emby backdrop URL, got {:?}",
            spec.label,
            detail.backdrop_url
        );
    }
    assert_no_secret_leakage(spec.label, &format!("{detail:?}"), &spec.sentinels);

    // 5. Search & Capability-driven Played/Favorite
    let searched = core
        .search_items(spec.search_keyword.to_string(), 20, None)
        .await
        .expect("search_items should succeed");
    assert!(
        searched.iter().any(|c| c.id == spec.expected_item_id),
        "[{}] search did not return expected item",
        spec.label
    );
    assert_no_secret_leakage(spec.label, &format!("{searched:?}"), &spec.sentinels);

    core.set_item_played(spec.expected_item_id.to_string(), true)
        .await
        .expect("set_item_played should succeed");

    let caps = get_backend_capabilities(spec.kind);
    let fav_res = core
        .set_item_favorite(spec.expected_item_id.to_string(), true)
        .await;
    if caps.supports_favorites_shelf {
        assert!(
            fav_res.is_ok(),
            "[{}] favorite should succeed: {fav_res:?}",
            spec.label
        );
    } else {
        assert!(
            matches!(fav_res, Err(CoreError::InvalidInput { .. })),
            "[{}] unsupported favorite must return InvalidInput, got: {fav_res:?}",
            spec.label
        );
    }

    // 6. Resolve Playback + Real Loopback Relay End-to-End Request + Zero Secret Leakage
    let plan = core
        .resolve_playback(spec.expected_item_id.to_string(), None)
        .await
        .expect("resolve_playback should succeed");
    assert!(
        plan.media_sources.len() >= spec.expected_min_media_sources,
        "[{}] expected >= {} media sources, got {}",
        spec.label,
        spec.expected_min_media_sources,
        plan.media_sources.len()
    );
    assert_valid_non_empty_http_url(
        spec.label,
        "plan.stream_url",
        Some(plan.stream_url.as_str()),
        &spec.sentinels,
    );
    if let Some(expected_ps) = spec.expected_play_session_id {
        assert_eq!(
            plan.play_session_id, expected_ps,
            "[{}] plan.play_session_id must preserve server-supplied PlaySessionId",
            spec.label
        );
    } else {
        assert!(
            !plan.play_session_id.trim().is_empty(),
            "[{}] expected non-empty play_session_id",
            spec.label
        );
    }
    let relay_url = assert_valid_non_empty_http_url(
        spec.label,
        "plan.relay_stream_url",
        plan.relay_stream_url.as_deref(),
        &spec.sentinels,
    );
    assert!(
        relay_url.starts_with("http://127.0.0.1:"),
        "[{}] unexpected relay_stream_url: {relay_url}",
        spec.label
    );
    assert!(
        !plan.audio_tracks.is_empty(),
        "[{}] expected parsed audio tracks",
        spec.label
    );
    assert_eq!(
        plan.subtitle_tracks.len(),
        spec.expected_subtitle_track_count,
        "[{}] unexpected subtitle_tracks count: {:?}",
        spec.label,
        plan.subtitle_tracks
    );
    for forbidden_idx in &spec.forbidden_subtitle_indices {
        assert!(
            plan.subtitle_tracks
                .iter()
                .all(|t| t.emby_index != *forbidden_idx),
            "[{}] invalid external subtitle index {} must not leak into subtitle_tracks: {:?}",
            spec.label,
            forbidden_idx,
            plan.subtitle_tracks
        );
    }
    assert_eq!(
        plan.external_subtitles.len(),
        spec.expected_external_subtitle_count,
        "[{}] unexpected external subtitle count: {:?}",
        spec.label,
        plan.external_subtitles
    );
    let mut sub_relay_urls: Vec<String> = Vec::new();
    for sub in &plan.external_subtitles {
        assert_valid_non_empty_http_url(
            spec.label,
            "external_subtitle.url",
            Some(sub.url.as_str()),
            &spec.sentinels,
        );
        let sub_relay = assert_valid_non_empty_http_url(
            spec.label,
            "external_subtitle.relay_url",
            sub.relay_url.as_deref(),
            &spec.sentinels,
        );
        assert!(sub_relay.starts_with("http://127.0.0.1:"));
        let (sub_status, sub_body) = http_get_loopback(sub_relay).await;
        assert_eq!(
            sub_status, 200,
            "[{}] subtitle loopback relay should authenticate upstream and return 200",
            spec.label
        );
        assert!(
            sub_body.contains("Conformance Subtitle"),
            "[{}] unexpected subtitle body from relay: {sub_body}",
            spec.label
        );
        sub_relay_urls.push(sub_relay.to_string());
    }
    assert_no_secret_leakage(spec.label, &format!("{plan:?}"), &spec.sentinels);

    // Exercise the real loopback media relay without any client credentials:
    // upstream mock enforces real backend auth headers / fnOS authx signature.
    let (media_status, media_body) = http_get_loopback(relay_url).await;
    assert_eq!(
        media_status, 200,
        "[{}] media loopback relay should inject backend auth headers and return 200",
        spec.label
    );
    assert_eq!(
        media_body, MEDIA_PAYLOAD,
        "[{}] unexpected media payload from loopback relay",
        spec.label
    );
    assert_eq!(
        spec.media_upstream_hits.load(Ordering::SeqCst),
        1,
        "[{}] expected exactly 1 upstream media hit before revocation",
        spec.label
    );
    assert_eq!(
        spec.subtitle_upstream_hits.load(Ordering::SeqCst),
        spec.expected_external_subtitle_count as u32,
        "[{}] expected upstream subtitle hits before revocation",
        spec.label
    );

    // 7. Playback Event Reporting (Start@0ms -> Stopped@90_000ms) + Relay Revocation Verification
    let start_res = core
        .report_playback_event(PlaybackEventInput {
            client_session_id: Some(plan.client_session_id.clone()),
            server_id: Some(plan.server_id.clone()),
            item_id: plan.item_id.clone(),
            media_source_id: plan.media_source_id.clone(),
            play_session_id: plan.play_session_id.clone(),
            kind: PlaybackEventKind::Start,
            position_ms: 0,
            is_paused: false,
        })
        .await
        .expect("report Start should succeed");
    assert_eq!(start_res, PlaybackReportResult::Sent);

    let stop_res = core
        .report_playback_event(PlaybackEventInput {
            client_session_id: Some(plan.client_session_id.clone()),
            server_id: Some(plan.server_id.clone()),
            item_id: plan.item_id.clone(),
            media_source_id: plan.media_source_id.clone(),
            play_session_id: plan.play_session_id.clone(),
            kind: PlaybackEventKind::Stopped,
            position_ms: 90_000,
            is_paused: true,
        })
        .await
        .expect("report Stopped should succeed");
    assert_eq!(stop_res, PlaybackReportResult::Sent);

    core.revoke_playback_relay(plan.client_session_id).await;

    // Post-revocation: both primary media AND external subtitle relay grants MUST return exact 404
    // without forwarding any additional requests to the upstream server.
    let (revoked_media_status, _) = http_get_loopback(relay_url).await;
    assert_eq!(
        revoked_media_status, 404,
        "[{}] revoked media relay grant must return exact 404",
        spec.label
    );
    for sub_relay in &sub_relay_urls {
        let (revoked_sub_status, _) = http_get_loopback(sub_relay).await;
        assert_eq!(
            revoked_sub_status, 404,
            "[{}] revoked subtitle relay grant must return exact 404",
            spec.label
        );
    }
    assert_eq!(
        spec.media_upstream_hits.load(Ordering::SeqCst),
        1,
        "[{}] revoked media relay must not touch upstream server",
        spec.label
    );
    assert_eq!(
        spec.subtitle_upstream_hits.load(Ordering::SeqCst),
        spec.expected_external_subtitle_count as u32,
        "[{}] revoked subtitle relay must not touch upstream server",
        spec.label
    );
}

#[tokio::test]
async fn provider_conformance_emby_cuvee_golden_fixture() {
    const TOK: &str = "CONFORMANCE_SENTINEL_TOKEN_EMBY_111";
    let fx = Arc::new(fixture_json(FIXTURE_EMBY_CUVEE));
    let verify_had_secret = Arc::new(AtomicBool::new(false));
    let latest_fallback_hits = Arc::new(AtomicU32::new(0));
    let media_hits = Arc::new(AtomicU32::new(0));
    let sub_hits = Arc::new(AtomicU32::new(0));
    let events: EmbyRecordedEvents = Arc::new(Mutex::new(Vec::new()));

    let fx_pub = fx.clone();
    let verify_flag = verify_had_secret.clone();
    let fx_auth = fx.clone();
    let fx_views = fx.clone();
    let fx_resume = fx.clone();
    let fx_fav = fx.clone();
    let fx_latest = fx.clone();
    let fx_items = fx.clone();
    let fb_hits = latest_fallback_hits.clone();
    let fx_detail = fx.clone();
    let fx_pb = fx.clone();
    let media_hits_r = media_hits.clone();
    let sub_hits_r = sub_hits.clone();
    let ev_start = events.clone();
    let ev_stop = events.clone();

    let app = Router::new()
        .route(
            "/System/Info/Public",
            get(move |headers: HeaderMap, uri: Uri| {
                let fx = fx_pub.clone();
                let flag = verify_flag.clone();
                async move {
                    if format!("{headers:?} {uri}").contains("CONFORMANCE_SENTINEL_") {
                        flag.store(true, Ordering::SeqCst);
                    }
                    Json(fx["public_info"].clone())
                }
            }),
        )
        .route(
            "/Users/AuthenticateByName",
            post(move || {
                let fx = fx_auth.clone();
                async move { Json(fx["auth"].clone()) }
            }),
        )
        .route(
            "/Users/emby-user-01/Views",
            get(move |headers: HeaderMap| {
                let fx = fx_views.clone();
                async move {
                    if !check_emby_headers(&headers, TOK, false) {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    Json(fx["views"].clone()).into_response()
                }
            }),
        )
        .route(
            "/Users/emby-user-01/Items/Resume",
            get(move |headers: HeaderMap| {
                let fx = fx_resume.clone();
                async move {
                    if !check_emby_headers(&headers, TOK, false) {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    Json(fx["resume"].clone()).into_response()
                }
            }),
        )
        .route(
            "/Users/emby-user-01/Items/Latest",
            get(move |headers: HeaderMap| {
                let fx = fx_latest.clone();
                async move {
                    if !check_emby_headers(&headers, TOK, false) {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    Json(fx["latest_wrapped_missing_ratings"].clone()).into_response()
                }
            }),
        )
        .route(
            "/Users/emby-user-01/Items",
            get(move |headers: HeaderMap, uri: Uri| {
                let fx = fx_items.clone();
                let fx_f = fx_fav.clone();
                let hits = fb_hits.clone();
                async move {
                    if !check_emby_headers(&headers, TOK, false) {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    let q = uri.query().unwrap_or_default();
                    if q.contains("IsFavorite") {
                        return Json(fx_f["favorites"].clone()).into_response();
                    }
                    if q.contains("SortBy=DateCreated") {
                        hits.fetch_add(1, Ordering::SeqCst);
                    }
                    Json(fx["items_with_ratings"].clone()).into_response()
                }
            }),
        )
        .route(
            "/Users/emby-user-01/Items/mov-cuvee-1",
            get(move |headers: HeaderMap| {
                let fx = fx_detail.clone();
                async move {
                    if !check_emby_headers(&headers, TOK, false) {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    Json(fx["detail"].clone()).into_response()
                }
            }),
        )
        .route(
            "/Items/mov-cuvee-1/PlaybackInfo",
            post(move |headers: HeaderMap| {
                let fx = fx_pb.clone();
                async move {
                    if !check_emby_headers(&headers, TOK, false) {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    Json(fx["playback_info"].clone()).into_response()
                }
            }),
        )
        .route(
            "/Videos/mov-cuvee-1/stream.mkv",
            get(move |headers: HeaderMap, uri: Uri| {
                let h = media_hits_r.clone();
                async move {
                    if !check_emby_headers(&headers, TOK, false)
                        || uri
                            .query()
                            .unwrap_or_default()
                            .to_ascii_lowercase()
                            .contains("api_key=")
                    {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    h.fetch_add(1, Ordering::SeqCst);
                    (StatusCode::OK, MEDIA_PAYLOAD).into_response()
                }
            }),
        )
        .route(
            "/Videos/mov-cuvee-1/src-cuvee-4k/Subtitles/2/Stream.ass",
            get(move |headers: HeaderMap, uri: Uri| {
                let h = sub_hits_r.clone();
                async move {
                    if !check_emby_headers(&headers, TOK, false)
                        || uri
                            .query()
                            .unwrap_or_default()
                            .to_ascii_lowercase()
                            .contains("api_key=")
                    {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    h.fetch_add(1, Ordering::SeqCst);
                    (StatusCode::OK, SUBTITLE_PAYLOAD).into_response()
                }
            }),
        )
        .route(
            "/Users/emby-user-01/PlayedItems/mov-cuvee-1",
            post(|headers: HeaderMap| async move {
                if !check_emby_headers(&headers, TOK, false) {
                    return StatusCode::UNAUTHORIZED.into_response();
                }
                Json(serde_json::json!({ "Played": true })).into_response()
            }),
        )
        .route(
            "/Users/emby-user-01/FavoriteItems/mov-cuvee-1",
            post(|headers: HeaderMap| async move {
                if !check_emby_headers(&headers, TOK, false) {
                    return StatusCode::UNAUTHORIZED.into_response();
                }
                Json(serde_json::json!({ "IsFavorite": true })).into_response()
            }),
        )
        .route(
            "/Sessions/Playing",
            post(move |headers: HeaderMap, Json(body): Json<Value>| {
                let ev = ev_start.clone();
                async move {
                    if !check_emby_headers(&headers, TOK, false) {
                        return StatusCode::UNAUTHORIZED;
                    }
                    ev.lock().unwrap().push((
                        "start".to_string(),
                        body["ItemId"].as_str().unwrap_or("").to_string(),
                        body["PositionTicks"].as_u64().unwrap_or(u64::MAX),
                        body["IsPaused"].as_bool().unwrap_or(true),
                        body["PlaySessionId"].as_str().unwrap_or("").to_string(),
                    ));
                    StatusCode::NO_CONTENT
                }
            }),
        )
        .route(
            "/Sessions/Playing/Stopped",
            post(move |headers: HeaderMap, Json(body): Json<Value>| {
                let ev = ev_stop.clone();
                async move {
                    if !check_emby_headers(&headers, TOK, false) {
                        return StatusCode::UNAUTHORIZED;
                    }
                    ev.lock().unwrap().push((
                        "stopped".to_string(),
                        body["ItemId"].as_str().unwrap_or("").to_string(),
                        body["PositionTicks"].as_u64().unwrap_or(u64::MAX),
                        body["IsPaused"].as_bool().unwrap_or(false),
                        body["PlaySessionId"].as_str().unwrap_or("").to_string(),
                    ));
                    StatusCode::NO_CONTENT
                }
            }),
        );

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });

    let spec = ConformanceSpec {
        label: "emby-cuvee",
        kind: ServerKind::Emby,
        base_url: format!("http://{addr}"),
        username: "viewer_emby",
        password: "CONFORMANCE_SENTINEL_PASS_EMBY_111",
        sentinels: vec!["CONFORMANCE_SENTINEL_PASS_EMBY_111", TOK],
        expected_auth_header: "X-Emby-Authorization",
        expect_fnos_secret: false,
        expected_library_id: "lib-movies",
        expected_item_id: "mov-cuvee-1",
        expected_title_substr: "沙丘",
        search_keyword: "沙丘",
        expected_min_media_sources: 1,
        expected_external_subtitle_count: 1,
        expected_subtitle_track_count: 1,
        forbidden_subtitle_indices: vec![],
        expected_play_session_id: Some("emby-ps-001"),
        expect_backdrop: true,
        media_upstream_hits: media_hits,
        subtitle_upstream_hits: sub_hits,
    };

    run_provider_conformance_contract(&spec).await;

    assert!(!verify_had_secret.load(Ordering::SeqCst));
    assert!(
        latest_fallback_hits.load(Ordering::SeqCst) >= 1,
        "Cuvee wrapped Items/Latest missing ratings must trigger fallback rating hydration"
    );
    let recorded = events.lock().unwrap().clone();
    assert_eq!(
        recorded,
        vec![
            (
                "start".to_string(),
                "mov-cuvee-1".to_string(),
                0,
                false,
                "emby-ps-001".to_string()
            ),
            (
                "stopped".to_string(),
                "mov-cuvee-1".to_string(),
                900_000_000,
                true,
                "emby-ps-001".to_string()
            ),
        ]
    );
}

#[tokio::test]
async fn provider_conformance_jellyfin12_golden_fixture() {
    const TOK: &str = "CONFORMANCE_SENTINEL_TOKEN_JF12_222";
    let fx = Arc::new(fixture_json(FIXTURE_JELLYFIN_12));
    let verify_had_secret = Arc::new(AtomicBool::new(false));
    let saw_query_api_key = Arc::new(AtomicBool::new(false));
    let media_hits = Arc::new(AtomicU32::new(0));
    let sub_hits = Arc::new(AtomicU32::new(0));
    let events: EmbyRecordedEvents = Arc::new(Mutex::new(Vec::new()));

    let fx_pub = fx.clone();
    let verify_flag = verify_had_secret.clone();
    let fx_auth = fx.clone();
    let fx_views = fx.clone();
    let fx_resume = fx.clone();
    let fx_fav = fx.clone();
    let fx_latest = fx.clone();
    let fx_items = fx.clone();
    let fx_detail = fx.clone();
    let fx_pb = fx.clone();
    let q_flag_items = saw_query_api_key.clone();
    let q_flag_detail = saw_query_api_key.clone();
    let media_hits_r = media_hits.clone();
    let sub_hits_r = sub_hits.clone();
    let ev_start = events.clone();
    let ev_stop = events.clone();

    let app = Router::new()
        .route(
            "/System/Info/Public",
            get(move |headers: HeaderMap, uri: Uri| {
                let fx = fx_pub.clone();
                let flag = verify_flag.clone();
                async move {
                    if format!("{headers:?} {uri}").contains("CONFORMANCE_SENTINEL_") {
                        flag.store(true, Ordering::SeqCst);
                    }
                    Json(fx["public_info"].clone())
                }
            }),
        )
        .route(
            "/Users/AuthenticateByName",
            post(move || {
                let fx = fx_auth.clone();
                async move { Json(fx["auth"].clone()) }
            }),
        )
        .route(
            "/Users/jf12-user-01/Views",
            get(move |headers: HeaderMap| {
                let fx = fx_views.clone();
                async move {
                    if !check_emby_headers(&headers, TOK, true) {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    Json(fx["views"].clone()).into_response()
                }
            }),
        )
        .route(
            "/Users/jf12-user-01/Items/Resume",
            get(move |headers: HeaderMap| {
                let fx = fx_resume.clone();
                async move {
                    if !check_emby_headers(&headers, TOK, true) {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    Json(fx["resume"].clone()).into_response()
                }
            }),
        )
        .route(
            "/Users/jf12-user-01/Items/Latest",
            get(move |headers: HeaderMap| {
                let fx = fx_latest.clone();
                async move {
                    if !check_emby_headers(&headers, TOK, true) {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    Json(fx["latest"].clone()).into_response()
                }
            }),
        )
        .route(
            "/Users/jf12-user-01/Items",
            get(move |headers: HeaderMap, uri: Uri| {
                let fx = fx_items.clone();
                let fx_f = fx_fav.clone();
                let qf = q_flag_items.clone();
                async move {
                    if !check_emby_headers(&headers, TOK, true) {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    let q = uri.query().unwrap_or_default();
                    if q.to_ascii_lowercase().contains("api_key=") {
                        qf.store(true, Ordering::SeqCst);
                    }
                    if q.contains("IsFavorite") {
                        return Json(fx_f["favorites"].clone()).into_response();
                    }
                    Json(fx["items"].clone()).into_response()
                }
            }),
        )
        .route(
            "/Users/jf12-user-01/Items/jf-mov-1",
            get(move |headers: HeaderMap, uri: Uri| {
                let fx = fx_detail.clone();
                let qf = q_flag_detail.clone();
                async move {
                    if !check_emby_headers(&headers, TOK, true) {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    if uri
                        .query()
                        .unwrap_or_default()
                        .to_ascii_lowercase()
                        .contains("api_key=")
                    {
                        qf.store(true, Ordering::SeqCst);
                    }
                    Json(fx["detail"].clone()).into_response()
                }
            }),
        )
        .route(
            "/Items/jf-mov-1/PlaybackInfo",
            post(move |headers: HeaderMap| {
                let fx = fx_pb.clone();
                async move {
                    if !check_emby_headers(&headers, TOK, true) {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    Json(fx["playback_info"].clone()).into_response()
                }
            }),
        )
        .route(
            "/Videos/jf-mov-1/stream.mkv",
            get(move |headers: HeaderMap, uri: Uri| {
                let h = media_hits_r.clone();
                async move {
                    if !check_emby_headers(&headers, TOK, true)
                        || uri
                            .query()
                            .unwrap_or_default()
                            .to_ascii_lowercase()
                            .contains("api_key=")
                    {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    h.fetch_add(1, Ordering::SeqCst);
                    (StatusCode::OK, MEDIA_PAYLOAD).into_response()
                }
            }),
        )
        .route(
            "/Videos/jf-mov-1/jf-src-1/Subtitles/2/Stream.srt",
            get(move |headers: HeaderMap, uri: Uri| {
                let h = sub_hits_r.clone();
                async move {
                    if !check_emby_headers(&headers, TOK, true)
                        || uri
                            .query()
                            .unwrap_or_default()
                            .to_ascii_lowercase()
                            .contains("api_key=")
                    {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    h.fetch_add(1, Ordering::SeqCst);
                    (StatusCode::OK, SUBTITLE_PAYLOAD).into_response()
                }
            }),
        )
        .route(
            "/Users/jf12-user-01/PlayedItems/jf-mov-1",
            post(|headers: HeaderMap| async move {
                if !check_emby_headers(&headers, TOK, true) {
                    return StatusCode::UNAUTHORIZED.into_response();
                }
                Json(serde_json::json!({ "Played": true })).into_response()
            }),
        )
        .route(
            "/Users/jf12-user-01/FavoriteItems/jf-mov-1",
            post(|headers: HeaderMap| async move {
                if !check_emby_headers(&headers, TOK, true) {
                    return StatusCode::UNAUTHORIZED.into_response();
                }
                Json(serde_json::json!({ "IsFavorite": true })).into_response()
            }),
        )
        .route(
            "/Sessions/Playing",
            post(move |headers: HeaderMap, Json(body): Json<Value>| {
                let ev = ev_start.clone();
                async move {
                    if !check_emby_headers(&headers, TOK, true) {
                        return StatusCode::UNAUTHORIZED;
                    }
                    ev.lock().unwrap().push((
                        "start".to_string(),
                        body["ItemId"].as_str().unwrap_or("").to_string(),
                        body["PositionTicks"].as_u64().unwrap_or(u64::MAX),
                        body["IsPaused"].as_bool().unwrap_or(true),
                        body["PlaySessionId"].as_str().unwrap_or("").to_string(),
                    ));
                    StatusCode::NO_CONTENT
                }
            }),
        )
        .route(
            "/Sessions/Playing/Stopped",
            post(move |headers: HeaderMap, Json(body): Json<Value>| {
                let ev = ev_stop.clone();
                async move {
                    if !check_emby_headers(&headers, TOK, true) {
                        return StatusCode::UNAUTHORIZED;
                    }
                    ev.lock().unwrap().push((
                        "stopped".to_string(),
                        body["ItemId"].as_str().unwrap_or("").to_string(),
                        body["PositionTicks"].as_u64().unwrap_or(u64::MAX),
                        body["IsPaused"].as_bool().unwrap_or(false),
                        body["PlaySessionId"].as_str().unwrap_or("").to_string(),
                    ));
                    StatusCode::NO_CONTENT
                }
            }),
        );

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });

    let spec = ConformanceSpec {
        label: "jellyfin12",
        kind: ServerKind::Jellyfin,
        base_url: format!("http://{addr}"),
        username: "viewer_jf",
        password: "CONFORMANCE_SENTINEL_PASS_JF12_222",
        sentinels: vec!["CONFORMANCE_SENTINEL_PASS_JF12_222", TOK],
        expected_auth_header: "Authorization",
        expect_fnos_secret: false,
        expected_library_id: "jf-lib-movies",
        expected_item_id: "jf-mov-1",
        expected_title_substr: "星际穿越",
        search_keyword: "星际",
        expected_min_media_sources: 1,
        expected_external_subtitle_count: 1,
        expected_subtitle_track_count: 1,
        forbidden_subtitle_indices: vec![],
        expected_play_session_id: Some("jf12-ps-001"),
        expect_backdrop: true,
        media_upstream_hits: media_hits,
        subtitle_upstream_hits: sub_hits,
    };

    run_provider_conformance_contract(&spec).await;

    assert!(!verify_had_secret.load(Ordering::SeqCst));
    assert!(
        !saw_query_api_key.load(Ordering::SeqCst),
        "Jellyfin 12 REST requests must never pass api_key in URL query"
    );
    let recorded = events.lock().unwrap().clone();
    assert_eq!(
        recorded,
        vec![
            (
                "start".to_string(),
                "jf-mov-1".to_string(),
                0,
                false,
                "jf12-ps-001".to_string()
            ),
            (
                "stopped".to_string(),
                "jf-mov-1".to_string(),
                900_000_000,
                true,
                "jf12-ps-001".to_string()
            ),
        ]
    );
}

#[tokio::test]
async fn provider_conformance_plex_golden_fixture() {
    const TOK: &str = "CONFORMANCE_SENTINEL_TOKEN_PLEX_333";
    let fx = Arc::new(fixture_json(FIXTURE_PLEX));
    let identity_had_token = Arc::new(AtomicBool::new(false));
    let media_hits = Arc::new(AtomicU32::new(0));
    let sub_hits = Arc::new(AtomicU32::new(0));
    let timeline_events: PlexRecordedTimelines = Arc::new(Mutex::new(Vec::new()));

    let fx_id = fx.clone();
    let id_flag = identity_had_token.clone();
    let fx_sec = fx.clone();
    let fx_cw = fx.clone();
    let fx_rec = fx.clone();
    let fx_all = fx.clone();
    let fx_meta = fx.clone();
    let fx_search = fx.clone();
    let media_hits_r = media_hits.clone();
    let sub_hits_r = sub_hits.clone();
    let tl_events = timeline_events.clone();

    let app = Router::new()
        .without_v07_checks()
        .route(
            "/identity",
            get(move |headers: HeaderMap, uri: Uri| {
                let fx = fx_id.clone();
                let flag = id_flag.clone();
                async move {
                    if headers.contains_key("x-plex-token")
                        || format!("{headers:?} {uri}").contains("CONFORMANCE_SENTINEL_")
                    {
                        flag.store(true, Ordering::SeqCst);
                    }
                    Json(fx["identity"].clone())
                }
            }),
        )
        .route(
            "/library/sections",
            get(move |headers: HeaderMap| {
                let fx = fx_sec.clone();
                async move {
                    if !check_plex_headers(&headers, TOK) {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    Json(fx["sections"].clone()).into_response()
                }
            }),
        )
        .route(
            "/hubs/continueWatching",
            get(move |headers: HeaderMap| {
                let fx = fx_cw.clone();
                async move {
                    if !check_plex_headers(&headers, TOK) {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    Json(fx["continue_watching"].clone()).into_response()
                }
            }),
        )
        .route(
            "/library/sections/1/recentlyAdded",
            get(move |headers: HeaderMap| {
                let fx = fx_rec.clone();
                async move {
                    if !check_plex_headers(&headers, TOK) {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    Json(fx["section_recent"].clone()).into_response()
                }
            }),
        )
        .route(
            "/library/sections/1/all",
            get(move |headers: HeaderMap| {
                let fx = fx_all.clone();
                async move {
                    if !check_plex_headers(&headers, TOK) {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    Json(fx["section_all"].clone()).into_response()
                }
            }),
        )
        .route(
            "/library/metadata/9100",
            get(move |headers: HeaderMap| {
                let fx = fx_meta.clone();
                async move {
                    if !check_plex_headers(&headers, TOK) {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    Json(fx["metadata"].clone()).into_response()
                }
            }),
        )
        .route(
            "/library/parts/801/part1.mkv",
            get(move |headers: HeaderMap, uri: Uri| {
                let h = media_hits_r.clone();
                async move {
                    if !check_plex_headers(&headers, TOK)
                        || uri
                            .query()
                            .unwrap_or_default()
                            .to_ascii_lowercase()
                            .contains("x-plex-token=")
                    {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    h.fetch_add(1, Ordering::SeqCst);
                    (StatusCode::OK, MEDIA_PAYLOAD).into_response()
                }
            }),
        )
        .route(
            "/library/streams/3",
            get(move |headers: HeaderMap, uri: Uri| {
                let h = sub_hits_r.clone();
                async move {
                    if !check_plex_headers(&headers, TOK)
                        || uri
                            .query()
                            .unwrap_or_default()
                            .to_ascii_lowercase()
                            .contains("x-plex-token=")
                    {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    h.fetch_add(1, Ordering::SeqCst);
                    (StatusCode::OK, SUBTITLE_PAYLOAD).into_response()
                }
            }),
        )
        .route(
            "/hubs/search",
            get(move |headers: HeaderMap| {
                let fx = fx_search.clone();
                async move {
                    if !check_plex_headers(&headers, TOK) {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    Json(fx["search"].clone()).into_response()
                }
            }),
        )
        .route(
            "/:/scrobble",
            get(|headers: HeaderMap| async move {
                if !check_plex_headers(&headers, TOK) {
                    return StatusCode::UNAUTHORIZED;
                }
                StatusCode::OK
            }),
        )
        .route(
            "/:/timeline",
            get(move |headers: HeaderMap, uri: Uri| {
                let ev = tl_events.clone();
                async move {
                    if !check_plex_headers(&headers, TOK) {
                        return StatusCode::UNAUTHORIZED;
                    }
                    let parsed =
                        Url::parse(&format!("http://localhost{uri}")).expect("valid timeline uri");
                    let mut rating_key = String::new();
                    let mut state = String::new();
                    let mut time = String::new();
                    let mut duration = String::new();
                    for (k, v) in parsed.query_pairs() {
                        match k.as_ref() {
                            "ratingKey" => rating_key = v.into_owned(),
                            "state" => state = v.into_owned(),
                            "time" => time = v.into_owned(),
                            "duration" => duration = v.into_owned(),
                            _ => {}
                        }
                    }
                    ev.lock().unwrap().push((rating_key, state, time, duration));
                    StatusCode::OK
                }
            }),
        );

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });

    let base_url = format!("http://{addr}");
    let spec = ConformanceSpec {
        label: "plex",
        kind: ServerKind::Plex,
        base_url: base_url.clone(),
        username: "viewer_plex",
        password: TOK,
        sentinels: vec![TOK],
        expected_auth_header: "X-Plex-Token",
        expect_fnos_secret: false,
        expected_library_id: "1",
        expected_item_id: "9100",
        expected_title_substr: "银翼杀手",
        search_keyword: "银翼",
        expected_min_media_sources: 2,
        expected_external_subtitle_count: 1,
        expected_subtitle_track_count: 1,
        forbidden_subtitle_indices: vec![],
        expected_play_session_id: None,
        expect_backdrop: false,
        media_upstream_hits: media_hits,
        subtitle_upstream_hits: sub_hits,
    };

    run_provider_conformance_contract(&spec).await;

    assert!(
        !identity_had_token.load(Ordering::SeqCst),
        "Plex /identity probe/verify must never transmit X-Plex-Token"
    );
    let recorded = timeline_events.lock().unwrap().clone();
    assert_eq!(
        recorded,
        vec![
            (
                "9100".to_string(),
                "playing".to_string(),
                "0".to_string(),
                "9840000".to_string()
            ),
            (
                "9100".to_string(),
                "stopped".to_string(),
                "90000".to_string(),
                "9840000".to_string()
            ),
        ]
    );

    // Verify Plex issues distinct random play_session_id values across consecutive resolve_playback calls.
    let dir = TempDirGuard::new("plex-session-id");
    let core = EmbyCore::new(dir.path_string(), test_device_info()).expect("init EmbyCore");
    core.add_and_login_server(ServerLoginInput {
        server_kind: ServerKind::Plex,
        server_url: base_url,
        username: "viewer_plex".to_string(),
        password: TOK.to_string(),
        display_name: None,
        proxy_url: None,
    })
    .await
    .unwrap();
    let p1 = core
        .resolve_playback("9100".to_string(), None)
        .await
        .unwrap();
    let p2 = core
        .resolve_playback("9100".to_string(), None)
        .await
        .unwrap();
    assert_ne!(
        p1.play_session_id, p2.play_session_id,
        "Plex resolve_playback must generate unique random play_session_id per session"
    );
    core.revoke_playback_relay(p1.client_session_id).await;
    core.revoke_playback_relay(p2.client_session_id).await;
}

#[tokio::test]
async fn provider_conformance_fnos_09_golden_fixture() {
    const TOK: &str = "CONFORMANCE_SENTINEL_TOKEN_FNOS_444";
    const SEC: &str = "CONFORMANCE_SENTINEL_SECRET_FNOS_444";
    let fx = Arc::new(fixture_json(FIXTURE_FNOS_09));
    let verify_had_secret = Arc::new(AtomicBool::new(false));
    let saw_exclude_grouped_video = Arc::new(AtomicBool::new(false));
    let media_hits = Arc::new(AtomicU32::new(0));
    let sub_hits = Arc::new(AtomicU32::new(0));
    let record_events: Arc<Mutex<Vec<(String, String, u64)>>> = Arc::new(Mutex::new(Vec::new()));

    let fx_ver = fx.clone();
    let verify_flag = verify_had_secret.clone();
    let fx_login = fx.clone();
    let fx_user = fx.clone();
    let fx_srv = fx.clone();
    let fx_libs = fx.clone();
    let fx_cw = fx.clone();
    let fx_fav = fx.clone();
    let fx_list = fx.clone();
    let fx_detail = fx.clone();
    let fx_play = fx.clone();
    let fx_streams = fx.clone();
    let fx_search = fx.clone();
    let egv_flag = saw_exclude_grouped_video.clone();
    let media_hits_r = media_hits.clone();
    let sub_hits_r = sub_hits.clone();
    let rec_ev = record_events.clone();

    let app = Router::new()
        .route(
            "/v/api/v1/sys/version",
            get(move |headers: HeaderMap, uri: Uri| {
                let fx = fx_ver.clone();
                let flag = verify_flag.clone();
                async move {
                    if format!("{headers:?} {uri}").contains("CONFORMANCE_SENTINEL_") {
                        flag.store(true, Ordering::SeqCst);
                    }
                    Json(fx["version"].clone())
                }
            }),
        )
        .route(
            "/v/api/v2/user/loginByPassword",
            post(move |headers: HeaderMap, body: String| {
                let fx = fx_login.clone();
                async move {
                    // Login request must still carry valid client version + authx signature over JSON body.
                    let ver_ok = headers
                        .get("x-trim-client-version")
                        .and_then(|v| v.to_str().ok())
                        == Some("640");
                    let authx = headers
                        .get("authx")
                        .and_then(|v| v.to_str().ok())
                        .unwrap_or("");
                    let mut nonce = None;
                    let mut ts = None;
                    for part in authx.split('&') {
                        if let Some((k, v)) = part.split_once('=') {
                            match k {
                                "nonce" => nonce = Some(v),
                                "timestamp" => ts = v.parse::<u64>().ok(),
                                _ => {}
                            }
                        }
                    }
                    let sig_ok = match (nonce, ts) {
                        (Some(n), Some(t)) => {
                            authx
                                == fnos_build_authx_header(
                                    "",
                                    "/v/api/v2/user/loginByPassword",
                                    &body,
                                    n,
                                    t,
                                )
                        }
                        _ => false,
                    };
                    if !(ver_ok && sig_ok) {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    Json(fx["login_v2"].clone()).into_response()
                }
            }),
        )
        .route(
            "/v/api/v1/user/info",
            get(move |headers: HeaderMap, uri: Uri| {
                let fx = fx_user.clone();
                async move {
                    let payload = fnos_query_payload(&uri);
                    if !verify_fnos_signed_headers(&headers, TOK, uri.path(), &payload) {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    Json(fx["user_info"].clone()).into_response()
                }
            }),
        )
        .route(
            "/v/api/v1/server/info",
            get(move |headers: HeaderMap, uri: Uri| {
                let fx = fx_srv.clone();
                async move {
                    let payload = fnos_query_payload(&uri);
                    if !verify_fnos_signed_headers(&headers, TOK, uri.path(), &payload) {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    Json(fx["server_info"].clone()).into_response()
                }
            }),
        )
        .route(
            "/v/api/v1/mediadb/list",
            get(move |headers: HeaderMap, uri: Uri| {
                let fx = fx_libs.clone();
                async move {
                    let payload = fnos_query_payload(&uri);
                    if !verify_fnos_signed_headers(&headers, TOK, uri.path(), &payload) {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    Json(fx["libraries"].clone()).into_response()
                }
            }),
        )
        .route(
            "/v/api/v1/play/list",
            get(move |headers: HeaderMap, uri: Uri| {
                let fx = fx_cw.clone();
                async move {
                    let payload = fnos_query_payload(&uri);
                    if !verify_fnos_signed_headers(&headers, TOK, uri.path(), &payload) {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    Json(fx["continue_watching"].clone()).into_response()
                }
            }),
        )
        .route(
            "/v/api/v1/favorite/list",
            get(move |headers: HeaderMap, uri: Uri| {
                let fx = fx_fav.clone();
                async move {
                    let payload = fnos_query_payload(&uri);
                    if !verify_fnos_signed_headers(&headers, TOK, uri.path(), &payload) {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    Json(fx["favorites"].clone()).into_response()
                }
            }),
        )
        .route(
            "/v/api/v1/item/list",
            post(move |headers: HeaderMap, uri: Uri, body: String| {
                let fx = fx_list.clone();
                let egv = egv_flag.clone();
                async move {
                    if !verify_fnos_signed_headers(&headers, TOK, uri.path(), &body) {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    let parsed: Value = serde_json::from_str(&body).unwrap_or_default();
                    if parsed.get("exclude_grouped_video").and_then(Value::as_i64) == Some(1) {
                        egv.store(true, Ordering::SeqCst);
                    }
                    Json(fx["item_list_with_leaked_episode"].clone()).into_response()
                }
            }),
        )
        .route(
            "/v/api/v1/item/fn-mov-09",
            get(move |headers: HeaderMap, uri: Uri| {
                let fx = fx_detail.clone();
                async move {
                    let payload = fnos_query_payload(&uri);
                    if !verify_fnos_signed_headers(&headers, TOK, uri.path(), &payload) {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    Json(fx["detail"].clone()).into_response()
                }
            }),
        )
        .route(
            "/v/api/v1/person/list/fn-mov-09",
            get(|headers: HeaderMap, uri: Uri| async move {
                let payload = fnos_query_payload(&uri);
                if !verify_fnos_signed_headers(&headers, TOK, uri.path(), &payload) {
                    return StatusCode::UNAUTHORIZED.into_response();
                }
                Json(serde_json::json!({ "code": 0, "data": [] })).into_response()
            }),
        )
        .route(
            "/v/api/v1/play/info",
            post(move |headers: HeaderMap, uri: Uri, body: String| {
                let fx = fx_play.clone();
                async move {
                    if !verify_fnos_signed_headers(&headers, TOK, uri.path(), &body) {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    Json(fx["play_info"].clone()).into_response()
                }
            }),
        )
        .route(
            "/v/api/v1/stream/list/fn-mov-09",
            get(move |headers: HeaderMap, uri: Uri| {
                let fx = fx_streams.clone();
                async move {
                    let payload = fnos_query_payload(&uri);
                    if !verify_fnos_signed_headers(&headers, TOK, uri.path(), &payload) {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    Json(fx["stream_list"].clone()).into_response()
                }
            }),
        )
        .route(
            "/v/api/v1/media/range/fn-mg-09",
            get(move |headers: HeaderMap, uri: Uri| {
                let h = media_hits_r.clone();
                async move {
                    let payload = fnos_query_payload(&uri);
                    if !verify_fnos_signed_headers(&headers, TOK, uri.path(), &payload) {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    h.fetch_add(1, Ordering::SeqCst);
                    (StatusCode::OK, MEDIA_PAYLOAD).into_response()
                }
            }),
        )
        .route(
            "/v/api/v1/subtitle/dl/fn-sub-09",
            get(move |headers: HeaderMap, uri: Uri| {
                let h = sub_hits_r.clone();
                async move {
                    let payload = fnos_query_payload(&uri);
                    if !verify_fnos_signed_headers(&headers, TOK, uri.path(), &payload) {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    h.fetch_add(1, Ordering::SeqCst);
                    (StatusCode::OK, SUBTITLE_PAYLOAD).into_response()
                }
            }),
        )
        .route(
            "/v/api/v1/search/list",
            get(move |headers: HeaderMap, uri: Uri| {
                let fx = fx_search.clone();
                async move {
                    let payload = fnos_query_payload(&uri);
                    if !verify_fnos_signed_headers(&headers, TOK, uri.path(), &payload) {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    Json(fx["search"].clone()).into_response()
                }
            }),
        )
        .route(
            "/v/api/v1/item/watched",
            post(|headers: HeaderMap, uri: Uri, body: String| async move {
                if !verify_fnos_signed_headers(&headers, TOK, uri.path(), &body) {
                    return StatusCode::UNAUTHORIZED.into_response();
                }
                Json(serde_json::json!({ "code": 0, "data": {} })).into_response()
            }),
        )
        .route(
            "/v/api/v1/item/favorite",
            put(|headers: HeaderMap, uri: Uri, body: String| async move {
                if !verify_fnos_signed_headers(&headers, TOK, uri.path(), &body) {
                    return StatusCode::UNAUTHORIZED.into_response();
                }
                Json(serde_json::json!({ "code": 0, "data": {} })).into_response()
            }),
        )
        .route(
            "/v/api/v1/play/record",
            post(move |headers: HeaderMap, uri: Uri, body: String| {
                let ev = rec_ev.clone();
                async move {
                    if !verify_fnos_signed_headers(&headers, TOK, uri.path(), &body) {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    let parsed: Value = serde_json::from_str(&body).unwrap_or_default();
                    ev.lock().unwrap().push((
                        parsed["item_guid"].as_str().unwrap_or("").to_string(),
                        parsed["media_guid"].as_str().unwrap_or("").to_string(),
                        parsed["ts"].as_u64().unwrap_or(u64::MAX),
                    ));
                    Json(serde_json::json!({ "code": 0, "data": {} })).into_response()
                }
            }),
        );

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });

    let base_url = format!("http://{addr}");
    let spec = ConformanceSpec {
        label: "fnos-09",
        kind: ServerKind::FnOs,
        base_url: base_url.clone(),
        username: "viewer_fnos",
        password: "CONFORMANCE_SENTINEL_PASS_FNOS_444",
        sentinels: vec!["CONFORMANCE_SENTINEL_PASS_FNOS_444", TOK, SEC],
        expected_auth_header: "Authorization",
        expect_fnos_secret: true,
        expected_library_id: "fn-lib-movies",
        expected_item_id: "fn-mov-09",
        expected_title_substr: "流浪地球",
        search_keyword: "流浪",
        expected_min_media_sources: 1,
        // Fixture has 1 valid external subtitle (index 2) + 1 malicious `?token=` external subtitle
        // (index 3); the malicious one MUST be dropped completely (neither external nor embedded).
        expected_external_subtitle_count: 1,
        expected_subtitle_track_count: 1,
        forbidden_subtitle_indices: vec![3],
        expected_play_session_id: None,
        expect_backdrop: false,
        media_upstream_hits: media_hits,
        subtitle_upstream_hits: sub_hits,
    };

    run_provider_conformance_contract(&spec).await;

    assert!(!verify_had_secret.load(Ordering::SeqCst));
    assert!(
        saw_exclude_grouped_video.load(Ordering::SeqCst),
        "fnOS /item/list must send exclude_grouped_video=1"
    );
    let recorded = record_events.lock().unwrap().clone();
    assert_eq!(
        recorded,
        vec![
            ("fn-mov-09".to_string(), "fn-mg-09".to_string(), 0),
            ("fn-mov-09".to_string(), "fn-mg-09".to_string(), 90),
        ]
    );

    // Explicitly verify leaked Episode in top-level library response is filtered out.
    let dir = TempDirGuard::new("fnos-filter");
    let core = EmbyCore::new(dir.path_string(), test_device_info()).expect("init EmbyCore");
    core.add_and_login_server(ServerLoginInput {
        server_kind: ServerKind::FnOs,
        server_url: base_url,
        username: "viewer_fnos".to_string(),
        password: "CONFORMANCE_SENTINEL_PASS_FNOS_444".to_string(),
        display_name: None,
        proxy_url: None,
    })
    .await
    .unwrap();
    let paged = core
        .get_library_items(LibraryQuery {
            parent_id: "fn-lib-movies".to_string(),
            start_index: 0,
            limit: 42,
            sort_by: None,
            sort_order: None,
            include_item_types: None,
            filters: None,
            min_year: None,
            max_year: None,
            genre: None,
        })
        .await
        .unwrap();
    assert!(
        paged.items.iter().all(|c| c.id != "fn-ep-leaked"),
        "fnOS top-level library listing must filter out leaked Episode items"
    );
}
