use emby_core::{
    redact_diagnostic_text, redact_diagnostic_url, validate_tv_proxy_url, DeviceInfo, EmbyCore,
    ServerKind, ServerLoginInput,
};

fn sample_device(name: &str) -> DeviceInfo {
    DeviceInfo {
        client_name: "Frama Apple".to_string(),
        device_name: name.to_string(),
        device_id: format!("dev-{name}"),
        app_version: "0.2.0".to_string(),
    }
}

const VALID_KEY_HEX: &str = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

#[tokio::test]
async fn apple_proxy_validation_and_redaction_exports_work() {
    let normalized = validate_tv_proxy_url("192.168.1.10:7890".to_string()).unwrap();
    assert_eq!(normalized, "http://192.168.1.10:7890");
    assert!(validate_tv_proxy_url("socks5://192.168.1.10:1080".to_string()).is_err());
    assert!(validate_tv_proxy_url("http://user:pass@192.168.1.10:7890".to_string()).is_err());

    let dirty_url =
        "https://alice:secret@cinema.home.example:8920/emby/Items/1/Images/Primary?maxWidth=360&api_key=tok_12345&X-Plex-Token=plex_999";
    let clean_url = redact_diagnostic_url(dirty_url.to_string());
    assert!(!clean_url.contains("secret"));
    assert!(!clean_url.contains("tok_12345"));
    assert!(!clean_url.contains("plex_999"));
    assert!(clean_url.contains("maxWidth=360"));

    let dirty_log = "failed GET http://192.168.1.20:18920/pair/abcdef0123456789 with token=my_secret_tok password=super_pw";
    let clean_log = redact_diagnostic_text(dirty_log.to_string());
    assert!(!clean_log.contains("abcdef0123456789"));
    assert!(!clean_log.contains("my_secret_tok"));
    assert!(!clean_log.contains("super_pw"));
}

#[tokio::test]
async fn apple_push_server_to_lan_tv_roundtrips_with_tv_lan_pairing() {
    let tv_dir = std::env::temp_dir().join(format!(
        "frama-tv-pair-{}",
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    let apple_dir = std::env::temp_dir().join(format!(
        "frama-apple-pair-{}",
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    std::fs::create_dir_all(&tv_dir).unwrap();
    std::fs::create_dir_all(&apple_dir).unwrap();

    let tv_core = EmbyCore::new_with_managed_credential_key(
        tv_dir.to_string_lossy().into_owned(),
        sample_device("LivingRoomTV"),
        VALID_KEY_HEX.to_string(),
        false,
        false,
    )
    .unwrap();

    let apple_core = EmbyCore::new_apple_with_managed_credential_key(
        apple_dir.to_string_lossy().into_owned(),
        sample_device("MacBookPro"),
        VALID_KEY_HEX.to_string(),
        false,
        false,
    )
    .unwrap();

    let session = tv_core
        .start_lan_pairing("127.0.0.1".to_string())
        .await
        .unwrap();

    apple_core
        .push_server_to_lan_tv(
            session.pair_url.clone(),
            ServerLoginInput {
                server_kind: ServerKind::Jellyfin,
                server_url: "https://media.studio.example:8096/".to_string(),
                username: "cinema_member".to_string(),
                password: "demo-password".to_string(),
                display_name: Some("海外片库 · Jellyfin".to_string()),
                proxy_url: Some("192.168.1.10:7890".to_string()),
            },
        )
        .await
        .unwrap();

    // Second push to the same one-time QR session must fail cleanly (409 Conflict).
    let duplicate = apple_core
        .push_server_to_lan_tv(
            session.pair_url.clone(),
            ServerLoginInput {
                server_kind: ServerKind::Emby,
                server_url: "https://cinema.home.example:8920".to_string(),
                username: "cinema_member".to_string(),
                password: "demo-password".to_string(),
                display_name: None,
                proxy_url: None,
            },
        )
        .await;
    assert!(duplicate.is_err());

    let received = tv_core
        .poll_lan_pairing_result(session.token.clone())
        .await
        .unwrap()
        .expect("TV should receive pushed server config");
    assert_eq!(received.server_kind, ServerKind::Jellyfin);
    assert_eq!(received.server_url, "https://media.studio.example:8096");
    assert_eq!(received.username, "cinema_member");
    assert_eq!(
        received.display_name.as_deref(),
        Some("海外片库 · Jellyfin")
    );
    assert_eq!(
        received.proxy_url.as_deref(),
        Some("http://192.168.1.10:7890")
    );

    tv_core.stop_lan_pairing().await.unwrap();
    let _ = std::fs::remove_dir_all(&tv_dir);
    let _ = std::fs::remove_dir_all(&apple_dir);
}

#[tokio::test]
async fn apple_push_server_to_lan_tv_blocks_public_ip_exfiltration() {
    let apple_dir = std::env::temp_dir().join(format!(
        "frama-apple-pubblock-{}",
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    std::fs::create_dir_all(&apple_dir).unwrap();

    let apple_core = EmbyCore::new_apple_with_managed_credential_key(
        apple_dir.to_string_lossy().into_owned(),
        sample_device("MacMini"),
        VALID_KEY_HEX.to_string(),
        false,
        false,
    )
    .unwrap();

    for malicious_url in [
        "http://8.8.8.8:18920/pair/abcdef0123456789",
        "http://93.184.216.34:18920/pair/abcdef0123456789",
        "http://[2606:2800:220:1:248:1893:25c8:1946]:18920/pair/abcdef0123456789",
    ] {
        let err = apple_core
            .push_server_to_lan_tv(
                malicious_url.to_string(),
                ServerLoginInput {
                    server_kind: ServerKind::Emby,
                    server_url: "https://cinema.home.example:8920".to_string(),
                    username: "alice".to_string(),
                    password: "do-not-exfiltrate".to_string(),
                    display_name: None,
                    proxy_url: None,
                },
            )
            .await
            .expect_err("public IP pairing target must be blocked before sending credentials");
        let msg = format!("{err:?}");
        assert!(
            !msg.contains("do-not-exfiltrate"),
            "error output must never leak password: {msg}"
        );
    }

    let _ = std::fs::remove_dir_all(&apple_dir);
}

#[tokio::test]
async fn apple_config_import_strips_tv_lan_proxies_automatically() {
    use axum::{routing::get, routing::post, Json, Router};
    use serde_json::json;
    use tokio::net::TcpListener;

    let app = Router::new()
        .route(
            "/System/Info/Public",
            get(|| async {
                Json(json!({
                    "Id": "srv-tv-1",
                    "ServerName": "Home Emby",
                    "Version": "4.8.10.0"
                }))
            }),
        )
        .route(
            "/Users/AuthenticateByName",
            post(|| async {
                Json(json!({
                    "User": { "Id": "u-1", "Name": "alice" },
                    "AccessToken": "tok-emby-demo",
                    "ServerId": "srv-tv-1"
                }))
            }),
        );
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move {
        let _ = axum::serve(listener, app).await;
    });
    let mock_url = format!("http://127.0.0.1:{}", addr.port());

    let tv_dir = std::env::temp_dir().join(format!(
        "frama-tv-mig-{}",
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    let apple_dir = std::env::temp_dir().join(format!(
        "frama-apple-mig-{}",
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    std::fs::create_dir_all(&tv_dir).unwrap();
    std::fs::create_dir_all(&apple_dir).unwrap();

    let tv_core = EmbyCore::new_with_managed_credential_key(
        tv_dir.to_string_lossy().into_owned(),
        sample_device("TV"),
        VALID_KEY_HEX.to_string(),
        false,
        false,
    )
    .unwrap();

    let srv = tv_core
        .add_and_login_server(ServerLoginInput {
            server_kind: ServerKind::Emby,
            server_url: mock_url.clone(),
            username: "alice".to_string(),
            password: "pw".to_string(),
            display_name: Some("Home Emby".to_string()),
            proxy_url: None,
        })
        .await
        .unwrap();
    // Attach a TV-only LAN proxy on TV before exporting
    tv_core
        .update_server_proxy(srv.id, Some("http://192.168.1.10:7890".to_string()))
        .await
        .unwrap();

    let bundle = tv_core
        .export_encrypted_config("pass-2026".to_string())
        .await
        .unwrap();

    let apple_core = EmbyCore::new_apple_with_managed_credential_key(
        apple_dir.to_string_lossy().into_owned(),
        sample_device("iPhone16Pro"),
        VALID_KEY_HEX.to_string(),
        false,
        false,
    )
    .unwrap();

    let report = apple_core
        .import_encrypted_config_for_apple(bundle, "pass-2026".to_string())
        .await
        .unwrap();
    assert_eq!(report.stripped_tv_proxy_count, 1);
    assert_eq!(report.pending_servers.len(), 1);
    assert_eq!(report.pending_servers[0].proxy_url, None);

    let _ = std::fs::remove_dir_all(&tv_dir);
    let _ = std::fs::remove_dir_all(&apple_dir);
}

#[tokio::test]
async fn apple_playback_resolves_official_rating_hls_loopback_relay_and_avplayer_mkv_guard() {
    use axum::{
        extract::Path,
        http::{HeaderMap, StatusCode},
        response::IntoResponse,
        routing::{get, post},
        Json, Router,
    };
    use serde_json::json;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::{TcpListener, TcpStream};

    async fn http_get_body(loopback_url: &str) -> (u16, String) {
        let parsed = url::Url::parse(loopback_url).unwrap();
        let port = parsed.port().unwrap();
        let path_and_q = match parsed.query() {
            Some(q) => format!("{}?{q}", parsed.path()),
            None => parsed.path().to_string(),
        };
        let mut stream = TcpStream::connect(("127.0.0.1", port)).await.unwrap();
        let req = format!(
            "GET {path_and_q} HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nConnection: close\r\n\r\n"
        );
        stream.write_all(req.as_bytes()).await.unwrap();
        let mut raw = Vec::new();
        stream.read_to_end(&mut raw).await.unwrap();
        let text = String::from_utf8_lossy(&raw).into_owned();
        let (head, body) = text.split_once("\r\n\r\n").unwrap_or((&text, ""));
        let code = head
            .lines()
            .next()
            .and_then(|l| l.split_whitespace().nth(1))
            .and_then(|c| c.parse::<u16>().ok())
            .unwrap_or(0);
        (code, body.to_string())
    }

    let app = Router::new()
        .route(
            "/System/Info/Public",
            get(|| async {
                Json(json!({
                    "Id": "srv-apple-pb",
                    "ServerName": "Apple Cinema Emby",
                    "Version": "4.8.10.0"
                }))
            }),
        )
        .route(
            "/Users/AuthenticateByName",
            post(|| async {
                Json(json!({
                    "User": { "Id": "u-1", "Name": "alice" },
                    "AccessToken": "tok-apple-hls-secret",
                    "ServerId": "srv-apple-pb"
                }))
            }),
        )
        .route(
            "/Users/u-1/Views",
            get(|| async {
                Json(json!({
                    "Items": [{ "Id": "lib-1", "Name": "电影", "Type": "CollectionFolder", "CollectionType": "movies" }],
                    "TotalRecordCount": 1
                }))
            }),
        )
        .route(
            "/Users/u-1/Items",
            get(|| async {
                Json(json!({
                    "Items": [
                        {
                            "Id": "mov-r",
                            "Name": "限制级大片",
                            "Type": "Movie",
                            "OfficialRating": "R",
                            "Genres": ["Thriller"]
                        },
                        {
                            "Id": "mov-g",
                            "Name": "冰雪奇旅",
                            "Type": "Movie",
                            "OfficialRating": "G",
                            "Genres": ["Animation", "Family"]
                        }
                    ],
                    "TotalRecordCount": 2
                }))
            }),
        )
        .route(
            "/Users/u-1/Items/{item_id}",
            get(|Path(item_id): Path<String>| async move {
                if item_id == "mov-mkv-no-hls" {
                    Json(json!({
                        "Id": "mov-mkv-no-hls",
                        "Name": "无转码 MKV 原盘",
                        "Type": "Movie",
                        "OfficialRating": "PG-13",
                        "Genres": ["Sci-Fi"],
                        "MediaSources": [{
                            "Id": "src-mkv-raw",
                            "Name": "4K REMUX",
                            "Container": "mkv",
                            "Bitrate": 65000000,
                            "SupportsDirectPlay": true,
                            "SupportsDirectStream": true,
                            "SupportsTranscoding": false,
                            "MediaStreams": [
                                { "Index": 0, "Type": "Video", "Codec": "hevc", "Width": 3840, "Height": 2160, "VideoRange": "HDR10" },
                                { "Index": 1, "Type": "Audio", "Codec": "truehd", "Channels": 8, "DisplayTitle": "TrueHD 7.1 Atmos", "IsDefault": true }
                            ]
                        }]
                    }))
                } else {
                    Json(json!({
                        "Id": item_id,
                        "Name": "极昼雪原 HLS",
                        "Type": "Movie",
                        "OfficialRating": "PG",
                        "Genres": ["Adventure"],
                        "MediaSources": [{
                            "Id": "src-mkv-hls",
                            "Name": "4K HDR MKV",
                            "Container": "mkv",
                            "Bitrate": 42000000,
                            "SupportsDirectPlay": true,
                            "SupportsDirectStream": true,
                            "SupportsTranscoding": true,
                            "TranscodingUrl": "/videos/mov-hls/master.m3u8?PlaySessionId=ps-hls&api_key=STRIP_ME",
                            "MediaStreams": [
                                { "Index": 0, "Type": "Video", "Codec": "hevc", "Width": 3840, "Height": 2160, "VideoRange": "HDR10" },
                                { "Index": 1, "Type": "Audio", "Codec": "eac3", "Channels": 6, "IsDefault": true }
                            ]
                        }]
                    }))
                }
            }),
        )
        .route(
            "/Items/{item_id}/PlaybackInfo",
            post(|Path(item_id): Path<String>, Json(body): Json<serde_json::Value>| async move {
                if item_id == "mov-mkv-no-hls" {
                    Json(json!({
                        "PlaySessionId": "ps-no-hls",
                        "MediaSources": [{
                            "Id": "src-mkv-raw",
                            "Name": "4K REMUX",
                            "Container": "mkv",
                            "Bitrate": 65000000,
                            "SupportsDirectPlay": true,
                            "SupportsDirectStream": true,
                            "SupportsTranscoding": false,
                            "MediaStreams": [
                                { "Index": 0, "Type": "Video", "Codec": "hevc", "Width": 3840, "Height": 2160, "VideoRange": "HDR10" },
                                { "Index": 1, "Type": "Audio", "Codec": "truehd", "Channels": 8, "DisplayTitle": "TrueHD 7.1 Atmos", "IsDefault": true }
                            ]
                        }]
                    }))
                } else {
                    let dp_containers = body["DeviceProfile"]["DirectPlayProfiles"][0]["Container"]
                        .as_str()
                        .unwrap_or("");
                    let supports_direct = dp_containers.contains("mkv");
                    Json(json!({
                        "PlaySessionId": "ps-hls-1",
                        "MediaSources": [{
                            "Id": "src-mkv-hls",
                            "Name": "4K HDR MKV",
                            "Container": "mkv",
                            "Bitrate": 42000000,
                            "SupportsDirectPlay": supports_direct,
                            "SupportsDirectStream": supports_direct,
                            "SupportsTranscoding": true,
                            "TranscodingUrl": "/videos/mov-hls/master.m3u8?PlaySessionId=ps-hls-1&api_key=STRIP_ME",
                            "MediaStreams": [
                                { "Index": 0, "Type": "Video", "Codec": "hevc", "Width": 3840, "Height": 2160, "VideoRange": "HDR10" },
                                { "Index": 1, "Type": "Audio", "Codec": "eac3", "Channels": 6, "IsDefault": true }
                            ]
                        }]
                    }))
                }
            }),
        )
        .route(
            "/videos/mov-hls/master.m3u8",
            get(|headers: HeaderMap| async move {
                if headers.get("x-emby-token").and_then(|v| v.to_str().ok())
                    != Some("tok-apple-hls-secret")
                {
                    return (StatusCode::UNAUTHORIZED, "missing token").into_response();
                }
                (
                    StatusCode::OK,
                    [("content-type", "application/vnd.apple.mpegurl")],
                    "#EXTM3U\n#EXTINF:6.0,\nseg0.ts\n#EXT-X-ENDLIST\n",
                )
                    .into_response()
            }),
        )
        .route(
            "/videos/mov-hls/seg0.ts",
            get(|headers: HeaderMap| async move {
                if headers.get("x-emby-token").and_then(|v| v.to_str().ok())
                    != Some("tok-apple-hls-secret")
                {
                    return (StatusCode::UNAUTHORIZED, "missing token").into_response();
                }
                (StatusCode::OK, "APPLE_HLS_TS_BYTES").into_response()
            }),
        );

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move {
        let _ = axum::serve(listener, app).await;
    });

    let apple_dir = std::env::temp_dir().join(format!(
        "frama-apple-hls-{}",
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    std::fs::create_dir_all(&apple_dir).unwrap();
    let core = EmbyCore::new_apple_with_managed_credential_key(
        apple_dir.to_string_lossy().into_owned(),
        sample_device("iPhone16Pro"),
        VALID_KEY_HEX.to_string(),
        false,
        false,
    )
    .unwrap();

    core.add_and_login_server(ServerLoginInput {
        server_kind: ServerKind::Emby,
        server_url: format!("http://127.0.0.1:{}", addr.port()),
        username: "alice".to_string(),
        password: "pw".to_string(),
        display_name: Some("Apple Emby".to_string()),
        proxy_url: None,
    })
    .await
    .unwrap();

    // 1. Verify official_rating, genres, video_codec, and audio_summary come through authentically.
    let paged = core
        .get_library_items(emby_core::LibraryQuery {
            parent_id: "lib-1".to_string(),
            start_index: 0,
            limit: 36,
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
    assert_eq!(paged.items.len(), 2);
    assert_eq!(paged.items[0].official_rating.as_deref(), Some("R"));
    assert_eq!(paged.items[0].genres, vec!["Thriller".to_string()]);
    assert_eq!(paged.items[1].official_rating.as_deref(), Some("G"));

    let detail = core
        .get_item_detail("mov-mkv-no-hls".to_string())
        .await
        .unwrap();
    assert_eq!(detail.official_rating.as_deref(), Some("PG-13"));
    assert_eq!(detail.media_sources[0].video_codec.as_deref(), Some("HEVC"));
    assert_eq!(
        detail.media_sources[0].audio_summary.as_deref(),
        Some("TRUEHD 7.1 Atmos")
    );

    // 2. iOS AVPlayer mode (`require_avplayer_compatible = true`) on MKV with HLS transcoding negotiates
    //    rewritten loopback `.m3u8` URL requiring ZERO auth headers from AVPlayer!
    let ios_plan = core
        .resolve_apple_playback("mov-hls".to_string(), None, Some(8_000_000), true)
        .await
        .unwrap();
    let relay_m3u8 = ios_plan
        .relay_stream_url
        .as_deref()
        .expect("Apple playback must always attach loopback relay URL");
    assert!(relay_m3u8.ends_with("/playlist.m3u8"));

    let (code_m3u8, playlist_body) = http_get_body(relay_m3u8).await;
    assert_eq!(code_m3u8, 200);
    let seg_loopback = playlist_body
        .lines()
        .find(|l| l.starts_with("http://127.0.0.1:"))
        .expect("segment in .m3u8 must be rewritten to loopback relay");
    assert!(
        !seg_loopback.contains("?u="),
        "Rewritten HLS segment URL must use opaque server-registered handle (zero ?u= exposure): {seg_loopback}"
    );
    let (code_seg, seg_body) = http_get_body(seg_loopback).await;
    assert_eq!(code_seg, 200);
    assert!(seg_body.contains("APPLE_HLS_TS_BYTES"));
    core.revoke_playback_relay(ios_plan.client_session_id).await;

    // 3. Cellular bitrate cap MUST reject un-transcoded 65 Mbps source instead of silently streaming original!
    let cellular_exceeded_err = core
        .resolve_apple_playback("mov-mkv-no-hls".to_string(), None, Some(3_000_000), false)
        .await
        .expect_err("Cellular 3 Mbps cap must block un-transcoded 65 Mbps source");
    assert!(matches!(
        cellular_exceeded_err,
        emby_core::CoreError::UnsupportedMedia { .. }
    ));

    // 4. Concurrent offline download grants MUST NOT invalidate each other or active playback (`resolve_seq: None`),
    //    and MUST reject mismatched `expected_server_id`!
    let dl_plan_1 = core
        .resolve_apple_offline_download("mov-mkv-no-hls".to_string(), None, false, None)
        .await
        .unwrap();
    let dl_plan_2 = core
        .resolve_apple_offline_download(
            "mov-hls".to_string(),
            None,
            false,
            Some(dl_plan_1.server_id.clone()),
        )
        .await
        .unwrap();
    assert!(dl_plan_1.relay_stream_url.is_some());
    assert!(dl_plan_2.relay_stream_url.is_some());
    let wrong_srv_err = core
        .resolve_apple_offline_download(
            "mov-hls".to_string(),
            None,
            false,
            Some("srv-nonexistent-other".to_string()),
        )
        .await
        .expect_err("Offline download with wrong server ID must fail closed");
    assert!(matches!(
        wrong_srv_err,
        emby_core::CoreError::InvalidInput { .. }
    ));

    // Offline cached playback progress must persist into offline replay queue for active profile server,
    // and refuse cross-profile/unknown server IDs.
    let queued_ok = core
        .record_offline_cached_playback_progress(
            dl_plan_1.server_id.clone(),
            "mov-mkv-no-hls".to_string(),
            dl_plan_1.media_source_id.clone(),
            360_000,
            Some(7_200_000),
            true,
            None,
        )
        .await
        .unwrap();
    assert!(queued_ok);
    assert!(core.get_offline_queue_count().await.unwrap() >= 1);
    let queued_wrong = core
        .record_offline_cached_playback_progress(
            "srv-foreign-profile".to_string(),
            "mov-mkv-no-hls".to_string(),
            "ms-1".to_string(),
            120_000,
            None,
            true,
            None,
        )
        .await
        .unwrap();
    assert!(!queued_wrong);

    core.revoke_playback_relay(dl_plan_1.client_session_id)
        .await;
    core.revoke_playback_relay(dl_plan_2.client_session_id)
        .await;

    // 5. Artwork SSRF defense: cross-origin IPv4-mapped IPv6 loopback `[::ffff:127.0.0.1]` and link-local MUST fail closed!
    let ssrf_err = core
        .fetch_artwork_bytes(
            "http://[::ffff:169.254.169.254]/latest/meta-data".to_string(),
            360,
            None,
        )
        .await
        .expect_err("IPv4-mapped IPv6 link-local SSRF must be blocked");
    assert!(matches!(
        ssrf_err,
        emby_core::CoreError::InvalidInput { .. } | emby_core::CoreError::Network { .. }
    ));

    // 6. iOS AVPlayer mode on MKV without server HLS fails cleanly with actionable UnsupportedMedia,
    //    while macOS MPV mode (`require_avplayer_compatible = false`) resolves direct loopback relay!
    let ios_no_hls_err = core
        .resolve_apple_playback("mov-mkv-no-hls".to_string(), None, None, true)
        .await
        .expect_err("iOS AVPlayer mode must reject raw MKV when server disables HLS");
    assert!(matches!(
        ios_no_hls_err,
        emby_core::CoreError::UnsupportedMedia { .. }
    ));

    let mac_plan = core
        .resolve_apple_playback("mov-mkv-no-hls".to_string(), None, None, false)
        .await
        .unwrap();
    assert!(mac_plan
        .relay_stream_url
        .as_deref()
        .is_some_and(|u| u.starts_with("http://127.0.0.1:")));
    core.revoke_playback_relay(mac_plan.client_session_id).await;

    let _ = std::fs::remove_dir_all(&apple_dir);
}
