use std::time::UNIX_EPOCH;

use crate::backends::RemoteProgressSnapshot;
use crate::mappers::*;
use crate::playback::should_skip_stale_offline_event;
use crate::*;
use emby_api::{DeviceHeaderInfo, EmbyClient, MediaItemDto};
use emby_store::EmbyStore;
use url::Url;

use axum::{
    http::StatusCode,
    routing::{get, post},
    Json, Router,
};
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use tokio::net::TcpListener;

#[tokio::test]
async fn full_login_home_detail_playback_and_offline_flush_flow() {
    let fail_progress = Arc::new(AtomicBool::new(true));
    let stopped_hits = Arc::new(AtomicU32::new(0));
    let fail_progress_route = fail_progress.clone();
    let fail_stopped_route = fail_progress.clone();
    let stopped_hits_route = stopped_hits.clone();

    let app = Router::new()
        .route(
            "/System/Info/Public",
            get(|| async {
                Json(serde_json::json!({
                    "Id": "srv-mock",
                    "ServerName": "Media Mock",
                    "Version": "4.8.10"
                }))
            }),
        )
        .route(
            "/Users/AuthenticateByName",
            post(|| async {
                Json(serde_json::json!({
                    "User": { "Id": "u-1", "Name": "tvuser" },
                    "AccessToken": "tok-123456",
                    "ServerId": "srv-mock"
                }))
            }),
        )
        .route(
            "/Users/u-1/Views",
            get(|| async {
                Json(serde_json::json!({
                    "Items": [
                        { "Id": "v-1", "Name": "4K 电影", "Type": "CollectionFolder", "CollectionType": "movies" }
                    ],
                    "TotalRecordCount": 1
                }))
            }),
        )
        .route(
            "/Users/u-1/Items/Resume",
            get(|| async {
                Json(serde_json::json!({
                    "Items": [
                        {
                            "Id": "m-1",
                            "Name": "Dune: Part Two",
                            "Type": "Movie",
                            "ProductionYear": 2024,
                            "RunTimeTicks": 99600000000u64,
                            "UserData": { "PlaybackPositionTicks": 1200000000u64, "PlayedPercentage": 42.5, "Played": false }
                        }
                    ],
                    "TotalRecordCount": 1
                }))
            }),
        )
        .route(
            "/Users/u-1/Items/Latest",
            get(|| async {
                Json(serde_json::json!([
                    { "Id": "m-2", "Name": "Interstellar", "Type": "Movie", "ProductionYear": 2014 }
                ]))
            }),
        )
        .route(
            "/Users/u-1/Items",
            get(|| async {
                Json(serde_json::json!({
                    "Items": [
                        { "Id": "m-1", "Name": "Dune: Part Two", "Type": "Movie", "ProductionYear": 2024 }
                    ],
                    "TotalRecordCount": 1
                }))
            }),
        )
        .route(
            "/Users/u-1/Items/m-1",
            get(|| async {
                Json(serde_json::json!({
                    "Id": "m-1",
                    "Name": "Dune: Part Two",
                    "Type": "Movie",
                    "Overview": "Epic sci-fi.",
                    "ProductionYear": 2024,
                    "Genres": ["Sci-Fi"],
                    "RunTimeTicks": 99600000000u64,
                    "UserData": { "PlaybackPositionTicks": 1200000000u64, "PlayedPercentage": 12.0, "Played": false },
                    "MediaSources": [{
                        "Id": "src-4k",
                        "Name": "4K DV REMUX",
                        "Container": "mkv",
                        "Bitrate": 60000000,
                        "SupportsDirectPlay": true,
                        "MediaStreams": [
                            { "Index": 0, "Type": "Video", "Codec": "hevc", "Width": 3840, "Height": 2160, "VideoRange": "DOVI" }
                        ]
                    }]
                }))
            }),
        )
        .route(
            "/Items/m-1/PlaybackInfo",
            post(|| async {
                Json(serde_json::json!({
                    "PlaySessionId": "ps-live-1",
                    "MediaSources": [
                        {
                            "Id": "src-transcode-only",
                            "Name": "Unsupported Only",
                            "SupportsDirectPlay": false,
                            "SupportsDirectStream": false,
                            "MediaStreams": []
                        },
                        {
                            "Id": "src-4k",
                            "Name": "4K DV REMUX",
                            "Container": "mkv",
                            "Bitrate": 60000000,
                            "RunTimeTicks": 99600000000u64,
                            "SupportsDirectPlay": true,
                            "MediaStreams": [
                                { "Index": 0, "Type": "Video", "Codec": "hevc", "Width": 3840, "Height": 2160, "VideoRange": "DOVI" },
                                { "Index": 1, "Type": "Audio", "Codec": "truehd", "Language": "eng", "Channels": 8, "IsDefault": true },
                                { "Index": 2, "Type": "Subtitle", "Codec": "srt", "Language": "chi", "DisplayTitle": "简体中文", "IsExternal": true }
                            ]
                        }
                    ]
                }))
            }),
        )
        .route("/Sessions/Playing", post(|| async { StatusCode::NO_CONTENT }))
        .route(
            "/Sessions/Playing/Progress",
            post(move || {
                let flag = fail_progress_route.clone();
                async move {
                    if flag.load(Ordering::SeqCst) {
                        StatusCode::SERVICE_UNAVAILABLE
                    } else {
                        StatusCode::NO_CONTENT
                    }
                }
            }),
        )
        .route(
            "/Sessions/Playing/Stopped",
            post(move || {
                let hits = stopped_hits_route.clone();
                let flag = fail_stopped_route.clone();
                async move {
                    if flag.load(Ordering::SeqCst) {
                        StatusCode::SERVICE_UNAVAILABLE
                    } else {
                        hits.fetch_add(1, Ordering::SeqCst);
                        StatusCode::NO_CONTENT
                    }
                }
            }),
        );

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move {
        axum::serve(listener, app).await.unwrap();
    });

    let tmp = std::env::temp_dir().join(format!("frama-core-test-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&tmp);
    let core = EmbyCore::new(
        tmp.to_string_lossy().into_owned(),
        DeviceInfo {
            client_name: "Frama".into(),
            device_name: "Sony 75X9500H".into(),
            device_id: "sony-test-1".into(),
            app_version: core_version(),
        },
    )
    .unwrap();

    let profile = core
        .add_and_login_server(ServerLoginInput {
            server_kind: ServerKind::Emby,
            server_url: format!("http://{addr}"),
            username: "tvuser".into(),
            password: "pw".into(),
            display_name: None,
            proxy_url: None,
        })
        .await
        .unwrap();
    assert_eq!(profile.name, "Media Mock");
    assert_eq!(profile.server_kind, ServerKind::Emby);

    let auth_ctx = core.get_active_server_auth_context().await.unwrap();
    assert_eq!(auth_ctx.origin_host, "127.0.0.1");
    assert_eq!(auth_ctx.auth_header_name, "X-Emby-Authorization");
    assert!(auth_ctx
        .authorization_header
        .contains("Token=\"tok-123456\""));
    assert_eq!(
        auth_ctx.secondary_header_name.as_deref(),
        Some("X-Emby-Token")
    );

    let home = core.get_home_data().await.unwrap();
    assert_eq!(home.resume_items[0].resume_position_ms, 120_000);

    let paged = core
        .get_library_items(LibraryQuery {
            parent_id: "v-1".into(),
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
    assert_eq!(paged.total_count, 1);

    let detail = core.get_item_detail("m-1".into()).await.unwrap();
    assert_eq!(detail.media_sources.len(), 1);
    assert_eq!(detail.resume_position_ms, 120_000);

    // Requesting a non-direct-playable source explicitly returns UnsupportedMedia.
    let unsupported = core
        .resolve_playback("m-1".into(), Some("src-transcode-only".into()))
        .await
        .unwrap_err();
    assert!(matches!(unsupported, CoreError::UnsupportedMedia { .. }));

    // Default resolution skips unsupported source and selects direct-playable 4K DV source.
    let plan = core.resolve_playback("m-1".into(), None).await.unwrap();
    assert_eq!(plan.media_source_id, "src-4k");
    assert_eq!(plan.play_session_id, "ps-live-1");
    assert_eq!(
        plan.video_badge.as_deref(),
        Some("4K · DOVI · HEVC · 60.0 Mbps")
    );
    assert_eq!(plan.preferred_subtitle_language.as_deref(), Some("chi"));
    assert_eq!(plan.external_subtitles.len(), 1);
    assert_eq!(plan.external_subtitles[0].mime_type, "application/x-subrip");

    // Start succeeds (204), Progress fails (503) -> QueuedOffline, duplicate Stopped ignored.
    let start_res = core
        .report_playback_event(PlaybackEventInput {
            client_session_id: Some(plan.client_session_id.clone()),
            server_id: Some(plan.server_id.clone()),
            item_id: "m-1".into(),
            media_source_id: "src-4k".into(),
            play_session_id: "ps-live-1".into(),
            kind: PlaybackEventKind::Start,
            position_ms: 120_000,
            is_paused: false,
        })
        .await
        .unwrap();
    assert_eq!(start_res, PlaybackReportResult::Sent);

    let paused_res = core
        .report_playback_event(PlaybackEventInput {
            client_session_id: Some(plan.client_session_id.clone()),
            server_id: Some(plan.server_id.clone()),
            item_id: "m-1".into(),
            media_source_id: "src-4k".into(),
            play_session_id: "ps-live-1".into(),
            kind: PlaybackEventKind::Paused,
            position_ms: 180_000,
            is_paused: true,
        })
        .await
        .unwrap();
    assert_eq!(paused_res, PlaybackReportResult::QueuedOffline);

    let stopped_res = core
        .report_playback_event(PlaybackEventInput {
            client_session_id: Some(plan.client_session_id.clone()),
            server_id: Some(plan.server_id.clone()),
            item_id: "m-1".into(),
            media_source_id: "src-4k".into(),
            play_session_id: "ps-live-1".into(),
            kind: PlaybackEventKind::Stopped,
            position_ms: 185_000,
            is_paused: true,
        })
        .await
        .unwrap();
    assert_eq!(stopped_res, PlaybackReportResult::QueuedOffline);

    let dup_stopped = core
        .report_playback_event(PlaybackEventInput {
            client_session_id: Some(plan.client_session_id.clone()),
            server_id: Some(plan.server_id.clone()),
            item_id: "m-1".into(),
            media_source_id: "src-4k".into(),
            play_session_id: "ps-live-1".into(),
            kind: PlaybackEventKind::Stopped,
            position_ms: 185_000,
            is_paused: true,
        })
        .await
        .unwrap();
    assert_eq!(dup_stopped, PlaybackReportResult::IgnoredDuplicate);

    // Network recovers: flush sends the coalesced Stopped event once and clears the queue.
    fail_progress.store(false, Ordering::SeqCst);
    let flush = core.flush_offline_playback_events().await.unwrap();
    assert_eq!(flush.sent_count, 1);
    assert_eq!(flush.remaining_count, 0);
    assert!(!flush.auth_failed);
    assert_eq!(stopped_hits.load(Ordering::SeqCst), 1);

    let _ = std::fs::remove_dir_all(&tmp);
}

#[test]
fn resolves_rating_and_year_with_critic_and_premiere_fallbacks() {
    let base = Url::parse("https://emby.example.com/").unwrap();
    let dto_fallback = MediaItemDto {
        id: "m-fallback".into(),
        name: "Fallback Movie".into(),
        item_type: "Movie".into(),
        production_year: None,
        premiere_date: Some("2024-06-15T00:00:00.0000000Z".into()),
        community_rating: None,
        critic_rating: Some(86.0),
        ..Default::default()
    };
    let card = map_media_card(ServerKind::Emby, &base, dto_fallback);
    assert_eq!(card.year, Some(2024));
    assert!((card.rating.unwrap() - 8.6).abs() < 0.01);

    let dto_primary = MediaItemDto {
        id: "m-primary".into(),
        name: "Primary Movie".into(),
        item_type: "Movie".into(),
        production_year: Some(2022),
        premiere_date: Some("2021-01-01T00:00:00Z".into()),
        community_rating: Some(9.1),
        critic_rating: Some(72.0),
        ..Default::default()
    };
    let card_primary = map_media_card(ServerKind::Emby, &base, dto_primary);
    assert_eq!(card_primary.year, Some(2022));
    assert!((card_primary.rating.unwrap() - 9.1).abs() < 0.01);
}

#[tokio::test]
async fn search_preferences_offline_count_and_cross_season_next_episode_work() {
    let app = Router::new()
        .route(
            "/System/Info/Public",
            get(|| async {
                Json(serde_json::json!({
                    "Id": "srv-m3",
                    "ServerName": "M3 Mock",
                    "Version": "4.8.10"
                }))
            }),
        )
        .route(
            "/Users/AuthenticateByName",
            post(|| async {
                Json(serde_json::json!({
                    "User": { "Id": "u-1", "Name": "tvuser" },
                    "AccessToken": "tok-m3",
                    "ServerId": "srv-m3"
                }))
            }),
        )
        .route(
            "/Users/u-1/Items",
            get(|| async {
                Json(serde_json::json!({
                    "Items": [
                        { "Id": "s-1", "Name": "三体", "Type": "Series", "ProductionYear": 2023, "CommunityRating": 8.7 }
                    ],
                    "TotalRecordCount": 1
                }))
            }),
        )
        .route(
            "/Users/u-1/Items/ep-1-2",
            get(|| async {
                Json(serde_json::json!({
                    "Id": "ep-1-2",
                    "Name": "第二集",
                    "Type": "Episode",
                    "SeriesId": "s-1",
                    "SeasonId": "sea-1",
                    "ParentIndexNumber": 1,
                    "IndexNumber": 2
                }))
            }),
        )
        .route(
            "/Users/u-1/Items/ep-2-1",
            get(|| async {
                Json(serde_json::json!({
                    "Id": "ep-2-1",
                    "Name": "新季首集",
                    "Type": "Episode",
                    "SeriesId": "s-1",
                    "SeasonId": "sea-2",
                    "ParentIndexNumber": 2,
                    "IndexNumber": 1
                }))
            }),
        )
        .route(
            "/Users/u-1/Items/mov-1",
            get(|| async {
                Json(serde_json::json!({
                    "Id": "mov-1",
                    "Name": "电影",
                    "Type": "Movie"
                }))
            }),
        )
        .route(
            "/Shows/s-1/Seasons",
            get(|| async {
                Json(serde_json::json!({
                    "Items": [
                        { "Id": "sea-0", "Name": "特别篇", "Type": "Season", "IndexNumber": 0 },
                        { "Id": "sea-1", "Name": "第 1 季", "Type": "Season", "IndexNumber": 1 },
                        { "Id": "sea-2", "Name": "第 2 季", "Type": "Season", "IndexNumber": 2 }
                    ],
                    "TotalRecordCount": 3
                }))
            }),
        )
        .route(
            "/Shows/s-1/Episodes",
            get(|axum::extract::RawQuery(q): axum::extract::RawQuery| async move {
                let query = q.unwrap_or_default();
                if query.contains("SeasonId=sea-1") {
                    Json(serde_json::json!({
                        "Items": [
                            { "Id": "ep-1-1", "Name": "第一集", "Type": "Episode", "ParentIndexNumber": 1, "IndexNumber": 1 },
                            { "Id": "ep-1-2", "Name": "第二集", "Type": "Episode", "ParentIndexNumber": 1, "IndexNumber": 2 }
                        ],
                        "TotalRecordCount": 2
                    }))
                } else {
                    Json(serde_json::json!({
                        "Items": [
                            { "Id": "ep-2-1", "Name": "新季首集", "Type": "Episode", "ParentIndexNumber": 2, "IndexNumber": 1 }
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

    let tmp = std::env::temp_dir().join(format!("frama-core-m3-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&tmp);
    let core = EmbyCore::new(
        tmp.to_string_lossy().into_owned(),
        DeviceInfo {
            client_name: "Frama".into(),
            device_name: "TCL 85T7K".into(),
            device_id: "tcl-m3-test".into(),
            app_version: core_version(),
        },
    )
    .unwrap();

    // Preferences default + persistence + invalid fallback.
    let default_prefs = core.get_app_preferences().await.unwrap();
    assert_eq!(default_prefs.default_buffer_preset, "standard");
    assert!(default_prefs.auto_play_next_episode);
    assert!(default_prefs.enable_ass_libass);
    assert!(default_prefs.enable_local_media_relay);
    assert!(!default_prefs.enable_auto_frame_rate);

    let saved = core
        .save_app_preferences(AppPreferences {
            default_buffer_preset: "high_bitrate".into(),
            auto_play_next_episode: false,
            auto_skip_intro: true,
            subtitle_scale: 1.25,
            subtitle_bottom_padding: 0.11,
            subtitle_style_preset: "shadow_box".into(),
            enable_ass_libass: false,
            enable_local_media_relay: false,
            enable_auto_frame_rate: true,
            update_source_url: Some("http://192.168.1.10:18899/update.json".into()),
            auto_check_update: false,
        })
        .await
        .unwrap();
    assert_eq!(saved.default_buffer_preset, "high_bitrate");
    assert!(!saved.auto_play_next_episode);
    assert!(saved.auto_skip_intro);
    assert!((saved.subtitle_scale - 1.25).abs() < 0.01);
    assert_eq!(saved.subtitle_style_preset, "shadow_box");
    assert!(!saved.enable_ass_libass);
    assert!(!saved.enable_local_media_relay);
    assert!(saved.enable_auto_frame_rate);
    assert_eq!(
        saved.update_source_url.as_deref(),
        Some("http://192.168.1.10:18899/update.json")
    );

    let normalized = core
        .save_app_preferences(AppPreferences {
            default_buffer_preset: "unknown_mode".into(),
            auto_play_next_episode: true,
            auto_skip_intro: false,
            subtitle_scale: 9.0,
            subtitle_bottom_padding: 0.9,
            subtitle_style_preset: "bad_style".into(),
            enable_ass_libass: true,
            enable_local_media_relay: true,
            enable_auto_frame_rate: false,
            update_source_url: Some("   ".into()),
            auto_check_update: true,
        })
        .await
        .unwrap();
    assert_eq!(normalized.default_buffer_preset, "standard");
    assert!((normalized.subtitle_scale - 1.8).abs() < 0.01);
    assert_eq!(normalized.subtitle_style_preset, "outline");
    assert!(normalized.enable_ass_libass);
    assert!(normalized.enable_local_media_relay);
    assert!(!normalized.enable_auto_frame_rate);
    assert!(normalized.update_source_url.is_none());
    assert_eq!(core.get_offline_queue_count().await.unwrap(), 0);

    core.add_and_login_server(ServerLoginInput {
        server_kind: ServerKind::Emby,
        server_url: format!("http://{addr}"),
        username: "tvuser".into(),
        password: "pw".into(),
        display_name: None,
        proxy_url: None,
    })
    .await
    .unwrap();

    // Search returns rated results and ignores blank input.
    assert!(core
        .search_items("   ".into(), 20, None)
        .await
        .unwrap()
        .is_empty());
    let results = core.search_items("三体".into(), 20, None).await.unwrap();
    assert_eq!(results.len(), 1);
    assert_eq!(results[0].year, Some(2023));
    assert!((results[0].rating.unwrap() - 8.7).abs() < 0.01);

    // Season finale ep-1-2 rolls over cleanly to Season 2 Episode 1 (skipping Season 0 specials).
    let ctx_s1_end = core
        .get_episode_playback_context("ep-1-2".into())
        .await
        .unwrap();
    assert_eq!(ctx_s1_end.season_episodes.len(), 2);
    assert_eq!(
        ctx_s1_end.next_episode.as_ref().map(|e| e.id.as_str()),
        Some("ep-2-1")
    );

    // Series finale returns None for next_episode.
    let ctx_finale = core
        .get_episode_playback_context("ep-2-1".into())
        .await
        .unwrap();
    assert!(ctx_finale.next_episode.is_none());

    // Movie returns empty context.
    let ctx_movie = core
        .get_episode_playback_context("mov-1".into())
        .await
        .unwrap();
    assert!(ctx_movie.season_episodes.is_empty());
    assert!(ctx_movie.next_episode.is_none());

    let _ = std::fs::remove_dir_all(&tmp);
}

#[tokio::test]
async fn v1_1_favorites_played_people_endpoints_probe_and_update_check() {
    use axum::routing::delete;
    let fav_toggled = Arc::new(AtomicBool::new(false));
    let played_toggled = Arc::new(AtomicBool::new(false));
    let fav_r = fav_toggled.clone();
    let played_r = played_toggled.clone();

    let primary_app = Router::new()
        .route(
            "/System/Info/Public",
            get(|| async {
                Json(serde_json::json!({
                    "Id": "srv-v11",
                    "ServerName": "V1.1 Mock",
                    "Version": "4.8.10"
                }))
            }),
        )
        .route(
            "/Users/AuthenticateByName",
            post(|| async {
                Json(serde_json::json!({
                    "User": { "Id": "u-1", "Name": "viewer" },
                    "AccessToken": "tok-v11",
                    "ServerId": "srv-v11"
                }))
            }),
        )
        .route(
            "/Users/u-1/FavoriteItems/m-1",
            post(move || {
                let f = fav_r.clone();
                async move {
                    f.store(true, Ordering::SeqCst);
                    StatusCode::OK
                }
            }),
        )
        .route(
            "/Users/u-1/PlayedItems/m-1",
            delete(move || {
                let p = played_r.clone();
                async move {
                    p.store(true, Ordering::SeqCst);
                    StatusCode::NO_CONTENT
                }
            }),
        )
        .route(
            "/Users/u-1/Items",
            get(|| async {
                Json(serde_json::json!({
                    "Items": [
                        { "Id": "m-actor", "Name": "沙丘 2", "Type": "Movie", "ProductionYear": 2024, "CommunityRating": 8.6 }
                    ],
                    "TotalRecordCount": 1
                }))
            }),
        )
        .route(
            "/github/latest",
            get({
                let port_holder = Arc::new(Mutex::new(0u16));
                let _ = port_holder;
                || async {
                    Json(serde_json::json!({
                        "tag_name": "v1.1.0",
                        "html_url": "https://github.com/Luis-suarez/frama/releases/tag/v1.1.0",
                        "body": "支持跳过片头、字幕样式与多线路测速",
                        "assets": [
                            {
                                "name": "frama-v1.1.0-arm64-v8a-release.apk",
                                "browser_download_url": "https://github.com/Luis-suarez/frama/releases/download/v1.1.0/frama-v1.1.0-arm64-v8a-release.apk",
                                "size": 12345678
                            },
                            {
                                "name": "frama-v1.1.0-armeabi-v7a-release.apk",
                                "browser_download_url": "https://github.com/Luis-suarez/frama/releases/download/v1.1.0/frama-v1.1.0-armeabi-v7a-release.apk",
                                "size": 11223344
                            }
                        ]
                    }))
                }
            }),
        )
        .route(
            "/lan/update.json",
            get(|| async {
                Json(serde_json::json!({
                    "version": "1.2.0",
                    "apk_url": "/frama-1.2.0.apk",
                    "sha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                    "size_bytes": 15120409,
                    "notes": "局域网高速直推更新"
                }))
            }),
        );

    let wrong_server_app = Router::new().route(
        "/System/Info/Public",
        get(|| async {
            Json(serde_json::json!({
                "Id": "srv-DIFFERENT",
                "ServerName": "Wrong Server",
                "Version": "4.8.10"
            }))
        }),
    );

    let l1 = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr1 = l1.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(l1, primary_app).await.unwrap() });

    let l2 = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr2 = l2.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(l2, wrong_server_app).await.unwrap() });

    let tmp = std::env::temp_dir().join(format!("frama-core-v11-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&tmp);
    let core = EmbyCore::new(
        tmp.to_string_lossy().into_owned(),
        DeviceInfo {
            client_name: "Frama".into(),
            device_name: "TCL 85T7K".into(),
            device_id: "tcl-v11".into(),
            app_version: "1.0.0-rc1".into(),
        },
    )
    .unwrap();

    let profile = core
        .add_and_login_server(ServerLoginInput {
            server_kind: ServerKind::Emby,
            server_url: format!("http://{addr1}"),
            username: "viewer".into(),
            password: "pw".into(),
            display_name: None,
            proxy_url: None,
        })
        .await
        .unwrap();

    core.set_item_favorite("m-1".into(), true).await.unwrap();
    core.set_item_played("m-1".into(), false).await.unwrap();
    assert!(fav_toggled.load(Ordering::SeqCst));
    assert!(played_toggled.load(Ordering::SeqCst));

    let actor_works = core
        .get_person_items("p-1".into(), Some("演员甲".into()), 20)
        .await
        .unwrap();
    assert_eq!(actor_works.len(), 1);
    assert_eq!(actor_works[0].id, "m-actor");

    // Multi-route endpoints: matching primary succeeds, mismatched server_id is rejected.
    let eps = core
        .add_server_endpoint(
            profile.id.clone(),
            "错误服线路".into(),
            format!("http://{addr2}"),
        )
        .await
        .unwrap();
    assert_eq!(eps.len(), 2);

    let probed = core
        .probe_server_endpoints(profile.id.clone())
        .await
        .unwrap();
    assert_eq!(probed.len(), 2);
    assert!(probed[0].reachable);
    assert!(probed[0].server_id_matched);
    assert!(!probed[1].reachable);
    assert!(!probed[1].server_id_matched);

    // GitHub Release check parses newer version & selects matching ABI asset with optional mirror.
    let gh_url = Url::parse(&format!("http://{addr1}/github/latest")).unwrap();
    let update = core
        .check_app_update_from_url(
            "1.0.0-rc1",
            "armeabi-v7a",
            &gh_url,
            Some("https://mirror.example.com"),
            "GitHub 镜像加速",
        )
        .await
        .unwrap();
    assert!(update.has_update);
    assert_eq!(update.latest_version, "v1.1.0");
    assert_eq!(
        update.apk_download_url.as_deref(),
        Some("https://mirror.example.com/https://github.com/Luis-suarez/frama/releases/download/v1.1.0/frama-v1.1.0-armeabi-v7a-release.apk")
    );
    assert_eq!(update.apk_size_bytes, Some(11223344));
    assert_eq!(update.source_label, "GitHub 镜像加速");

    // Custom LAN OTA manifest parses relative apk_url + sha256 + size_bytes via public API.
    let lan_update = core
        .check_app_update(
            "1.0.1".into(),
            "armeabi-v7a".into(),
            Some(format!("http://{addr1}/lan/update.json")),
        )
        .await
        .unwrap();
    assert!(lan_update.has_update);
    assert_eq!(lan_update.latest_version, "1.2.0");
    assert_eq!(
        lan_update.apk_download_url.as_deref(),
        Some(format!("http://{addr1}/frama-1.2.0.apk").as_str())
    );
    assert_eq!(
        lan_update.apk_sha256.as_deref(),
        Some("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef")
    );
    assert_eq!(lan_update.apk_size_bytes, Some(15120409));
    assert_eq!(lan_update.source_label, "局域网 / 自定义源");

    let _ = std::fs::remove_dir_all(&tmp);
}

#[tokio::test]
async fn stale_server_cache_after_playback_exit_never_regresses_resume_position() {
    use std::sync::atomic::AtomicU64;

    // Simulate a real-world public Emby/Cuvee server whose read cache lags behind Stopped reports
    // (still serving stale 60s ticks for several seconds after playback exits at 420s).
    let server_ticks = Arc::new(AtomicU64::new(600_000_000)); // 60s stale
    let server_ticks_resume = server_ticks.clone();
    let server_ticks_detail = server_ticks.clone();
    let server_ticks_ep = server_ticks.clone();

    let app = Router::new()
        .route(
            "/System/Info/Public",
            get(|| async {
                Json(serde_json::json!({
                    "Id": "srv-stale",
                    "ServerName": "Stale Cache Emby",
                    "Version": "4.8.10"
                }))
            }),
        )
        .route(
            "/Users/AuthenticateByName",
            post(|| async {
                Json(serde_json::json!({
                    "User": { "Id": "u-1", "Name": "viewer" },
                    "AccessToken": "tok-stale",
                    "ServerId": "srv-stale"
                }))
            }),
        )
        .route(
            "/Users/u-1/Views",
            get(|| async {
                Json(serde_json::json!({
                    "Items": [
                        { "Id": "v-1", "Name": "剧集", "Type": "CollectionFolder", "CollectionType": "tvshows" }
                    ],
                    "TotalRecordCount": 1
                }))
            }),
        )
        .route(
            "/Users/u-1/Items/Resume",
            get(move || {
                let ticks = server_ticks_resume.load(Ordering::SeqCst);
                async move {
                    Json(serde_json::json!({
                        "Items": [{
                            "Id": "ep-9",
                            "Name": "第九集",
                            "SeriesName": "诛仙",
                            "Type": "Episode",
                            "RunTimeTicks": 12_000_000_000u64,
                            "UserData": {
                                "PlaybackPositionTicks": ticks,
                                "PlayedPercentage": (ticks as f64 / 12_000_000_000.0) * 100.0,
                                "Played": false
                            }
                        }],
                        "TotalRecordCount": 1
                    }))
                }
            }),
        )
        .route(
            "/Users/u-1/Items",
            get(|| async { Json(serde_json::json!({ "Items": [], "TotalRecordCount": 0 })) }),
        )
        .route(
            "/Users/u-1/Items/Latest",
            get(|| async { Json(serde_json::json!([])) }),
        )
        .route(
            "/Users/u-1/Items/ep-9",
            get(move || {
                let ticks = server_ticks_detail.load(Ordering::SeqCst);
                async move {
                    Json(serde_json::json!({
                        "Id": "ep-9",
                        "Name": "第九集",
                        "SeriesName": "诛仙",
                        "SeriesId": "s-zx",
                        "SeasonId": "sea-1",
                        "Type": "Episode",
                        "RunTimeTicks": 12_000_000_000u64,
                        "UserData": {
                            "PlaybackPositionTicks": ticks,
                            "PlayedPercentage": (ticks as f64 / 12_000_000_000.0) * 100.0,
                            "Played": false
                        },
                        "MediaSources": [{
                            "Id": "src-1",
                            "Name": "1080p",
                            "Container": "mkv",
                            "RunTimeTicks": 12_000_000_000u64,
                            "SupportsDirectPlay": true,
                            "MediaStreams": []
                        }]
                    }))
                }
            }),
        )
        .route(
            "/Shows/s-zx/Episodes",
            get(move || {
                let ticks = server_ticks_ep.load(Ordering::SeqCst);
                async move {
                    Json(serde_json::json!({
                        "Items": [{
                            "Id": "ep-9",
                            "Name": "第九集",
                            "Type": "Episode",
                            "ParentIndexNumber": 1,
                            "IndexNumber": 9,
                            "RunTimeTicks": 12_000_000_000u64,
                            "UserData": {
                                "PlaybackPositionTicks": ticks,
                                "PlayedPercentage": (ticks as f64 / 12_000_000_000.0) * 100.0,
                                "Played": false
                            }
                        }],
                        "TotalRecordCount": 1
                    }))
                }
            }),
        )
        .route(
            "/Items/ep-9/PlaybackInfo",
            post(|| async {
                Json(serde_json::json!({
                    "PlaySessionId": "ps-stale-1",
                    "MediaSources": [{
                        "Id": "src-1",
                        "Name": "1080p",
                        "Container": "mkv",
                        "RunTimeTicks": 12_000_000_000u64,
                        "SupportsDirectPlay": true,
                        "MediaStreams": []
                    }]
                }))
            }),
        )
        .route("/Sessions/Playing", post(|| async { StatusCode::NO_CONTENT }))
        .route(
            "/Sessions/Playing/Stopped",
            post(|| async { StatusCode::NO_CONTENT }),
        )
        .route(
            "/Users/u-1/PlayedItems/ep-9",
            post(|| async { StatusCode::NO_CONTENT }),
        );

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });

    let tmp = std::env::temp_dir().join(format!("frama-core-stale-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&tmp);
    let core = EmbyCore::new(
        tmp.to_string_lossy().into_owned(),
        DeviceInfo {
            client_name: "Frama".into(),
            device_name: "TCL 85T7K".into(),
            device_id: "tcl-stale-test".into(),
            app_version: core_version(),
        },
    )
    .unwrap();

    let srv = core
        .add_and_login_server(ServerLoginInput {
            server_kind: ServerKind::Emby,
            server_url: format!("http://{addr}"),
            username: "viewer".into(),
            password: "pw".into(),
            display_name: None,
            proxy_url: None,
        })
        .await
        .unwrap();

    // User watches from 60s to 420s (7:00) and exits.
    let sess_1 = core
        .sessions
        .register_session("default", &srv.id, "ep-9", "src-1", "ps-stale-1");
    core.report_playback_event(PlaybackEventInput {
        client_session_id: Some(sess_1),
        server_id: Some(srv.id.clone()),
        item_id: "ep-9".into(),
        media_source_id: "src-1".into(),
        play_session_id: "ps-stale-1".into(),
        kind: PlaybackEventKind::Stopped,
        position_ms: 420_000,
        is_paused: true,
    })
    .await
    .unwrap();

    // Even though Emby read API still returns stale 60s, Detail / Home / Episodes / ResolvePlayback
    // MUST immediately reflect the fresh 420s exit timestamp and never regress to 60s!
    let detail = core.get_item_detail("ep-9".into()).await.unwrap();
    assert_eq!(detail.resume_position_ms, 420_000);

    let home = core.get_home_data().await.unwrap();
    assert_eq!(home.resume_items[0].resume_position_ms, 420_000);

    let eps = core
        .get_episodes("s-zx".into(), "sea-1".into())
        .await
        .unwrap();
    assert_eq!(eps[0].resume_position_ms, 420_000);

    let plan = core.resolve_playback("ep-9".into(), None).await.unwrap();
    assert_eq!(plan.resume_position_ms, 420_000);

    // Once Emby catches up to ~420s (and later advances to 600s on another device),
    // local override self-heals and server becomes authoritative again.
    server_ticks.store(4_200_000_000, Ordering::SeqCst);
    let synced = core.get_item_detail("ep-9".into()).await.unwrap();
    assert_eq!(synced.resume_position_ms, 420_000);

    server_ticks.store(6_000_000_000, Ordering::SeqCst);
    let from_other_device = core.get_item_detail("ep-9".into()).await.unwrap();
    assert_eq!(from_other_device.resume_position_ms, 600_000);

    // Marking an item played clears any stale local progress override.
    let sess_2 = core
        .sessions
        .register_session("default", &srv.id, "ep-9", "src-1", "ps-stale-2");
    core.report_playback_event(PlaybackEventInput {
        client_session_id: Some(sess_2),
        server_id: Some(srv.id.clone()),
        item_id: "ep-9".into(),
        media_source_id: "src-1".into(),
        play_session_id: "ps-stale-2".into(),
        kind: PlaybackEventKind::Stopped,
        position_ms: 500_000,
        is_paused: true,
    })
    .await
    .unwrap();
    core.set_item_played("ep-9".into(), true).await.unwrap();
    server_ticks.store(0, Ordering::SeqCst);
    let after_played = core.get_item_detail("ep-9".into()).await.unwrap();
    assert_eq!(after_played.resume_position_ms, 0);

    // Edge case: short playback (e.g. 3.1s) when server still returns 0 ticks MUST NOT be
    // misclassified as "caught up" within tolerance!
    let sess_3 = core
        .sessions
        .register_session("default", &srv.id, "ep-9", "src-1", "ps-stale-3");
    core.report_playback_event(PlaybackEventInput {
        client_session_id: Some(sess_3),
        server_id: Some(srv.id.clone()),
        item_id: "ep-9".into(),
        media_source_id: "src-1".into(),
        play_session_id: "ps-stale-3".into(),
        kind: PlaybackEventKind::Stopped,
        position_ms: 3_100,
        is_paused: true,
    })
    .await
    .unwrap();
    let short_resume = core.get_item_detail("ep-9".into()).await.unwrap();
    assert_eq!(short_resume.resume_position_ms, 3_100);

    let _ = std::fs::remove_dir_all(&tmp);
}

#[tokio::test]
async fn multi_backend_jellyfin_plex_and_fnos_end_to_end_flow() {
    let plex_timeline_hits = Arc::new(AtomicU32::new(0));
    let plex_timeline_hits_r = plex_timeline_hits.clone();
    let fnos_record_hits = Arc::new(AtomicU32::new(0));
    let fnos_record_hits_r = fnos_record_hits.clone();

    // 1. Mock Jellyfin 10.9 server (MediaBrowser Authorization compatible).
    let jellyfin_app = Router::new()
        .route(
            "/System/Info/Public",
            get(|| async {
                Json(serde_json::json!({
                    "Id": "jf-srv-1",
                    "ServerName": "Home Jellyfin",
                    "Version": "10.9.11"
                }))
            }),
        )
        .route(
            "/Users/AuthenticateByName",
            post(|| async {
                Json(serde_json::json!({
                    "User": { "Id": "jf-u1", "Name": "jfuser" },
                    "AccessToken": "jf-token-secret",
                    "ServerId": "jf-srv-1"
                }))
            }),
        )
        .route(
            "/Users/jf-u1/Views",
            get(|| async {
                Json(serde_json::json!({
                    "Items": [{ "Id": "jf-lib-1", "Name": "Jellyfin 电影", "Type": "CollectionFolder", "CollectionType": "movies" }],
                    "TotalRecordCount": 1
                }))
            }),
        )
        .route(
            "/Users/jf-u1/Items/Resume",
            get(|| async { Json(serde_json::json!({ "Items": [], "TotalRecordCount": 0 })) }),
        )
        .route(
            "/Users/jf-u1/Items",
            get(|| async { Json(serde_json::json!({ "Items": [], "TotalRecordCount": 0 })) }),
        )
        .route(
            "/Users/jf-u1/Items/Latest",
            get(|| async {
                Json(serde_json::json!([
                    { "Id": "jf-m1", "Name": "奥本海默", "Type": "Movie", "ProductionYear": 2023, "CommunityRating": 8.8 }
                ]))
            }),
        );

    // 2. Mock Plex Media Server.
    let plex_app = Router::new()
        .without_v07_checks()
        .route(
            "/",
            get(|| async {
                Json(serde_json::json!({
                    "MediaContainer": {
                        "machineIdentifier": "plex-machine-01",
                        "friendlyName": "LivingRoom Plex",
                        "version": "1.41.0"
                    }
                }))
            }),
        )
        .route(
            "/identity",
            get(|| async {
                Json(serde_json::json!({
                    "MediaContainer": {
                        "machineIdentifier": "plex-machine-01",
                        "friendlyName": "LivingRoom Plex",
                        "version": "1.41.0"
                    }
                }))
            }),
        )
        .route(
            "/library/sections",
            get(|| async {
                Json(serde_json::json!({
                    "MediaContainer": {
                        "Directory": [{ "key": "1", "title": "Plex 4K 电影", "type": "movie", "thumb": "/library/sections/1/thumb" }]
                    }
                }))
            }),
        )
        .route(
            "/hubs/continueWatching",
            get(|| async { Json(serde_json::json!({ "MediaContainer": { "Metadata": [] } })) }),
        )
        .route(
            "/library/sections/1/recentlyAdded",
            get(|| async {
                Json(serde_json::json!({
                    "MediaContainer": {
                        "Metadata": [{
                            "ratingKey": "9001",
                            "title": "银翼杀手 2049",
                            "type": "movie",
                            "year": 2017,
                            "audienceRating": 8.5,
                            "thumb": "/library/metadata/9001/thumb/1",
                            "duration": 9840000
                        }]
                    }
                }))
            }),
        )
        .route(
            "/library/sections/1/all",
            get(|| async {
                Json(serde_json::json!({
                    "MediaContainer": {
                        "totalSize": 1,
                        "Metadata": [{
                            "ratingKey": "9001",
                            "title": "银翼杀手 2049",
                            "type": "movie",
                            "year": 2017,
                            "audienceRating": 8.5,
                            "thumb": "/library/metadata/9001/thumb/1",
                            "duration": 9840000
                        }]
                    }
                }))
            }),
        )
        .route(
            "/library/metadata/9001",
            get(|| async {
                Json(serde_json::json!({
                    "MediaContainer": {
                        "Metadata": [{
                            "ratingKey": "9001",
                            "title": "银翼杀手 2049",
                            "type": "movie",
                            "year": 2017,
                            "audienceRating": 8.5,
                            "thumb": "/library/metadata/9001/thumb/1",
                            "duration": 9840000,
                            "Media": [{
                                "id": 77,
                                "container": "mkv",
                                "bitrate": 45000,
                                "videoResolution": "4k",
                                "videoCodec": "hevc",
                                "Part": [{
                                    "id": 88,
                                    "key": "/library/parts/88/file.mkv",
                                    "size": 32000000000u64,
                                    "Stream": [
                                        { "id": 1, "streamType": 1, "codec": "hevc", "width": 3840, "height": 2160 },
                                        { "id": 2, "streamType": 2, "codec": "truehd", "languageCode": "eng", "channels": 8, "selected": true }
                                    ]
                                }]
                            }]
                        }]
                    }
                }))
            }),
        )
        .route(
            "/:/timeline",
            get(move |axum::extract::RawQuery(q): axum::extract::RawQuery| {
                let hits = plex_timeline_hits_r.clone();
                async move {
                    let query = q.unwrap_or_default();
                    assert!(
                        query.contains("duration=9840000"),
                        "Plex timeline report must carry resolved duration_ms, got: {query}"
                    );
                    hits.fetch_add(1, Ordering::SeqCst);
                    StatusCode::OK
                }
            }),
        );

    // 3. Mock 飞牛影视 (fnOS / trim.media).
    let fnos_app = Router::new()
        .route(
            "/v/api/v1/sys/version",
            get(|| async {
                Json(serde_json::json!({
                    "code": 0,
                    "data": { "machine_id": "fnos-box-01", "server_name": "客厅飞牛 NAS", "version": "0.8.40" }
                }))
            }),
        )
        .route(
            "/v/api/v2/user/loginByPassword",
            post(|| async {
                Json(serde_json::json!({
                    "code": 0,
                    "data": { "token": "fnos-tok-xyz", "user_guid": "fn-u1", "username": "admin", "secret": "fn-sec-123" }
                }))
            }),
        )
        .route(
            "/v/api/v1/mediadb/list",
            get(|| async {
                Json(serde_json::json!({
                    "code": 0,
                    "data": [{ "guid": "fn-lib-1", "name": "飞牛电影库", "category": "movie", "poster": "/img/lib1.jpg" }]
                }))
            }),
        )
        .route(
            "/v/api/v1/play/list",
            get(|| async { Json(serde_json::json!({ "code": 0, "data": [] })) }),
        )
        .route(
            "/v/api/v1/item/list",
            post(|| async {
                Json(serde_json::json!({
                    "code": 0,
                    "data": {
                        "total": 1,
                        "list": [{
                            "guid": "fn-item-1",
                            "title": "流浪地球 2",
                            "type": "Movie",
                            "release_date": "2023-01-22",
                            "vote_average": 8.3,
                            "poster": "/img/we2.jpg",
                            "duration": 10380
                        }]
                    }
                }))
            }),
        )
        .route(
            "/v/api/v1/item/fn-item-1",
            get(|| async {
                Json(serde_json::json!({
                    "code": 0,
                    "data": {
                        "guid": "fn-item-1",
                        "title": "流浪地球 2",
                        "type": "Movie",
                        "release_date": "2023-01-22",
                        "vote_average": 8.3,
                        "poster": "/img/we2.jpg",
                        "duration": 10380
                    }
                }))
            }),
        )
        .route(
            "/v/api/v1/play/info",
            post(|| async {
                Json(serde_json::json!({
                    "code": 0,
                    "data": {
                        "media_guid": "fn-media-1",
                        "play_link": "/v/api/v1/media/range/fn-media-1",
                        "duration": 10380,
                        "video_streams": [{ "index": 0, "codec_name": "hevc", "width": 3840, "height": 2160, "color_range_type": "HDR10" }],
                        "audio_streams": [{ "index": 1, "codec_name": "eac3", "language": "chi", "channels": 6, "is_default": true }],
                        "subtitle_streams": [],
                        "files": [{ "guid": "fn-media-1", "name": "WanderingEarth2.4K.mkv", "size": 24000000000u64 }]
                    }
                }))
            }),
        )
        .route(
            "/v/api/v1/play/record",
            post(move || {
                let hits = fnos_record_hits_r.clone();
                async move {
                    hits.fetch_add(1, Ordering::SeqCst);
                    Json(serde_json::json!({ "code": 0, "data": {} }))
                }
            }),
        );

    let l_jf = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr_jf = l_jf.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(l_jf, jellyfin_app).await.unwrap() });

    let l_px = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr_px = l_px.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(l_px, plex_app).await.unwrap() });

    let l_fn = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr_fn = l_fn.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(l_fn, fnos_app).await.unwrap() });

    let tmp = std::env::temp_dir().join(format!("frama-multi-srv-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&tmp);
    let core = EmbyCore::new(
        tmp.to_string_lossy().into_owned(),
        DeviceInfo {
            client_name: "Frama".into(),
            device_name: "Sony 75X9500H".into(),
            device_id: "sony-multi-test".into(),
            app_version: core_version(),
        },
    )
    .unwrap();

    // A. Jellyfin flow
    let jf_pub = core
        .verify_server(format!("http://{addr_jf}"), ServerKind::Jellyfin, None)
        .await
        .unwrap();
    assert_eq!(jf_pub.server_kind, ServerKind::Jellyfin);
    let jf_prof = core
        .add_and_login_server(ServerLoginInput {
            server_kind: ServerKind::Jellyfin,
            server_url: format!("http://{addr_jf}"),
            username: "jfuser".into(),
            password: "pw".into(),
            display_name: None,
            proxy_url: None,
        })
        .await
        .unwrap();
    assert_eq!(jf_prof.server_kind, ServerKind::Jellyfin);
    let jf_home = core.get_home_data().await.unwrap();
    assert_eq!(jf_home.latest_sections[0].items[0].title, "奥本海默");

    // B. Plex flow
    let px_prof = core
        .add_and_login_server(ServerLoginInput {
            server_kind: ServerKind::Plex,
            server_url: format!("http://{addr_px}"),
            username: "plex_owner".into(),
            password: "plex-secret-token".into(),
            display_name: None,
            proxy_url: None,
        })
        .await
        .unwrap();
    assert_eq!(px_prof.server_kind, ServerKind::Plex);
    let px_auth = core.get_active_server_auth_context().await.unwrap();
    assert_eq!(px_auth.auth_header_name, "X-Plex-Token");
    assert_eq!(px_auth.authorization_header, "plex-secret-token");
    let px_home = core.get_home_data().await.unwrap();
    assert_eq!(px_home.latest_sections[0].items[0].title, "银翼杀手 2049");
    assert!(px_home.latest_sections[0].items[0]
        .poster_url
        .as_deref()
        .unwrap()
        .contains("/photo/:/transcode"));
    let px_plan = core.resolve_playback("9001".into(), None).await.unwrap();
    assert!(px_plan.stream_url.contains("/library/parts/88/file.mkv"));
    assert!(!px_plan.stream_url.contains("plex-secret-token"));
    let px_stop_1 = core
        .report_playback_event(PlaybackEventInput {
            client_session_id: Some(px_plan.client_session_id.clone()),
            server_id: Some(px_plan.server_id.clone()),
            item_id: "9001".into(),
            media_source_id: px_plan.media_source_id,
            play_session_id: px_plan.play_session_id.clone(),
            kind: PlaybackEventKind::Stopped,
            position_ms: 95_000,
            is_paused: true,
        })
        .await
        .unwrap();
    assert_eq!(px_stop_1, PlaybackReportResult::Sent);

    // Second playback / resume of the same Plex item MUST allocate a fresh play_session_id and report cleanly!
    let px_plan_2 = core.resolve_playback("9001".into(), None).await.unwrap();
    assert_ne!(px_plan.play_session_id, px_plan_2.play_session_id);
    assert_ne!(px_plan.client_session_id, px_plan_2.client_session_id);
    let px_stop_2 = core
        .report_playback_event(PlaybackEventInput {
            client_session_id: Some(px_plan_2.client_session_id.clone()),
            server_id: Some(px_plan_2.server_id.clone()),
            item_id: "9001".into(),
            media_source_id: px_plan_2.media_source_id,
            play_session_id: px_plan_2.play_session_id,
            kind: PlaybackEventKind::Stopped,
            position_ms: 190_000,
            is_paused: true,
        })
        .await
        .unwrap();
    assert_eq!(px_stop_2, PlaybackReportResult::Sent);
    assert_eq!(plex_timeline_hits.load(Ordering::SeqCst), 2);

    // C. 飞牛影视 (fnOS) flow
    let fn_prof = core
        .add_and_login_server(ServerLoginInput {
            server_kind: ServerKind::FnOs,
            server_url: format!("http://{addr_fn}"),
            username: "admin".into(),
            password: "secret".into(),
            display_name: None,
            proxy_url: None,
        })
        .await
        .unwrap();
    assert_eq!(fn_prof.server_kind, ServerKind::FnOs);
    let fn_auth = core.get_active_server_auth_context().await.unwrap();
    assert_eq!(fn_auth.auth_header_name, "Authorization");
    assert_eq!(fn_auth.authorization_header, "fnos-tok-xyz");
    assert_eq!(fn_auth.fnos_signing_secret.as_deref(), Some("fn-sec-123"));
    let fn_home = core.get_home_data().await.unwrap();
    assert_eq!(fn_home.latest_sections[0].items[0].title, "流浪地球 2");
    assert!(fn_home.latest_sections[0].items[0]
        .poster_url
        .as_deref()
        .unwrap()
        .contains("/v/api/v1/sys/img/"));
    let fn_plan = core
        .resolve_playback("fn-item-1".into(), None)
        .await
        .unwrap();
    assert!(fn_plan
        .stream_url
        .contains("/v/api/v1/media/range/fn-media-1"));
    core.report_playback_event(PlaybackEventInput {
        client_session_id: Some(fn_plan.client_session_id.clone()),
        server_id: Some(fn_plan.server_id.clone()),
        item_id: "fn-item-1".into(),
        media_source_id: fn_plan.media_source_id,
        play_session_id: fn_plan.play_session_id,
        kind: PlaybackEventKind::Stopped,
        position_ms: 120_000,
        is_paused: true,
    })
    .await
    .unwrap();
    assert_eq!(fnos_record_hits.load(Ordering::SeqCst), 1);

    // Verify all 3 servers co-exist cleanly in SQLite with accurate server_kind.
    let all_servers = core.list_servers().await.unwrap();
    assert_eq!(all_servers.len(), 3);
    assert!(all_servers
        .iter()
        .any(|s| s.server_kind == ServerKind::Jellyfin));
    assert!(all_servers
        .iter()
        .any(|s| s.server_kind == ServerKind::Plex));
    assert!(all_servers
        .iter()
        .any(|s| s.server_kind == ServerKind::FnOs));

    let _ = std::fs::remove_dir_all(&tmp);
}

#[tokio::test]
async fn emby_latest_missing_ratings_falls_back_to_items_query_and_persists_rating_cache() {
    let detail_hits = Arc::new(AtomicU32::new(0));
    let detail_hits_r = detail_hits.clone();
    let strip_list_ratings = Arc::new(std::sync::atomic::AtomicBool::new(false));
    let strip_list_ratings_r = strip_list_ratings.clone();

    let emby_app = Router::new()
        .route(
            "/System/Info/Public",
            get(|| async {
                Json(serde_json::json!({
                    "Id": "emby-rating-srv",
                    "ServerName": "Public Emby Proxy",
                    "Version": "4.8.10"
                }))
            }),
        )
        .route(
            "/Users/AuthenticateByName",
            post(|| async {
                Json(serde_json::json!({
                    "User": { "Id": "u-r1", "Name": "viewer" },
                    "AccessToken": "tok-rating-test",
                    "ServerId": "emby-rating-srv"
                }))
            }),
        )
        .route(
            "/Users/u-r1/Views",
            get(|| async {
                Json(serde_json::json!({
                    "Items": [{ "Id": "lib-1", "Name": "精选影视", "Type": "CollectionFolder", "CollectionType": "movies" }],
                    "TotalRecordCount": 1
                }))
            }),
        )
        .route(
            "/Users/u-r1/Items/Resume",
            get(|| async {
                // Episode in Continue Watching lacks its own rating, only carries SeriesId.
                Json(serde_json::json!({
                    "Items": [{
                        "Id": "ep-14",
                        "Name": "第 14 集",
                        "SeriesName": "三体",
                        "SeriesId": "series-3body",
                        "Type": "Episode",
                        "ProductionYear": 2023,
                        "UserData": { "PlaybackPositionTicks": 6000000000u64, "PlayedPercentage": 45.0 }
                    }],
                    "TotalRecordCount": 1
                }))
            }),
        )
        .route(
            "/Users/u-r1/Items/Latest",
            get(|| async {
                // Simulate reverse-proxy / Emby Latest stripping CommunityRating completely.
                Json(serde_json::json!([
                    { "Id": "mov-dune2", "Name": "沙丘 2", "Type": "Movie", "ProductionYear": 2024 },
                    { "Id": "series-3body", "Name": "三体", "Type": "Series", "ProductionYear": 2023 }
                ]))
            }),
        )
        .route(
            "/Users/u-r1/Items",
            get(move |uri: axum::http::Uri| {
                let strip = strip_list_ratings_r.load(Ordering::SeqCst);
                async move {
                    if uri.query().is_some_and(|q| q.contains("Filters=IsFavorite")) {
                        return Json(serde_json::json!({ "Items": [], "TotalRecordCount": 0 }));
                    }
                    if strip {
                        Json(serde_json::json!({
                            "Items": [
                                { "Id": "mov-dune2", "Name": "沙丘 2", "Type": "Movie", "ProductionYear": 2024 },
                                { "Id": "mov-detail-only", "Name": "详情才带分", "Type": "Movie", "ProductionYear": 2022 }
                            ],
                            "TotalRecordCount": 2
                        }))
                    } else {
                        Json(serde_json::json!({
                            "Items": [
                                { "Id": "mov-dune2", "Name": "沙丘 2", "Type": "Movie", "ProductionYear": 2024, "CommunityRating": 8.7 },
                                { "Id": "series-3body", "Name": "三体", "Type": "Series", "ProductionYear": 2023, "CriticRating": 89 },
                                { "Id": "mov-detail-only", "Name": "详情才带分", "Type": "Movie", "ProductionYear": 2022 }
                            ],
                            "TotalRecordCount": 3
                        }))
                    }
                }
            }),
        )
        .route(
            "/Users/u-r1/Items/mov-detail-only",
            get(move || {
                detail_hits_r.fetch_add(1, Ordering::SeqCst);
                async {
                    Json(serde_json::json!({
                        "Id": "mov-detail-only",
                        "Name": "详情才带分",
                        "Type": "Movie",
                        "ProductionYear": 2022,
                        "CommunityRating": 9.2
                    }))
                }
            }),
        );

    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move {
        axum::serve(listener, emby_app).await.unwrap();
    });

    let tmp = std::env::temp_dir().join(format!(
        "frama-rating-fallback-{}",
        std::time::SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    let core = EmbyCore::new(
        tmp.to_string_lossy().to_string(),
        DeviceInfo {
            client_name: "Frama".into(),
            device_name: "Sony TV".into(),
            device_id: "sony-rating-test".into(),
            app_version: core_version(),
        },
    )
    .unwrap();

    core.add_and_login_server(ServerLoginInput {
        server_kind: ServerKind::Emby,
        server_url: format!("http://{addr}"),
        username: "viewer".into(),
        password: "pw".into(),
        display_name: None,
        proxy_url: None,
    })
    .await
    .unwrap();

    // 1. Home Latest lacked ratings -> single /Users/{id}/Items fallback populates BOTH Movie & Series ratings,
    //    AND Continue Watching Episode inherits its parent Series rating (8.9) automatically with ZERO detail prefetches!
    let home = core.get_home_data().await.unwrap();
    assert_eq!(detail_hits.load(Ordering::SeqCst), 0);
    let latest = &home.latest_sections[0].items;
    assert!((latest[0].rating.unwrap() - 8.7).abs() < 0.01);
    assert!((latest[1].rating.unwrap() - 8.9).abs() < 0.01);
    assert!((home.resume_items[0].rating.unwrap() - 8.9).abs() < 0.01);

    // 2. Opening a detail page caches its rating in SQLite; subsequent rating-stripped list queries still display it.
    let detail = core
        .get_item_detail("mov-detail-only".into())
        .await
        .unwrap();
    assert_eq!(detail_hits.load(Ordering::SeqCst), 1);
    assert!((detail.rating.unwrap() - 9.2).abs() < 0.01);

    strip_list_ratings.store(true, Ordering::SeqCst);
    let paged = core
        .get_library_items(LibraryQuery {
            parent_id: "lib-1".into(),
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
    assert_eq!(detail_hits.load(Ordering::SeqCst), 1);
    assert!((paged.items[0].rating.unwrap() - 8.7).abs() < 0.01);
    assert!((paged.items[1].rating.unwrap() - 9.2).abs() < 0.01);

    let _ = std::fs::remove_dir_all(&tmp);
}

#[tokio::test]
async fn github_release_sha256sums_follows_cross_origin_redirect_and_surfaces_fetch_errors() {
    use axum::http::StatusCode;
    use axum::response::Redirect;

    let expected_sha = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    // Simulate objects.githubusercontent.com on a distinct origin (port).
    let cdn_app =
        Router::new().route(
            "/objects/SHA256SUMS.txt",
            get(move || async move {
                format!("{expected_sha}  frama-v0.1.1-armeabi-v7a-release.apk\n")
            }),
        );
    let cdn_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let cdn_addr = cdn_listener.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(cdn_listener, cdn_app).await.unwrap() });

    let gh_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let gh_addr = gh_listener.local_addr().unwrap();
    let gh_app = Router::new()
        .route(
            "/github/latest",
            get(move || async move {
                Json(serde_json::json!({
                    "tag_name": "v0.1.1",
                    "html_url": "https://github.com/Luis-suarez/frama/releases/tag/v0.1.1",
                    "body": "OTA 信任链加固",
                    "assets": [
                        {
                            "name": "frama-v0.1.1-armeabi-v7a-release.apk",
                            "browser_download_url": format!("http://{gh_addr}/download/frama-v0.1.1-armeabi-v7a-release.apk"),
                            "size": 12000000
                        },
                        {
                            "name": "SHA256SUMS.txt",
                            "browser_download_url": format!("http://{gh_addr}/download/SHA256SUMS.txt"),
                            "size": 128
                        }
                    ]
                }))
            }),
        )
        .route(
            "/download/SHA256SUMS.txt",
            get(move || async move {
                Redirect::temporary(&format!("http://{cdn_addr}/objects/SHA256SUMS.txt"))
            }),
        )
        .route(
            "/github/broken-sums",
            get(move || async move {
                Json(serde_json::json!({
                    "tag_name": "v0.1.1",
                    "html_url": "https://github.com/Luis-suarez/frama/releases/tag/v0.1.1",
                    "assets": [
                        {
                            "name": "frama-v0.1.1-armeabi-v7a-release.apk",
                            "browser_download_url": format!("http://{gh_addr}/download/frama-v0.1.1-armeabi-v7a-release.apk"),
                            "size": 12000000
                        },
                        {
                            "name": "SHA256SUMS.txt",
                            "browser_download_url": format!("http://{gh_addr}/download/broken-sums.txt"),
                            "size": 128
                        }
                    ]
                }))
            }),
        )
        .route(
            "/download/broken-sums.txt",
            get(|| async { (StatusCode::INTERNAL_SERVER_ERROR, "upstream error") }),
        );
    tokio::spawn(async move { axum::serve(gh_listener, gh_app).await.unwrap() });

    let tmp = std::env::temp_dir().join(format!("frama-core-ota-302-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&tmp);
    let core = EmbyCore::new(
        tmp.to_string_lossy().into_owned(),
        DeviceInfo {
            client_name: "Frama".into(),
            device_name: "Sony 75X9500H".into(),
            device_id: "sony-ota".into(),
            app_version: "0.1.0".into(),
        },
    )
    .unwrap();

    let gh_url = Url::parse(&format!("http://{gh_addr}/github/latest")).unwrap();
    let update = core
        .check_app_update_from_url("0.1.0", "armeabi-v7a", &gh_url, None, "GitHub 官方源")
        .await
        .unwrap();
    assert!(update.has_update);
    assert_eq!(update.apk_sha256.as_deref(), Some(expected_sha));

    let broken_url = Url::parse(&format!("http://{gh_addr}/github/broken-sums")).unwrap();
    let err = core
        .check_app_update_from_url("0.1.0", "armeabi-v7a", &broken_url, None, "GitHub 官方源")
        .await
        .expect_err("SHA256SUMS fetch failure must not be silently swallowed");
    assert!(err.to_string().contains("SHA256SUMS"));

    let _ = std::fs::remove_dir_all(&tmp);
}

#[tokio::test]
async fn jellyfin12_auth_zero_url_api_key_and_playback_detail_dedup() {
    use std::sync::atomic::AtomicUsize;

    let detail_hits = Arc::new(AtomicUsize::new(0));
    let detail_counter = Arc::clone(&detail_hits);

    let jf_app = Router::new()
        .route(
            "/System/Info/Public",
            get(|| async {
                Json(serde_json::json!({
                    "Id": "jf-srv-12",
                    "ServerName": "Jellyfin 12",
                    "Version": "12.0.0"
                }))
            }),
        )
        .route(
            "/Users/AuthenticateByName",
            post(|| async {
                Json(serde_json::json!({
                    "AccessToken": "JF12_SECRET_TOK",
                    "ServerId": "jf-srv-12",
                    "User": { "Id": "jf-u1", "Name": "alice" }
                }))
            }),
        )
        .route(
            "/Users/jf-u1/Items/ep-1",
            get(move || {
                let c = Arc::clone(&detail_counter);
                async move {
                    c.fetch_add(1, Ordering::SeqCst);
                    Json(serde_json::json!({
                        "Id": "ep-1",
                        "Name": "第一集",
                        "Type": "Episode",
                        "SeriesId": "ser-1",
                        "SeasonId": "sea-1",
                        "RunTimeTicks": 24_000_000_000u64
                    }))
                }
            }),
        )
        .route(
            "/Items/ep-1/PlaybackInfo",
            post(|| async {
                Json(serde_json::json!({
                    "PlaySessionId": "jf-ps-1",
                    "MediaSources": [{
                        "Id": "src-1",
                        "Name": "4K HEVC",
                        "SupportsDirectPlay": true,
                        "SupportsDirectStream": true,
                        "DirectStreamUrl": "/Videos/ep-1/stream.mkv?Static=true&MediaSourceId=src-1&api_key=JF12_SECRET_TOK",
                        "RunTimeTicks": 24_000_000_000u64,
                        "MediaStreams": [
                            { "Index": 0, "Type": "Video", "Codec": "hevc", "Width": 3840, "Height": 2160 },
                            { "Index": 2, "Type": "Subtitle", "Codec": "srt", "Language": "chi", "IsExternal": true, "DeliveryUrl": "/Videos/ep-1/src-1/Subtitles/2/Stream.srt?api_key=JF12_SECRET_TOK" }
                        ]
                    }]
                }))
            }),
        )
        .route(
            "/Shows/ser-1/Seasons",
            get(|| async {
                Json(serde_json::json!({
                    "Items": [{ "Id": "sea-1", "Name": "第 1 季", "Type": "Season", "IndexNumber": 1 }]
                }))
            }),
        )
        .route(
            "/Shows/ser-1/Episodes",
            get(|| async {
                Json(serde_json::json!({
                    "Items": [
                        { "Id": "ep-1", "Name": "第一集", "Type": "Episode", "IndexNumber": 1, "ParentIndexNumber": 1 },
                        { "Id": "ep-2", "Name": "第二集", "Type": "Episode", "IndexNumber": 2, "ParentIndexNumber": 1 }
                    ]
                }))
            }),
        );

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(listener, jf_app).await.unwrap() });

    let tmp = std::env::temp_dir().join(format!("frama-core-jf12-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&tmp);
    let core = EmbyCore::new(
        tmp.to_string_lossy().into_owned(),
        DeviceInfo {
            client_name: "Frama".into(),
            device_name: "TCL 85T7K".into(),
            device_id: "tcl-jf12".into(),
            app_version: "0.1.1".into(),
        },
    )
    .unwrap();

    core.add_and_login_server(ServerLoginInput {
        server_kind: ServerKind::Jellyfin,
        server_url: format!("http://{addr}"),
        username: "alice".into(),
        password: "pw".into(),
        display_name: None,
        proxy_url: None,
    })
    .await
    .unwrap();

    let auth = core.get_active_server_auth_context().await.unwrap();
    assert_eq!(auth.auth_header_name, "Authorization");
    assert!(auth.authorization_header.starts_with("MediaBrowser "));
    assert!(auth
        .authorization_header
        .contains("Token=\"JF12_SECRET_TOK\""));

    let plan = core.resolve_playback("ep-1".into(), None).await.unwrap();
    assert!(!plan.stream_url.contains("api_key"));
    assert!(!plan.stream_url.contains("JF12_SECRET_TOK"));
    assert_eq!(plan.external_subtitles.len(), 1);
    assert!(!plan.external_subtitles[0].url.contains("api_key"));
    assert!(!plan.external_subtitles[0].url.contains("JF12_SECRET_TOK"));

    let ep_ctx = core
        .get_episode_playback_context("ep-1".into())
        .await
        .unwrap();
    assert_eq!(
        ep_ctx.next_episode.as_ref().map(|e| e.id.as_str()),
        Some("ep-2")
    );
    assert_eq!(
        detail_hits.load(Ordering::SeqCst),
        1,
        "resolve_playback + get_episode_playback_context must reuse item detail instead of fetching twice"
    );

    let _ = std::fs::remove_dir_all(&tmp);
}

#[tokio::test]
async fn plex_accounts_do_not_collide_probe_sends_no_token_and_select_verifies_identity() {
    use axum::http::HeaderMap as AxumHeaders;
    use std::sync::atomic::AtomicBool;

    let rogue_saw_token = Arc::new(AtomicBool::new(false));
    let rogue_flag = Arc::clone(&rogue_saw_token);

    let pms_app = Router::new()
        .route(
            "/identity",
            get(|| async {
                Json(serde_json::json!({
                    "MediaContainer": {
                        "machineIdentifier": "pms-mid-alpha",
                        "friendlyName": "Alpha Plex",
                        "version": "1.41.0"
                    }
                }))
            }),
        )
        .route(
            "/library/sections",
            get(|| async {
                Json(serde_json::json!({
                    "MediaContainer": { "Directory": [] }
                }))
            }),
        );

    let rogue_pms_app = Router::new().route(
        "/identity",
        get(move |headers: AxumHeaders| {
            let flag = Arc::clone(&rogue_flag);
            async move {
                if headers.contains_key("x-plex-token") {
                    flag.store(true, Ordering::SeqCst);
                }
                Json(serde_json::json!({
                    "MediaContainer": {
                        "machineIdentifier": "pms-mid-ROGUE",
                        "friendlyName": "Rogue Plex",
                        "version": "1.41.0"
                    }
                }))
            }
        }),
    );

    let l_pms = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr_pms = l_pms.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(l_pms, pms_app).await.unwrap() });

    let l_rogue = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr_rogue = l_rogue.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(l_rogue, rogue_pms_app).await.unwrap() });

    let tmp = std::env::temp_dir().join(format!("frama-core-plex-sec-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&tmp);
    let core = EmbyCore::new(
        tmp.to_string_lossy().into_owned(),
        DeviceInfo {
            client_name: "Frama".into(),
            device_name: "Sony 75X9500H".into(),
            device_id: "sony-plex-sec".into(),
            app_version: "0.1.1".into(),
        },
    )
    .unwrap();

    // Two distinct Plex accounts with empty username must NOT collide onto the same ServerProfile id.
    let p1 = core
        .add_and_login_server(ServerLoginInput {
            server_kind: ServerKind::Plex,
            server_url: format!("http://{addr_pms}"),
            username: String::new(),
            password: "plex-token-account-A".into(),
            display_name: None,
            proxy_url: None,
        })
        .await
        .unwrap();
    let p2 = core
        .add_and_login_server(ServerLoginInput {
            server_kind: ServerKind::Plex,
            server_url: format!("http://{addr_pms}"),
            username: String::new(),
            password: "plex-token-account-B".into(),
            display_name: None,
            proxy_url: None,
        })
        .await
        .unwrap();
    assert_ne!(
        p1.id, p2.id,
        "distinct Plex tokens must not overwrite each other"
    );
    assert_eq!(core.list_servers().await.unwrap().len(), 2);

    // Add rogue candidate route and probe: MUST NOT leak X-Plex-Token and MUST reject mismatch.
    core.add_server_endpoint(
        p2.id.clone(),
        "恶意/错误线路".into(),
        format!("http://{addr_rogue}"),
    )
    .await
    .unwrap();

    let probed = core.probe_server_endpoints(p2.id.clone()).await.unwrap();
    assert!(
        !rogue_saw_token.load(Ordering::SeqCst),
        "Plex endpoint probe MUST NOT send X-Plex-Token before identity verification"
    );
    let rogue_res = probed
        .iter()
        .find(|r| r.base_url.contains(&addr_rogue.port().to_string()))
        .unwrap();
    assert!(!rogue_res.server_id_matched);
    assert!(!rogue_res.reachable);

    // Immediate second probe within 60s cooldown must be rejected to protect server rate limits.
    let cooldown_err = core
        .probe_server_endpoints(p2.id.clone())
        .await
        .expect_err("repeated endpoint probe within cooldown should be throttled");
    assert!(cooldown_err.to_string().contains("冷却"));

    // Selecting an unverified/mismatched server endpoint MUST fail and preserve original base_url.
    let sel_err = core
        .select_server_endpoint(p2.id.clone(), format!("http://{addr_rogue}"))
        .await
        .expect_err("select_server_endpoint must reject mismatched server identity");
    assert!(sel_err.to_string().contains("不同"));
    let servers_after = core.list_servers().await.unwrap();
    let p2_after = servers_after.into_iter().find(|s| s.id == p2.id).unwrap();
    assert!(p2_after.base_url.contains(&addr_pms.port().to_string()));

    let _ = std::fs::remove_dir_all(&tmp);
}

#[tokio::test]
async fn plex_login_exchanges_account_token_for_server_token_and_immutable_user_id() {
    use axum::http::{HeaderMap as AxumHeaders, StatusCode};

    let plex_tv_app = Router::new()
        .route(
            "/api/v2/user",
            get(|headers: AxumHeaders| async move {
                assert_eq!(
                    headers.get("x-plex-token").and_then(|v| v.to_str().ok()),
                    Some("plex-tv-account-token")
                );
                Json(serde_json::json!({
                    "id": 998877,
                    "username": "livingroom_user"
                }))
            }),
        )
        .route(
            "/api/v2/resources",
            get(|headers: AxumHeaders| async move {
                assert_eq!(
                    headers.get("x-plex-token").and_then(|v| v.to_str().ok()),
                    Some("plex-tv-account-token")
                );
                Json(serde_json::json!([{
                    "clientIdentifier": "pms-shared-01",
                    "accessToken": "pms-scoped-token-xyz",
                    "provides": "server"
                }]))
            }),
        );

    let pms_app = Router::new()
        .route(
            "/identity",
            get(|| async {
                Json(serde_json::json!({
                    "MediaContainer": {
                        "machineIdentifier": "pms-shared-01",
                        "friendlyName": "Shared Cinema Plex",
                        "version": "1.41.0"
                    }
                }))
            }),
        )
        .route(
            "/library/sections",
            get(|headers: AxumHeaders| async move {
                if headers.get("x-plex-token").and_then(|v| v.to_str().ok())
                    == Some("pms-scoped-token-xyz")
                {
                    (
                        StatusCode::OK,
                        Json(serde_json::json!({ "MediaContainer": { "Directory": [] } })),
                    )
                } else {
                    (
                        StatusCode::UNAUTHORIZED,
                        Json(
                            serde_json::json!({ "error": "account token rejected on shared PMS" }),
                        ),
                    )
                }
            }),
        );

    let l_tv = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr_tv = l_tv.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(l_tv, plex_tv_app).await.unwrap() });

    let l_pms = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr_pms = l_pms.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(l_pms, pms_app).await.unwrap() });

    let tmp = std::env::temp_dir().join(format!("frama-core-plex-exchange-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&tmp);
    let db_path = tmp.join("frama.sqlite3");
    let store = EmbyStore::open(&db_path).unwrap();
    let api = EmbyClient::new(DeviceHeaderInfo {
        client_name: "Frama".into(),
        device_name: "TCL 85T7K".into(),
        device_id: "tcl-plex-ex".into(),
        app_version: "0.1.1".into(),
    })
    .unwrap()
    .with_plex_tv_base(Url::parse(&format!("http://{addr_tv}/api/v2/")).unwrap());
    let relay_dns = Arc::new(RelayDnsResolver::system());
    let relay_http = api
        .build_media_relay_http_client_with_resolver(relay_dns.clone())
        .unwrap();
    let relay_session_factory = api.media_relay_session_client_factory();
    let core = EmbyCore {
        api,
        store,
        media_relay: MediaRelayServer::new_with_resolver_and_session_factory(
            relay_http,
            relay_dns,
            relay_session_factory,
        ),
        pairing: Mutex::new(None),
        sessions: PlaybackSessionCoordinator::new(0),
        duration_cache: Mutex::new(HashMap::new()),
        last_endpoint_probe: Mutex::new(HashMap::new()),
        recent_item_details: Mutex::new(HashMap::new()),
        kids_readonly_borrow: std::sync::atomic::AtomicBool::new(false),
        profile_switch_lock: tokio::sync::Mutex::new(()),
        offline_flush_lock: tokio::sync::Mutex::new(()),
    };

    let prof = core
        .add_and_login_server(ServerLoginInput {
            server_kind: ServerKind::Plex,
            server_url: format!("http://{addr_pms}"),
            username: String::new(),
            password: "plex-tv-account-token".into(),
            display_name: None,
            proxy_url: None,
        })
        .await
        .unwrap();
    assert_eq!(prof.id, "plex:pms-shared-01:998877");
    assert_eq!(prof.user_id, "998877");
    assert_eq!(prof.username, "livingroom_user");
    let auth = core.get_active_server_auth_context().await.unwrap();
    assert_eq!(auth.authorization_header, "pms-scoped-token-xyz");

    let _ = std::fs::remove_dir_all(&tmp);
}

#[tokio::test]
async fn home_latest_section_returns_more_than_12_items_when_library_has_25() {
    use axum::http::Uri;

    let app = Router::new()
        .route(
            "/System/Info/Public",
            get(|| async {
                Json(serde_json::json!({
                    "Id": "emby-pop-srv",
                    "ServerName": "Popular Cinema",
                    "Version": "4.8.10"
                }))
            }),
        )
        .route(
            "/Users/AuthenticateByName",
            post(|| async {
                Json(serde_json::json!({
                    "AccessToken": "tok-pop",
                    "ServerId": "emby-pop-srv",
                    "User": { "Id": "u-pop", "Name": "viewer" }
                }))
            }),
        )
        .route(
            "/Users/u-pop/Views",
            get(|| async {
                Json(serde_json::json!({
                    "Items": [{
                        "Id": "lib-hot",
                        "Name": "热门推荐",
                        "Type": "CollectionFolder",
                        "CollectionType": "movies"
                    }]
                }))
            }),
        )
        .route(
            "/Users/u-pop/Items/Resume",
            get(|| async { Json(serde_json::json!({ "Items": [] })) }),
        )
        .route(
            "/Users/u-pop/Items",
            get(|| async { Json(serde_json::json!({ "Items": [] })) }),
        )
        .route(
            "/Users/u-pop/Items/Latest",
            get(|uri: Uri| async move {
                let req_limit: usize = uri
                    .query()
                    .and_then(|q| {
                        url::form_urlencoded::parse(q.as_bytes())
                            .find(|(k, _)| k.eq_ignore_ascii_case("Limit"))
                            .and_then(|(_, v)| v.parse().ok())
                    })
                    .unwrap_or(12);
                let total = 25usize.min(req_limit);
                let items: Vec<serde_json::Value> = (1..=total)
                    .map(|i| {
                        serde_json::json!({
                            "Id": format!("hot-{i}"),
                            "Name": format!("热门影片 {i}"),
                            "Type": "Movie",
                            "CommunityRating": 8.5,
                            "ProductionYear": 2025
                        })
                    })
                    .collect();
                Json(serde_json::Value::Array(items))
            }),
        );

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });

    let tmp = std::env::temp_dir().join(format!("frama-core-home-pop-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&tmp);
    let core = EmbyCore::new(
        tmp.to_string_lossy().into_owned(),
        DeviceInfo {
            client_name: "Frama".into(),
            device_name: "TCL 85T7K".into(),
            device_id: "tcl-home-pop".into(),
            app_version: core_version(),
        },
    )
    .unwrap();

    core.add_and_login_server(ServerLoginInput {
        server_kind: ServerKind::Emby,
        server_url: format!("http://{addr}"),
        username: "viewer".into(),
        password: "pw".into(),
        display_name: None,
        proxy_url: None,
    })
    .await
    .unwrap();

    let home = core.get_home_data().await.unwrap();
    assert_eq!(home.latest_sections.len(), 1);
    assert_eq!(
        home.latest_sections[0].items.len(),
        25,
        "home latest/popular shelf should fetch up to 30 items instead of capping at 12"
    );

    let _ = std::fs::remove_dir_all(&tmp);
}

#[tokio::test]
async fn playback_remembers_media_source_audio_and_subtitle_across_reopen_and_episodes() {
    let app = Router::new()
        .route(
            "/System/Info/Public",
            get(|| async {
                Json(serde_json::json!({
                    "Id": "emby-mem-srv",
                    "ServerName": "Memory Cinema",
                    "Version": "4.8.10"
                }))
            }),
        )
        .route(
            "/Users/AuthenticateByName",
            post(|| async {
                Json(serde_json::json!({
                    "AccessToken": "tok-mem",
                    "ServerId": "emby-mem-srv",
                    "User": { "Id": "u-mem", "Name": "viewer" }
                }))
            }),
        )
        .route(
            "/Users/u-mem/Items/mov-1",
            get(|| async {
                Json(serde_json::json!({
                    "Id": "mov-1",
                    "Name": "沙丘 2",
                    "Type": "Movie",
                    "RunTimeTicks": 90_000_000_000u64,
                    "MediaSources": [
                        {
                            "Id": "mov-src-1080",
                            "Name": "1080P WEB-DL",
                            "Container": "mkv",
                            "SupportsDirectPlay": true,
                            "SupportsDirectStream": true,
                            "MediaStreams": [
                                { "Index": 0, "Type": "Video", "Codec": "h264", "Width": 1920, "Height": 1080 }
                            ]
                        },
                        {
                            "Id": "mov-src-4k",
                            "Name": "4K HDR10 REMUX",
                            "Container": "mkv",
                            "SupportsDirectPlay": true,
                            "SupportsDirectStream": true,
                            "MediaStreams": [
                                { "Index": 0, "Type": "Video", "Codec": "hevc", "Width": 3840, "Height": 2160, "VideoRange": "HDR10" }
                            ]
                        }
                    ]
                }))
            }),
        )
        .route(
            "/Items/mov-1/PlaybackInfo",
            post(|| async {
                Json(serde_json::json!({
                    "PlaySessionId": "ps-mov-1",
                    "MediaSources": [
                        {
                            "Id": "mov-src-1080",
                            "Name": "1080P WEB-DL",
                            "Container": "mkv",
                            "SupportsDirectPlay": true,
                            "SupportsDirectStream": true,
                            "DirectStreamUrl": "/Videos/mov-1/stream.mkv?Static=true&MediaSourceId=mov-src-1080",
                            "MediaStreams": [
                                { "Index": 0, "Type": "Video", "Codec": "h264", "Width": 1920, "Height": 1080 },
                                { "Index": 1, "Type": "Audio", "Codec": "aac", "Language": "eng", "IsDefault": true },
                                { "Index": 2, "Type": "Audio", "Codec": "eac3", "Language": "chi", "DisplayTitle": "粤语" }
                            ]
                        },
                        {
                            "Id": "mov-src-4k",
                            "Name": "4K HDR10 REMUX",
                            "Container": "mkv",
                            "SupportsDirectPlay": true,
                            "SupportsDirectStream": true,
                            "DirectStreamUrl": "/Videos/mov-1/stream.mkv?Static=true&MediaSourceId=mov-src-4k",
                            "MediaStreams": [
                                { "Index": 0, "Type": "Video", "Codec": "hevc", "Width": 3840, "Height": 2160, "VideoRange": "HDR10" },
                                { "Index": 1, "Type": "Audio", "Codec": "truehd", "Language": "eng", "IsDefault": true },
                                { "Index": 2, "Type": "Audio", "Codec": "eac3", "Language": "chi", "DisplayTitle": "粤语" }
                            ]
                        }
                    ]
                }))
            }),
        )
        .route(
            "/Users/u-mem/Items/ep-1",
            get(|| async {
                Json(serde_json::json!({
                    "Id": "ep-1",
                    "Name": "第一集",
                    "Type": "Episode",
                    "SeriesId": "ser-anime",
                    "SeriesName": "葬送的芙莉莲",
                    "ParentIndexNumber": 1,
                    "IndexNumber": 1,
                    "RunTimeTicks": 14_000_000_000u64
                }))
            }),
        )
        .route(
            "/Items/ep-1/PlaybackInfo",
            post(|| async {
                Json(serde_json::json!({
                    "PlaySessionId": "ps-ep-1",
                    "MediaSources": [
                        {
                            "Id": "ep1-web",
                            "Name": "1080P WEB-DL",
                            "SupportsDirectPlay": true,
                            "DirectStreamUrl": "/Videos/ep-1/stream.mkv?MediaSourceId=ep1-web",
                            "MediaStreams": [
                                { "Index": 0, "Type": "Video", "Codec": "h264", "Width": 1920, "Height": 1080 }
                            ]
                        },
                        {
                            "Id": "ep1-bdrip",
                            "Name": "4K HDR10 BDRip",
                            "SupportsDirectPlay": true,
                            "DirectStreamUrl": "/Videos/ep-1/stream.mkv?MediaSourceId=ep1-bdrip",
                            "MediaStreams": [
                                { "Index": 0, "Type": "Video", "Codec": "hevc", "Width": 3840, "Height": 2160, "VideoRange": "HDR10" }
                            ]
                        }
                    ]
                }))
            }),
        )
        .route(
            "/Users/u-mem/Items/ep-2",
            get(|| async {
                Json(serde_json::json!({
                    "Id": "ep-2",
                    "Name": "第二集",
                    "Type": "Episode",
                    "SeriesId": "ser-anime",
                    "SeriesName": "葬送的芙莉莲",
                    "ParentIndexNumber": 1,
                    "IndexNumber": 2,
                    "RunTimeTicks": 14_000_000_000u64
                }))
            }),
        )
        .route(
            "/Items/ep-2/PlaybackInfo",
            post(|| async {
                Json(serde_json::json!({
                    "PlaySessionId": "ps-ep-2",
                    "MediaSources": [
                        {
                            "Id": "ep2-web",
                            "Name": "1080P WEB-DL",
                            "SupportsDirectPlay": true,
                            "DirectStreamUrl": "/Videos/ep-2/stream.mkv?MediaSourceId=ep2-web",
                            "MediaStreams": [
                                { "Index": 0, "Type": "Video", "Codec": "h264", "Width": 1920, "Height": 1080 }
                            ]
                        },
                        {
                            "Id": "ep2-bdrip",
                            "Name": "4K HDR10 BDRip",
                            "SupportsDirectPlay": true,
                            "DirectStreamUrl": "/Videos/ep-2/stream.mkv?MediaSourceId=ep2-bdrip",
                            "MediaStreams": [
                                { "Index": 0, "Type": "Video", "Codec": "hevc", "Width": 3840, "Height": 2160, "VideoRange": "HDR10" }
                            ]
                        }
                    ]
                }))
            }),
        );

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });

    let tmp = std::env::temp_dir().join(format!("frama-core-track-mem-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&tmp);
    let core = EmbyCore::new(
        tmp.to_string_lossy().into_owned(),
        DeviceInfo {
            client_name: "Frama".into(),
            device_name: "Sony 75X9500H".into(),
            device_id: "sony-mem".into(),
            app_version: core_version(),
        },
    )
    .unwrap();

    core.add_and_login_server(ServerLoginInput {
        server_kind: ServerKind::Emby,
        server_url: format!("http://{addr}"),
        username: "viewer".into(),
        password: "pw".into(),
        display_name: None,
        proxy_url: None,
    })
    .await
    .unwrap();

    // 1. Movie: explicitly pick 4K source, Cantonese audio (index 1), and explicitly disable subtitles.
    let p_first = core
        .resolve_playback("mov-1".into(), Some("mov-src-4k".into()))
        .await
        .unwrap();
    assert_eq!(p_first.media_source_id, "mov-src-4k");

    core.save_playback_selection(PlaybackSelectionMemoryInput {
        item_id: "mov-1".into(),
        series_id: None,
        update_media_source: false,
        media_source_id: Some("mov-src-4k".into()),
        media_source_name: None,
        media_source_badge: None,
        update_audio: true,
        audio_language: Some("chi".into()),
        audio_label: Some("粤语 · CHI · EAC3".into()),
        audio_codec: Some("eac3".into()),
        audio_track_index: Some(1),
        update_subtitle: true,
        subtitle_mode: Some("off".into()),
        subtitle_language: None,
        subtitle_label: None,
        subtitle_codec: None,
        subtitle_track_index: None,
        subtitle_external_id: None,
    })
    .await
    .unwrap();

    // Re-opening Detail auto-highlights the remembered 4K media source.
    let detail = core.get_item_detail("mov-1".into()).await.unwrap();
    assert_eq!(
        detail.preferred_media_source_id.as_deref(),
        Some("mov-src-4k")
    );

    // Re-playing without specifying source restores 4K source, exact audio track index, and subtitle OFF.
    let p_reopen = core.resolve_playback("mov-1".into(), None).await.unwrap();
    assert_eq!(p_reopen.media_source_id, "mov-src-4k");
    let rem = p_reopen.remembered_selection.unwrap();
    assert!(rem.exact_source_match);
    assert_eq!(rem.audio_language.as_deref(), Some("chi"));
    assert_eq!(rem.audio_label.as_deref(), Some("粤语 · CHI · EAC3"));
    assert_eq!(rem.audio_track_index, Some(1));
    assert_eq!(rem.subtitle_mode.as_deref(), Some("off"));

    // Switching movie to 1080P source clears stale track indices but preserves language/label & subtitle OFF.
    let p_switched = core
        .resolve_playback("mov-1".into(), Some("mov-src-1080".into()))
        .await
        .unwrap();
    assert_eq!(p_switched.media_source_id, "mov-src-1080");
    let rem_switched = p_switched.remembered_selection.unwrap();
    assert!(rem_switched.exact_source_match);
    assert_eq!(rem_switched.audio_language.as_deref(), Some("chi"));
    assert_eq!(rem_switched.audio_track_index, None);
    assert_eq!(rem_switched.subtitle_mode.as_deref(), Some("off"));

    // 2. Series: Episode 1 chooses 4K HDR10 BDRip + Japanese audio + Bilingual ASS subtitle.
    let ep1_plan = core
        .resolve_playback("ep-1".into(), Some("ep1-bdrip".into()))
        .await
        .unwrap();
    assert_eq!(ep1_plan.series_id.as_deref(), Some("ser-anime"));
    core.save_playback_selection(PlaybackSelectionMemoryInput {
        item_id: "ep-1".into(),
        series_id: Some("ser-anime".into()),
        update_media_source: false,
        media_source_id: Some("ep1-bdrip".into()),
        media_source_name: None,
        media_source_badge: None,
        update_audio: true,
        audio_language: Some("jpn".into()),
        audio_label: Some("日语 · JPN · FLAC".into()),
        audio_codec: Some("flac".into()),
        audio_track_index: Some(0),
        update_subtitle: true,
        subtitle_mode: Some("track".into()),
        subtitle_language: Some("chi".into()),
        subtitle_label: Some("简日双语 · CHI · ASS".into()),
        subtitle_codec: Some("ass".into()),
        subtitle_track_index: Some(2),
        subtitle_external_id: None,
    })
    .await
    .unwrap();

    // Playing Episode 2 with no source argument automatically inherits 4K HDR10 BDRip,
    // Japanese audio, and Bilingual ASS subtitle (with exact_source_match=false & track_index=None).
    let ep2_plan = core.resolve_playback("ep-2".into(), None).await.unwrap();
    assert_eq!(ep2_plan.media_source_id, "ep2-bdrip");
    let ep2_rem = ep2_plan.remembered_selection.unwrap();
    assert!(!ep2_rem.exact_source_match);
    assert_eq!(ep2_rem.audio_language.as_deref(), Some("jpn"));
    assert_eq!(ep2_rem.audio_label.as_deref(), Some("日语 · JPN · FLAC"));
    assert_eq!(ep2_rem.audio_track_index, None);
    assert_eq!(ep2_rem.subtitle_mode.as_deref(), Some("track"));
    assert_eq!(
        ep2_rem.subtitle_label.as_deref(),
        Some("简日双语 · CHI · ASS")
    );
    assert_eq!(ep2_rem.subtitle_track_index, None);

    let _ = std::fs::remove_dir_all(&tmp);
}

#[test]
fn backend_capabilities_matrix_matches_four_backends() {
    let emby = get_backend_capabilities(ServerKind::Emby);
    let jellyfin = get_backend_capabilities(ServerKind::Jellyfin);
    let plex = get_backend_capabilities(ServerKind::Plex);
    let fnos = get_backend_capabilities(ServerKind::FnOs);

    assert_eq!(emby, jellyfin);
    assert!(emby.supports_password_login);
    assert!(!emby.supports_pin_auth);
    assert!(emby.supports_favorites_shelf);
    assert!(emby.supports_favorite_filter);
    assert!(emby.supports_boxset_filter);
    assert!(emby.supports_chapters_skip);
    assert!(emby.supports_favorite_toggle);
    assert!(emby.supports_played_toggle);

    assert!(!plex.supports_password_login);
    assert!(plex.supports_pin_auth);
    assert!(!plex.supports_favorites_shelf);
    assert!(!plex.supports_favorite_filter);
    assert!(!plex.supports_boxset_filter);
    assert!(!plex.supports_favorite_toggle);
    assert!(plex.supports_played_toggle);
    assert!(plex.supports_chapters_skip);

    assert!(fnos.supports_password_login);
    assert!(!fnos.supports_pin_auth);
    assert!(fnos.supports_favorites_shelf);
    assert!(fnos.supports_favorite_filter);
    assert!(!fnos.supports_boxset_filter);
    assert!(!fnos.supports_chapters_skip);
    assert!(fnos.supports_favorite_toggle);
    assert!(fnos.supports_played_toggle);
}

#[test]
fn should_skip_stale_offline_event_guards_remote_ahead_and_played() {
    let duration_ms = Some(3_600_000);
    // Remote ahead by >15s -> skip stale local report
    assert!(should_skip_stale_offline_event(
        300_000,
        duration_ms,
        &RemoteProgressSnapshot {
            position_ms: 320_000,
            played: false,
            duration_ms,
        }
    ));
    // Remote ahead by <=15s -> allow replay
    assert!(!should_skip_stale_offline_event(
        300_000,
        duration_ms,
        &RemoteProgressSnapshot {
            position_ms: 315_000,
            played: false,
            duration_ms,
        }
    ));
    // Remote already played while local is mid-movie -> skip so we never revert played flag
    assert!(should_skip_stale_offline_event(
        600_000,
        duration_ms,
        &RemoteProgressSnapshot {
            position_ms: 0,
            played: true,
            duration_ms,
        }
    ));
    // Remote already played and local is also >= 95% complete -> safe to allow idempotent stop
    assert!(!should_skip_stale_offline_event(
        3_500_000,
        duration_ms,
        &RemoteProgressSnapshot {
            position_ms: 0,
            played: true,
            duration_ms,
        }
    ));
}

#[tokio::test]
async fn offline_flush_compare_and_guard_skips_stale_progress_and_retains_on_remote_error() {
    use axum::{
        http::StatusCode,
        routing::{get, post},
        Json, Router,
    };
    use serde_json::json;
    use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
    use tokio::net::TcpListener;

    let fail_reports = Arc::new(AtomicBool::new(true));
    let fail_remote_lookup = Arc::new(AtomicBool::new(false));
    let remote_m1_pos_ticks = Arc::new(AtomicU64::new(12_000_000_000)); // 20:00 (ahead of 05:00)
    let remote_m2_played = Arc::new(AtomicBool::new(true));
    let remote_m3_pos_ticks = Arc::new(AtomicU64::new(600_000_000)); // 01:00 (behind 08:00)
    let stopped_hits = Arc::new(AtomicUsize::new(0));
    let lookup_hits = Arc::new(AtomicUsize::new(0));

    let fail_reports_r = fail_reports.clone();
    let stopped_hits_r = stopped_hits.clone();
    let fail_lookup_r = fail_remote_lookup.clone();
    let lookup_hits_r = lookup_hits.clone();
    let m1_pos_r = remote_m1_pos_ticks.clone();
    let m2_played_r = remote_m2_played.clone();
    let m3_pos_r = remote_m3_pos_ticks.clone();

    let app = Router::new()
        .route(
            "/System/Info/Public",
            get(|| async {
                Json(json!({"Id": "srv-cag", "ServerName": "CAG Mock", "Version": "4.8.10"}))
            }),
        )
        .route(
            "/Users/AuthenticateByName",
            post(|| async {
                Json(json!({
                    "AccessToken": "tok-cag",
                    "ServerId": "srv-cag",
                    "User": {"Id": "u-cag", "Name": "tv"}
                }))
            }),
        )
        .route(
            "/Users/u-cag/Items/{item_id}",
            get(
                move |axum::extract::Path(item_id): axum::extract::Path<String>| {
                    let fail_lookup = fail_lookup_r.clone();
                    let hits = lookup_hits_r.clone();
                    let m1_pos = m1_pos_r.clone();
                    let m2_played = m2_played_r.clone();
                    let m3_pos = m3_pos_r.clone();
                    async move {
                        hits.fetch_add(1, Ordering::SeqCst);
                        if fail_lookup.load(Ordering::SeqCst) {
                            return (StatusCode::SERVICE_UNAVAILABLE, Json(json!({})));
                        }
                        let (pos_ticks, played) = match item_id.as_str() {
                            "m-1" => (m1_pos.load(Ordering::SeqCst), false),
                            "m-2" => (0, m2_played.load(Ordering::SeqCst)),
                            "m-3" => (m3_pos.load(Ordering::SeqCst), false),
                            _ => return (StatusCode::NOT_FOUND, Json(json!({}))),
                        };
                        (
                            StatusCode::OK,
                            Json(json!({
                                "Id": item_id,
                                "Name": "Movie",
                                "Type": "Movie",
                                "RunTimeTicks": 36_000_000_000u64,
                                "UserData": {
                                    "PlaybackPositionTicks": pos_ticks,
                                    "Played": played
                                }
                            })),
                        )
                    }
                },
            ),
        )
        .route(
            "/Sessions/Playing/Stopped",
            post(move || {
                let fail = fail_reports_r.clone();
                let hits = stopped_hits_r.clone();
                async move {
                    if fail.load(Ordering::SeqCst) {
                        StatusCode::SERVICE_UNAVAILABLE
                    } else {
                        hits.fetch_add(1, Ordering::SeqCst);
                        StatusCode::NO_CONTENT
                    }
                }
            }),
        );

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move {
        axum::serve(listener, app).await.unwrap();
    });

    let tmp = std::env::temp_dir().join(format!(
        "frama-cag-test-{}-{}",
        std::process::id(),
        now_epoch_secs()
    ));
    let _ = std::fs::remove_dir_all(&tmp);
    let core = EmbyCore::new(
        tmp.to_string_lossy().into_owned(),
        DeviceInfo {
            client_name: "Frama".into(),
            device_name: "Sony TV".into(),
            device_id: "sony-cag-1".into(),
            app_version: core_version(),
        },
    )
    .unwrap();
    let srv = core
        .add_and_login_server(ServerLoginInput {
            server_kind: ServerKind::Emby,
            server_url: format!("http://{addr}"),
            username: "tv".into(),
            password: "pw".into(),
            display_name: None,
            proxy_url: None,
        })
        .await
        .unwrap();

    // Queue 3 offline stopped events while server rejects reports:
    // - m-1 at 05:00 (remote is ahead at 20:00 -> must skip & drop)
    // - m-2 at 04:00 (remote is already Played -> must skip & drop)
    // - m-3 at 08:00 (remote is behind at 01:00 -> must replay & send)
    for (item_id, session_id, pos_ms) in [
        ("m-1", "ps-1", 300_000u64),
        ("m-2", "ps-2", 240_000u64),
        ("m-3", "ps-3", 480_000u64),
    ] {
        let client_sess = core
            .sessions
            .register_session("default", &srv.id, item_id, "src-1", session_id);
        let res = core
            .report_playback_event(PlaybackEventInput {
                client_session_id: Some(client_sess),
                server_id: Some(srv.id.clone()),
                item_id: item_id.into(),
                media_source_id: "src-1".into(),
                play_session_id: session_id.into(),
                kind: PlaybackEventKind::Stopped,
                position_ms: pos_ms,
                is_paused: true,
            })
            .await
            .unwrap();
        assert_eq!(res, PlaybackReportResult::QueuedOffline);
    }
    assert_eq!(core.get_offline_queue_count().await.unwrap(), 3);

    // First flush while remote progress lookup fails (503): must conservatively keep all 3 queued, 0 sent.
    fail_reports.store(false, Ordering::SeqCst);
    fail_remote_lookup.store(true, Ordering::SeqCst);
    let conservative = core.flush_offline_playback_events().await.unwrap();
    assert_eq!(conservative.sent_count, 0);
    assert_eq!(conservative.dropped_count, 0);
    assert_eq!(conservative.remaining_count, 3);
    assert_eq!(stopped_hits.load(Ordering::SeqCst), 0);

    // Remote lookup recovers: m-1 and m-2 must be skipped/dropped without overwriting remote,
    // while m-3 is replayed once.
    fail_remote_lookup.store(false, Ordering::SeqCst);
    lookup_hits.store(0, Ordering::SeqCst);
    let flush = core.flush_offline_playback_events().await.unwrap();
    assert_eq!(flush.sent_count, 1);
    assert_eq!(flush.dropped_count, 2);
    assert_eq!(flush.remaining_count, 0);
    assert!(!flush.auth_failed);
    assert_eq!(stopped_hits.load(Ordering::SeqCst), 1);
    assert_eq!(lookup_hits.load(Ordering::SeqCst), 3);

    // Stale local progress for skipped m-1 must also be cleared so Detail reflects remote 20:00.
    let detail_m1 = core.get_item_detail("m-1".into()).await.unwrap();
    assert_eq!(detail_m1.resume_position_ms, 1_200_000);

    let _ = std::fs::remove_dir_all(&tmp);
}

#[tokio::test]
async fn multi_user_profiles_isolate_servers_preferences_and_routes() {
    use axum::{
        routing::{get, post},
        Json, Router,
    };
    use serde_json::json;
    use tokio::net::TcpListener;

    let app = Router::new()
        .route(
            "/System/Info/Public",
            get(|| async {
                Json(json!({"Id": "srv-prof-1", "ServerName": "Family Emby", "Version": "4.8.10"}))
            }),
        )
        .route(
            "/Users/AuthenticateByName",
            post(|| async {
                Json(json!({
                    "AccessToken": "tok-secret-never-export",
                    "ServerId": "srv-prof-1",
                    "User": {"Id": "u-family", "Name": "alice"}
                }))
            }),
        );

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move {
        axum::serve(listener, app).await.unwrap();
    });

    let tmp = std::env::temp_dir().join(format!(
        "frama-profiles-test-{}-{}",
        std::process::id(),
        now_epoch_secs()
    ));
    let _ = std::fs::remove_dir_all(&tmp);
    let core = EmbyCore::new(
        tmp.to_string_lossy().into_owned(),
        DeviceInfo {
            client_name: "Frama".into(),
            device_name: "Sony TV".into(),
            device_id: "device-secret-id-xyz".into(),
            app_version: core_version(),
        },
    )
    .unwrap();

    // Default profile logs into server and sets custom preferences.
    let srv_default = core
        .add_and_login_server(ServerLoginInput {
            server_kind: ServerKind::Emby,
            server_url: format!("http://{addr}"),
            username: "alice".into(),
            password: "pw".into(),
            display_name: Some("客厅主服".into()),
            proxy_url: None,
        })
        .await
        .unwrap();
    core.save_app_preferences(AppPreferences {
        default_buffer_preset: "high_bitrate".into(),
        auto_play_next_episode: true,
        auto_skip_intro: true,
        subtitle_scale: 1.35,
        subtitle_bottom_padding: 0.12,
        subtitle_style_preset: "yellow_outline".into(),
        enable_ass_libass: false,
        enable_local_media_relay: true,
        enable_auto_frame_rate: true,
        update_source_url: None,
        auto_check_update: true,
    })
    .await
    .unwrap();

    // Create & switch to Kids profile: zero servers and default preferences (strict isolation).
    let kids = core.create_profile("儿童空间".into()).await.unwrap();
    assert!(!kids.is_active);
    let switched = core.switch_profile(kids.id.clone()).await.unwrap();
    assert!(switched.is_active);
    assert!(core.list_servers().await.unwrap().is_empty());
    let kids_prefs = core.get_app_preferences().await.unwrap();
    assert_eq!(kids_prefs.default_buffer_preset, "standard");
    assert!(!kids_prefs.auto_skip_intro);

    // Kids profile can log into the same Emby server without colliding primary key with default profile.
    let srv_kids = core
        .add_and_login_server(ServerLoginInput {
            server_kind: ServerKind::Emby,
            server_url: format!("http://{addr}"),
            username: "alice".into(),
            password: "pw".into(),
            display_name: Some("儿童影视".into()),
            proxy_url: None,
        })
        .await
        .unwrap();
    assert_ne!(srv_kids.id, srv_default.id);
    assert!(srv_kids.id.starts_with(&format!("p:{}:", kids.id)));

    // Multi-route probe works properly even with profile-prefixed server ID.
    let probes = core
        .probe_server_endpoints(srv_kids.id.clone())
        .await
        .unwrap();
    assert_eq!(probes.len(), 1);
    assert!(probes[0].reachable);
    assert!(probes[0].server_id_matched);

    // Deleting active Kids profile returns to Default profile and restores its isolated server & preferences.
    core.delete_profile(kids.id).await.unwrap();
    let profiles_after = core.list_profiles().await.unwrap();
    assert_eq!(profiles_after.len(), 1);
    assert_eq!(profiles_after[0].id, "default");
    assert!(profiles_after[0].is_active);
    let restored_servers = core.list_servers().await.unwrap();
    assert_eq!(restored_servers.len(), 1);
    assert_eq!(restored_servers[0].id, srv_default.id);
    let restored_prefs = core.get_app_preferences().await.unwrap();
    assert_eq!(restored_prefs.default_buffer_preset, "high_bitrate");
    assert!(restored_prefs.auto_skip_intro);

    let _ = std::fs::remove_dir_all(&tmp);
}

#[tokio::test]
async fn encrypted_config_transfer_roundtrip_merges_routes_rejects_tampering_and_strips_secrets() {
    use axum::{
        routing::{get, post},
        Json, Router,
    };
    use serde_json::json;
    use tokio::net::TcpListener;

    let app = Router::new()
        .route(
            "/System/Info/Public",
            get(|| async {
                Json(json!({"Id": "srv-xfer-1", "ServerName": "Home Emby", "Version": "4.8.10"}))
            }),
        )
        .route(
            "/Users/AuthenticateByName",
            post(|| async {
                Json(json!({
                    "AccessToken": "SUPER_SECRET_TOKEN_999",
                    "ServerId": "srv-xfer-1",
                    "User": {"Id": "u-1", "Name": "demo-user"}
                }))
            }),
        );

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move {
        axum::serve(listener, app).await.unwrap();
    });

    let tmp_src = std::env::temp_dir().join(format!(
        "frama-xfer-src-{}-{}",
        std::process::id(),
        now_epoch_secs()
    ));
    let tmp_dst = std::env::temp_dir().join(format!(
        "frama-xfer-dst-{}-{}",
        std::process::id(),
        now_epoch_secs()
    ));
    let _ = std::fs::remove_dir_all(&tmp_src);
    let _ = std::fs::remove_dir_all(&tmp_dst);

    let src = EmbyCore::new(
        tmp_src.to_string_lossy().into_owned(),
        DeviceInfo {
            client_name: "Frama".into(),
            device_name: "Sony TV".into(),
            device_id: "UNIQUE_DEVICE_ID_NEVER_COPY".into(),
            app_version: core_version(),
        },
    )
    .unwrap();

    let srv = src
        .add_and_login_server(ServerLoginInput {
            server_kind: ServerKind::Emby,
            server_url: format!("http://{addr}"),
            username: "demo-user".into(),
            password: "MY_SECRET_PASSWORD".into(),
            display_name: Some("客厅主服".into()),
            proxy_url: None,
        })
        .await
        .unwrap();
    src.add_server_endpoint(
        srv.id.clone(),
        "内网直连".into(),
        "http://192.168.1.10:8096".into(),
    )
    .await
    .unwrap();
    src.save_app_preferences(AppPreferences {
        default_buffer_preset: "high_bitrate".into(),
        auto_play_next_episode: false,
        auto_skip_intro: true,
        subtitle_scale: 1.4,
        subtitle_bottom_padding: 0.14,
        subtitle_style_preset: "shadow_box".into(),
        enable_ass_libass: false,
        enable_local_media_relay: false,
        enable_auto_frame_rate: true,
        update_source_url: Some("https://mirror.example.com/".into()),
        auto_check_update: true,
    })
    .await
    .unwrap();

    // Weak passphrase must be rejected.
    assert!(src.export_encrypted_config("12345".into()).await.is_err());

    let bundle = src
        .export_encrypted_config("FramaPass2026".into())
        .await
        .unwrap();
    assert!(bundle.starts_with("FRAMA-CFG-V1:"));
    // Secrets must NEVER appear in the serialized bundle.
    assert!(!bundle.contains("SUPER_SECRET_TOKEN_999"));
    assert!(!bundle.contains("MY_SECRET_PASSWORD"));
    assert!(!bundle.contains("UNIQUE_DEVICE_ID_NEVER_COPY"));

    // Import into a brand-new device: wrong passphrase and tampered payload must both fail.
    let dst = EmbyCore::new(
        tmp_dst.to_string_lossy().into_owned(),
        DeviceInfo {
            client_name: "Frama".into(),
            device_name: "TCL TV".into(),
            device_id: "TCL_DEVICE_ID_2".into(),
            app_version: core_version(),
        },
    )
    .unwrap();
    assert!(dst
        .import_encrypted_config(bundle.clone(), "WrongPass123".into())
        .await
        .is_err());
    let mut tampered = bundle.clone();
    tampered.push('A');
    assert!(dst
        .import_encrypted_config(tampered, "FramaPass2026".into())
        .await
        .is_err());

    // Valid import on fresh device: applies preferences and returns server bookmark as pending_servers
    // (never injects fake tokens or copies device identity).
    let report = dst
        .import_encrypted_config(bundle.clone(), "FramaPass2026".into())
        .await
        .unwrap();
    assert!(report.preferences_applied);
    assert_eq!(report.merged_route_count, 0);
    assert_eq!(report.pending_servers.len(), 1);
    assert_eq!(report.pending_servers[0].name, "客厅主服");
    assert_eq!(report.pending_servers[0].username, "demo-user");
    assert!(report.pending_servers[0]
        .endpoint_urls
        .iter()
        .any(|u| u.contains("192.168.1.10:8096")));
    assert!(dst.list_servers().await.unwrap().is_empty());

    let dst_prefs = dst.get_app_preferences().await.unwrap();
    assert_eq!(dst_prefs.default_buffer_preset, "high_bitrate");
    assert!(!dst_prefs.auto_play_next_episode);
    assert!(dst_prefs.auto_skip_intro);
    assert_eq!(dst_prefs.subtitle_style_preset, "shadow_box");
    assert_eq!(
        dst_prefs.update_source_url.as_deref(),
        Some("https://mirror.example.com/")
    );

    // Once user authenticates that server on dst, re-importing merges extra backup routes cleanly
    // without touching the freshly minted token.
    let dst_srv = dst
        .add_and_login_server(ServerLoginInput {
            server_kind: ServerKind::Emby,
            server_url: format!("http://{addr}"),
            username: "demo-user".into(),
            password: "pw".into(),
            display_name: None,
            proxy_url: None,
        })
        .await
        .unwrap();
    let merge_report = dst
        .import_encrypted_config(bundle, "FramaPass2026".into())
        .await
        .unwrap();
    assert_eq!(merge_report.merged_route_count, 1);
    assert!(merge_report.pending_servers.is_empty());
    let routes = dst.list_server_endpoints(dst_srv.id).await.unwrap();
    assert!(routes
        .iter()
        .any(|r| r.base_url.contains("192.168.1.10:8096")));

    let _ = std::fs::remove_dir_all(&tmp_src);
    let _ = std::fs::remove_dir_all(&tmp_dst);
}

#[tokio::test]
async fn audit_p0_profile_isolation_blocks_cross_profile_routes_offline_flush_and_late_events() {
    use axum::{
        http::StatusCode,
        routing::{get, post},
        Json, Router,
    };
    use serde_json::json;
    use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
    use tokio::net::TcpListener;

    let fail_reports = Arc::new(AtomicBool::new(true));
    let stopped_hits_a = Arc::new(AtomicUsize::new(0));
    let stopped_hits_b = Arc::new(AtomicUsize::new(0));

    let fail_a = fail_reports.clone();
    let hits_a = stopped_hits_a.clone();
    let app_a = Router::new()
        .route(
            "/System/Info/Public",
            get(|| async {
                Json(json!({"Id": "srv-a", "ServerName": "A Emby", "Version": "4.8.10"}))
            }),
        )
        .route(
            "/Users/AuthenticateByName",
            post(|| async {
                Json(json!({
                    "AccessToken": "tok-a",
                    "ServerId": "srv-a",
                    "User": {"Id": "ua", "Name": "alice"}
                }))
            }),
        )
        .route(
            "/Users/ua/Items/m-1",
            get(|| async {
                Json(json!({
                    "Id": "m-1",
                    "Name": "Movie A",
                    "Type": "Movie",
                    "RunTimeTicks": 36_000_000_000u64,
                    "UserData": {"PlaybackPositionTicks": 0, "Played": false}
                }))
            }),
        )
        .route(
            "/Items/m-1/PlaybackInfo",
            post(|| async {
                Json(json!({
                    "PlaySessionId": "ps-a-1",
                    "MediaSources": [{
                        "Id": "src-a",
                        "Name": "4K",
                        "SupportsDirectPlay": true,
                        "SupportsDirectStream": true,
                        "DirectStreamUrl": "/Videos/m-1/stream?Static=true",
                        "MediaStreams": []
                    }]
                }))
            }),
        )
        .route(
            "/Sessions/Playing/Stopped",
            post(move || {
                let fail = fail_a.clone();
                let hits = hits_a.clone();
                async move {
                    if fail.load(Ordering::SeqCst) {
                        StatusCode::SERVICE_UNAVAILABLE
                    } else {
                        hits.fetch_add(1, Ordering::SeqCst);
                        StatusCode::NO_CONTENT
                    }
                }
            }),
        );

    let hits_b = stopped_hits_b.clone();
    let app_b = Router::new()
        .route(
            "/System/Info/Public",
            get(|| async {
                Json(json!({"Id": "srv-b", "ServerName": "B Emby", "Version": "4.8.10"}))
            }),
        )
        .route(
            "/Users/AuthenticateByName",
            post(|| async {
                Json(json!({
                    "AccessToken": "tok-b",
                    "ServerId": "srv-b",
                    "User": {"Id": "ub", "Name": "bob"}
                }))
            }),
        )
        .route(
            "/Sessions/Playing/Stopped",
            post(move || {
                let hits = hits_b.clone();
                async move {
                    hits.fetch_add(1, Ordering::SeqCst);
                    StatusCode::NO_CONTENT
                }
            }),
        );

    let listener_a = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr_a = listener_a.local_addr().unwrap();
    tokio::spawn(async move {
        axum::serve(listener_a, app_a).await.unwrap();
    });

    let listener_b = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr_b = listener_b.local_addr().unwrap();
    tokio::spawn(async move {
        axum::serve(listener_b, app_b).await.unwrap();
    });

    let tmp = std::env::temp_dir().join(format!(
        "frama-audit-p0-{}-{}",
        std::process::id(),
        now_epoch_secs()
    ));
    let _ = std::fs::remove_dir_all(&tmp);
    let core = EmbyCore::new(
        tmp.to_string_lossy().into_owned(),
        DeviceInfo {
            client_name: "Frama".into(),
            device_name: "Sony TV".into(),
            device_id: "sony-p0".into(),
            app_version: core_version(),
        },
    )
    .unwrap();

    // Profile A logs in, adds backup route, resolves playback (capturing server_id), and queues offline Stopped.
    let srv_a = core
        .add_and_login_server(ServerLoginInput {
            server_kind: ServerKind::Emby,
            server_url: format!("http://{addr_a}"),
            username: "alice".into(),
            password: "pw".into(),
            display_name: None,
            proxy_url: None,
        })
        .await
        .unwrap();
    let routes_a = core
        .add_server_endpoint(
            srv_a.id.clone(),
            "备用".into(),
            "http://10.0.0.2:8096".into(),
        )
        .await
        .unwrap();
    let backup_ep_id = routes_a.iter().find(|r| !r.is_active_url).unwrap().id;

    let plan_a = core.resolve_playback("m-1".into(), None).await.unwrap();
    assert_eq!(plan_a.server_id, srv_a.id);
    assert_eq!(plan_a.auth_context.server_id, srv_a.id);
    assert!(plan_a.auth_context.authorization_header.contains("tok-a"));
    // Issue a second registered session for Profile A BEFORE switching to Profile B
    // (simulating an active session whose late STOPPED arrives after user switches profile).
    let plan_a_late = core.resolve_playback("m-1".into(), None).await.unwrap();
    assert_ne!(plan_a.client_session_id, plan_a_late.client_session_id);
    assert_eq!(plan_a.play_session_id, plan_a_late.play_session_id);

    let queued = core
        .report_playback_event(PlaybackEventInput {
            client_session_id: Some(plan_a.client_session_id.clone()),
            server_id: Some(plan_a.server_id.clone()),
            item_id: "m-1".into(),
            media_source_id: plan_a.media_source_id.clone(),
            play_session_id: plan_a.play_session_id.clone(),
            kind: PlaybackEventKind::Stopped,
            position_ms: 300_000,
            is_paused: true,
        })
        .await
        .unwrap();
    assert_eq!(queued, PlaybackReportResult::QueuedOffline);
    assert_eq!(core.get_offline_queue_count().await.unwrap(), 1);

    // Switch to Profile B and login Server B.
    let prof_b = core.create_profile("成员B".into()).await.unwrap();
    core.switch_profile(prof_b.id.clone()).await.unwrap();
    let srv_b = core
        .add_and_login_server(ServerLoginInput {
            server_kind: ServerKind::Emby,
            server_url: format!("http://{addr_b}"),
            username: "bob".into(),
            password: "pw".into(),
            display_name: None,
            proxy_url: None,
        })
        .await
        .unwrap();

    // P0-1: Profile B MUST be rejected on every route API using Profile A's server_id,
    // and cannot delete Profile A's endpoint_id even using Profile B's server_id.
    assert!(core.list_server_endpoints(srv_a.id.clone()).await.is_err());
    assert!(core
        .add_server_endpoint(
            srv_a.id.clone(),
            "入侵".into(),
            "http://10.0.0.9:8096".into()
        )
        .await
        .is_err());
    assert!(core
        .remove_server_endpoint(srv_a.id.clone(), backup_ep_id)
        .await
        .is_err());
    assert!(core
        .remove_server_endpoint(srv_b.id.clone(), backup_ep_id)
        .await
        .is_err());
    assert!(core.probe_server_endpoints(srv_a.id.clone()).await.is_err());
    assert!(core
        .select_server_endpoint(srv_a.id.clone(), format!("http://{addr_a}"))
        .await
        .is_err());

    // P0-2: Network recovers while in Profile B; flush MUST NOT upload or drop Profile A's queue.
    fail_reports.store(false, Ordering::SeqCst);
    assert_eq!(core.get_offline_queue_count().await.unwrap(), 0);
    let flush_b = core.flush_offline_playback_events().await.unwrap();
    assert_eq!(flush_b.sent_count, 0);
    assert_eq!(flush_b.dropped_count, 0);
    assert_eq!(flush_b.remaining_count, 0);
    assert_eq!(stopped_hits_a.load(Ordering::SeqCst), 0);

    // P0-02: Forged / unregistered / missing bindings MUST ALL be rejected (never routed to Server A or B).
    for forged in [
        PlaybackEventInput {
            client_session_id: Some("forged-session-id".into()),
            server_id: Some(plan_a.server_id.clone()),
            item_id: "m-1".into(),
            media_source_id: plan_a.media_source_id.clone(),
            play_session_id: plan_a.play_session_id.clone(),
            kind: PlaybackEventKind::Stopped,
            position_ms: 420_000,
            is_paused: true,
        },
        PlaybackEventInput {
            client_session_id: None,
            server_id: None,
            item_id: "m-1".into(),
            media_source_id: plan_a.media_source_id.clone(),
            play_session_id: plan_a.play_session_id.clone(),
            kind: PlaybackEventKind::Stopped,
            position_ms: 420_000,
            is_paused: true,
        },
        PlaybackEventInput {
            client_session_id: Some(plan_a_late.client_session_id.clone()),
            server_id: Some(srv_b.id.clone()),
            item_id: "m-1".into(),
            media_source_id: plan_a_late.media_source_id.clone(),
            play_session_id: plan_a_late.play_session_id.clone(),
            kind: PlaybackEventKind::Stopped,
            position_ms: 420_000,
            is_paused: true,
        },
    ] {
        let res = core.report_playback_event(forged).await.unwrap();
        assert_eq!(res, PlaybackReportResult::IgnoredDuplicate);
    }
    assert_eq!(stopped_hits_a.load(Ordering::SeqCst), 0);
    assert_eq!(stopped_hits_b.load(Ordering::SeqCst), 0);

    // Switching back to Profile A still sees its endpoint & pending offline event intact and flushes cleanly.
    core.switch_profile("default".into()).await.unwrap();
    let routes_a_after = core.list_server_endpoints(srv_a.id.clone()).await.unwrap();
    assert!(routes_a_after.iter().any(|r| r.id == backup_ep_id));
    assert_eq!(core.get_offline_queue_count().await.unwrap(), 1);
    let flush_a = core.flush_offline_playback_events().await.unwrap();
    assert_eq!(flush_a.sent_count, 1);
    assert_eq!(flush_a.remaining_count, 0);
    assert_eq!(stopped_hits_a.load(Ordering::SeqCst), 1);

    // P0-4 & P1-01: Switch back to Profile B and deliver a legitimate late STOPPED bound to
    // Profile A's second registered session (sharing remote play_session_id "ps-a" with plan_a!):
    // MUST succeed against Server A ONLY and NEVER be terminated by plan_a's prior STOPPED.
    core.switch_profile(prof_b.id.clone()).await.unwrap();
    let late_res = core
        .report_playback_event(PlaybackEventInput {
            client_session_id: Some(plan_a_late.client_session_id.clone()),
            server_id: Some(plan_a_late.server_id.clone()),
            item_id: "m-1".into(),
            media_source_id: plan_a_late.media_source_id.clone(),
            play_session_id: plan_a_late.play_session_id.clone(),
            kind: PlaybackEventKind::Stopped,
            position_ms: 420_000,
            is_paused: true,
        })
        .await
        .unwrap();
    assert_eq!(late_res, PlaybackReportResult::Sent);
    assert_eq!(stopped_hits_b.load(Ordering::SeqCst), 0);
    assert_eq!(stopped_hits_a.load(Ordering::SeqCst), 2);

    // Event bound to a deleted server_id is ignored safely rather than falling back to active server.
    let deleted_srv_ev = core
        .report_playback_event(PlaybackEventInput {
            client_session_id: Some(plan_a_late.client_session_id.clone()),
            server_id: Some("deleted-server-id".into()),
            item_id: "m-1".into(),
            media_source_id: "src-a".into(),
            play_session_id: "ps-deleted".into(),
            kind: PlaybackEventKind::Stopped,
            position_ms: 500_000,
            is_paused: true,
        })
        .await
        .unwrap();
    assert_eq!(deleted_srv_ev, PlaybackReportResult::IgnoredDuplicate);

    let _ = std::fs::remove_dir_all(&tmp);
}

#[tokio::test]
async fn audit_p1_missing_userdata_retains_queue_and_transfer_verifies_plaintext_and_strict_matching(
) {
    use axum::{
        http::StatusCode,
        routing::{get, post},
        Json, Router,
    };
    use serde_json::json;
    use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
    use tokio::net::TcpListener;

    let fail_reports = Arc::new(AtomicBool::new(true));
    let stopped_hits = Arc::new(AtomicUsize::new(0));
    let fail_r = fail_reports.clone();
    let hits_r = stopped_hits.clone();

    let app = Router::new()
        .route(
            "/System/Info/Public",
            get(|| async {
                Json(json!({"Id": "srv-p1", "ServerName": "P1 Emby", "Version": "4.8.10"}))
            }),
        )
        .route(
            "/Users/AuthenticateByName",
            post(|| async {
                Json(json!({
                    "AccessToken": "SECRET_PLAIN_TOKEN_XYZ",
                    "ServerId": "srv-p1",
                    "User": {"Id": "u-p1", "Name": "alice"}
                }))
            }),
        )
        // Return HTTP 200 WITHOUT UserData field -> must be treated as RemoteProgressState::Unknown!
        .route(
            "/Users/u-p1/Items/m-unknown",
            get(|| async {
                Json(json!({
                    "Id": "m-unknown",
                    "Name": "Missing UserData Movie",
                    "Type": "Movie",
                    "RunTimeTicks": 36_000_000_000u64
                }))
            }),
        )
        .route(
            "/Sessions/Playing/Stopped",
            post(move || {
                let fail = fail_r.clone();
                let hits = hits_r.clone();
                async move {
                    if fail.load(Ordering::SeqCst) {
                        StatusCode::SERVICE_UNAVAILABLE
                    } else {
                        hits.fetch_add(1, Ordering::SeqCst);
                        StatusCode::NO_CONTENT
                    }
                }
            }),
        );

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move {
        axum::serve(listener, app).await.unwrap();
    });

    let tmp = std::env::temp_dir().join(format!(
        "frama-audit-p1-{}-{}",
        std::process::id(),
        now_epoch_secs()
    ));
    let _ = std::fs::remove_dir_all(&tmp);
    let core = EmbyCore::new(
        tmp.to_string_lossy().into_owned(),
        DeviceInfo {
            client_name: "Frama".into(),
            device_name: "Sony TV".into(),
            device_id: "SECRET_DEVICE_ID_XYZ".into(),
            app_version: core_version(),
        },
    )
    .unwrap();

    let srv = core
        .add_and_login_server(ServerLoginInput {
            server_kind: ServerKind::Emby,
            server_url: format!("http://{addr}"),
            username: "alice".into(),
            password: "SECRET_PASSWORD_XYZ".into(),
            display_name: Some("P1主服".into()),
            proxy_url: None,
        })
        .await
        .unwrap();
    core.save_app_preferences(AppPreferences {
        default_buffer_preset: "high_bitrate".into(),
        auto_play_next_episode: true,
        auto_skip_intro: false,
        subtitle_scale: 1.0,
        subtitle_bottom_padding: 0.07,
        subtitle_style_preset: "outline".into(),
        enable_ass_libass: true,
        enable_local_media_relay: true,
        enable_auto_frame_rate: false,
        update_source_url: Some("https://ota.example.com/update.json?token=LEAK_OTA_999".into()),
        auto_check_update: true,
    })
    .await
    .unwrap();

    // P1-3: Offline event whose remote item omits UserData must conservatively stay queued (0 sent, 0 dropped).
    let sess_unknown =
        core.sessions
            .register_session("default", &srv.id, "m-unknown", "src-1", "ps-unknown");
    let q = core
        .report_playback_event(PlaybackEventInput {
            client_session_id: Some(sess_unknown),
            server_id: Some(srv.id.clone()),
            item_id: "m-unknown".into(),
            media_source_id: "src-1".into(),
            play_session_id: "ps-unknown".into(),
            kind: PlaybackEventKind::Stopped,
            position_ms: 180_000,
            is_paused: true,
        })
        .await
        .unwrap();
    assert_eq!(q, PlaybackReportResult::QueuedOffline);
    fail_reports.store(false, Ordering::SeqCst);
    let flush = core.flush_offline_playback_events().await.unwrap();
    assert_eq!(flush.sent_count, 0);
    assert_eq!(flush.dropped_count, 0);
    assert_eq!(flush.remaining_count, 1);
    assert_eq!(stopped_hits.load(Ordering::SeqCst), 0);

    // P2-5 & P1-7: Verify DECRYPTED plaintext JSON strictly excludes tokens, passwords, device_id, and sensitive OTA query.
    let bundle = core
        .export_encrypted_config("AuditPass2026".into())
        .await
        .unwrap();
    let decrypted_json =
        crate::transfer::inspect_decrypted_snapshot_json(&bundle, "AuditPass2026").unwrap();
    assert!(!decrypted_json.contains("SECRET_PLAIN_TOKEN_XYZ"));
    assert!(!decrypted_json.contains("SECRET_PASSWORD_XYZ"));
    assert!(!decrypted_json.contains("SECRET_DEVICE_ID_XYZ"));
    assert!(!decrypted_json.contains("LEAK_OTA_999"));
    assert!(!decrypted_json.contains("access_token"));
    assert!(!decrypted_json.contains("auth_extra"));

    // P1-7: Importing a crafted payload with unknown backend kind, userinfo URL, and blank username:
    // - Unknown backend ("kodi") is skipped (never mapped to Emby)
    // - URL with embedded user:pass@host is rejected
    // - Blank username does NOT merge into alice's existing server; goes to pending_servers instead
    // - Existing device update_source_url is NOT overwritten by imported update_source_url
    let crafted_json = json!({
        "schema_version": 1,
        "exported_at": 1700000000,
        "profile_name": "来源设备",
        "preferences": {
            "default_buffer_preset": "fast_start",
            "auto_play_next_episode": true,
            "auto_skip_intro": true,
            "subtitle_scale": 1.2,
            "subtitle_bottom_padding": 0.1,
            "subtitle_style_preset": "outline",
            "update_source_url": "https://other.mirror.example/"
        },
        "servers": [
            {
                "server_kind": "kodi_unknown",
                "name": "Unknown",
                "base_url": format!("http://{addr}/"),
                "username": "alice",
                "endpoints": []
            },
            {
                "server_kind": "emby",
                "name": "CredLeak",
                "base_url": format!("http://alice:secret@{addr}/"),
                "username": "alice",
                "endpoints": []
            },
            {
                "server_kind": "emby",
                "name": "BlankUser",
                "base_url": format!("http://{addr}/"),
                "username": "",
                "endpoints": [{"label": "evil", "base_url": "http://10.9.9.9:8096/"}]
            }
        ]
    })
    .to_string();
    let crafted_bundle =
        crate::transfer::seal_raw_snapshot_json_for_test(&crafted_json, "AuditPass2026").unwrap();
    let report = core
        .import_encrypted_config(crafted_bundle, "AuditPass2026".into())
        .await
        .unwrap();
    assert_eq!(report.merged_route_count, 0);
    assert_eq!(report.pending_servers.len(), 1);
    assert_eq!(report.pending_servers[0].name, "BlankUser");
    // Alice's server routes must NOT contain 10.9.9.9
    let alice_routes = core.list_server_endpoints(srv.id.clone()).await.unwrap();
    assert!(!alice_routes.iter().any(|r| r.base_url.contains("10.9.9.9")));
    // Existing update_source_url on this device must be preserved
    let prefs_after = core.get_app_preferences().await.unwrap();
    assert_eq!(
        prefs_after.update_source_url.as_deref(),
        Some("https://ota.example.com/update.json?token=LEAK_OTA_999")
    );

    let _ = std::fs::remove_dir_all(&tmp);
}

#[tokio::test]
async fn audit_p0_login_profile_swap_is_rejected_without_leaking_credentials_to_new_profile() {
    use axum::{
        routing::{get, post},
        Json, Router,
    };
    use serde_json::json;
    use std::time::Duration;
    use tokio::net::TcpListener;
    use tokio::sync::Notify;

    let auth_entered = Arc::new(Notify::new());
    let release_auth = Arc::new(Notify::new());
    let entered_r = auth_entered.clone();
    let release_r = release_auth.clone();

    let app = Router::new()
        .route(
            "/System/Info/Public",
            get(|| async {
                Json(json!({"Id": "srv-slow", "ServerName": "Slow Emby", "Version": "4.8.10"}))
            }),
        )
        .route(
            "/Users/AuthenticateByName",
            post(move || {
                let entered = entered_r.clone();
                let release = release_r.clone();
                async move {
                    entered.notify_one();
                    let _ = tokio::time::timeout(Duration::from_secs(3), release.notified()).await;
                    Json(json!({
                        "AccessToken": "TOK_PROFILE_A_ONLY",
                        "ServerId": "srv-slow",
                        "User": {"Id": "u-a", "Name": "alice"}
                    }))
                }
            }),
        );

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move {
        axum::serve(listener, app).await.unwrap();
    });

    let tmp = std::env::temp_dir().join(format!(
        "frama-audit-login-race-{}-{}",
        std::process::id(),
        now_epoch_secs()
    ));
    let _ = std::fs::remove_dir_all(&tmp);
    let core = EmbyCore::new(
        tmp.to_string_lossy().into_owned(),
        DeviceInfo {
            client_name: "Frama".into(),
            device_name: "TV".into(),
            device_id: "dev-race".into(),
            app_version: core_version(),
        },
    )
    .unwrap();

    let prof_b = core.create_profile("成员B".into()).await.unwrap();
    assert_eq!(core.store.get_active_profile().unwrap().id, "default");

    let core_for_login = Arc::clone(&core);
    let login_task = tokio::spawn(async move {
        core_for_login
            .add_and_login_server(ServerLoginInput {
                server_kind: ServerKind::Emby,
                server_url: format!("http://{addr}"),
                username: "alice".into(),
                password: "pw".into(),
                display_name: Some("Alice Server".into()),
                proxy_url: None,
            })
            .await
    });

    // Wait until login network call is in flight, then switch active profile to B and release HTTP response.
    auth_entered.notified().await;
    core.switch_profile(prof_b.id.clone()).await.unwrap();
    release_auth.notify_one();

    let login_res = login_task.await.unwrap();
    assert!(
        login_res.is_err(),
        "In-flight login captured for default profile MUST fail after switching to Profile B"
    );
    // Neither Profile B nor default should have received leaked credentials.
    assert!(core.list_servers().await.unwrap().is_empty());
    core.switch_profile("default".into()).await.unwrap();
    assert!(core.list_servers().await.unwrap().is_empty());

    // P1-04: Both pre-write snapshot read and write transaction reject if active profile swapped after capture.
    let swap_snap_err = core.store.export_profile_transfer_snapshot_for_profile(
        &prof_b.id,
        crate::routing::PROFILE_PREFERENCE_KEYS,
        crate::routing::SETTING_UPDATE_SOURCE_URL,
    );
    assert!(
        swap_snap_err.is_err(),
        "Transfer snapshot read MUST fail when active profile switched during decryption"
    );
    let swap_import_err = core.store.import_profile_transfer_in_tx(
        &prof_b.id,
        &[("default_buffer_preset", "fast_start")],
        "update_source_url",
        None,
        &[],
        &[],
        now_epoch_secs(),
    );
    assert!(
        swap_import_err.is_err(),
        "Transfer import write transaction MUST fail and roll back when active profile does not match snapshot"
    );

    let _ = std::fs::remove_dir_all(&tmp);
}

#[tokio::test]
async fn audit_p1_restarted_core_preserves_prior_persisted_offline_events_across_same_item_playback(
) {
    use axum::{
        http::StatusCode,
        routing::{get, post},
        Json, Router,
    };
    use serde_json::json;
    use std::sync::atomic::{AtomicBool, Ordering};
    use tokio::net::TcpListener;

    let fail_reports = Arc::new(AtomicBool::new(true));
    let fail_start = fail_reports.clone();
    let fail_stop = fail_reports.clone();

    let app = Router::new()
        .route(
            "/System/Info/Public",
            get(|| async {
                Json(
                    json!({"Id": "srv-restart", "ServerName": "Restart Emby", "Version": "4.8.10"}),
                )
            }),
        )
        .route(
            "/Users/AuthenticateByName",
            post(|| async {
                Json(json!({
                    "AccessToken": "tok-restart",
                    "ServerId": "srv-restart",
                    "User": {"Id": "u-r", "Name": "alice"}
                }))
            }),
        )
        .route(
            "/Users/u-r/Items/m-1",
            get(|| async {
                Json(json!({
                    "Id": "m-1",
                    "Name": "Restart Movie",
                    "Type": "Movie",
                    "RunTimeTicks": 36_000_000_000u64,
                    "UserData": {"PlaybackPositionTicks": 0, "Played": false}
                }))
            }),
        )
        .route(
            "/Items/m-1/PlaybackInfo",
            post(|| async {
                Json(json!({
                    "PlaySessionId": "ps-reused-across-restart",
                    "MediaSources": [{
                        "Id": "src-1",
                        "Name": "4K",
                        "Container": "mkv",
                        "SupportsDirectPlay": true,
                        "SupportsDirectStream": true,
                        "RunTimeTicks": 36_000_000_000u64,
                        "MediaStreams": []
                    }]
                }))
            }),
        )
        .route(
            "/Sessions/Playing",
            post(move || {
                let fail = fail_start.clone();
                async move {
                    if fail.load(Ordering::SeqCst) {
                        StatusCode::SERVICE_UNAVAILABLE
                    } else {
                        StatusCode::NO_CONTENT
                    }
                }
            }),
        )
        .route(
            "/Sessions/Playing/Stopped",
            post(move || {
                let fail = fail_stop.clone();
                async move {
                    if fail.load(Ordering::SeqCst) {
                        StatusCode::SERVICE_UNAVAILABLE
                    } else {
                        StatusCode::NO_CONTENT
                    }
                }
            }),
        );

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move {
        axum::serve(listener, app).await.unwrap();
    });

    let tmp = std::env::temp_dir().join(format!(
        "frama-audit-restart-sess-{}-{}",
        std::process::id(),
        now_epoch_secs()
    ));
    let _ = std::fs::remove_dir_all(&tmp);
    let data_dir = tmp.to_string_lossy().into_owned();
    let dev = DeviceInfo {
        client_name: "Frama".into(),
        device_name: "TV".into(),
        device_id: "dev-restart".into(),
        app_version: core_version(),
    };

    // Boot 1: Resolve playback and queue an offline STOPPED event into persistent SQLite, then drop Core.
    let boot1_client_session_id = {
        let core1 = EmbyCore::new(data_dir.clone(), dev.clone()).unwrap();
        core1
            .add_and_login_server(ServerLoginInput {
                server_kind: ServerKind::Emby,
                server_url: format!("http://{addr}"),
                username: "alice".into(),
                password: "pw".into(),
                display_name: None,
                proxy_url: None,
            })
            .await
            .unwrap();
        let plan1 = core1.resolve_playback("m-1".into(), None).await.unwrap();
        let res1 = core1
            .report_playback_event(PlaybackEventInput {
                client_session_id: Some(plan1.client_session_id.clone()),
                server_id: Some(plan1.server_id.clone()),
                item_id: "m-1".into(),
                media_source_id: plan1.media_source_id.clone(),
                play_session_id: plan1.play_session_id.clone(),
                kind: PlaybackEventKind::Stopped,
                position_ms: 600_000,
                is_paused: true,
            })
            .await
            .unwrap();
        assert_eq!(res1, PlaybackReportResult::QueuedOffline);
        assert_eq!(core1.get_offline_queue_count().await.unwrap(), 1);
        plan1.client_session_id
    };

    // Boot 2 (simulated app restart reopening the same SQLite database):
    // First playback of the same item & source MUST get a distinct `client_session_id`.
    let core2 = EmbyCore::new(data_dir, dev).unwrap();
    let plan2 = core2.resolve_playback("m-1".into(), None).await.unwrap();
    assert_ne!(
        boot1_client_session_id, plan2.client_session_id,
        "Restarted EmbyCore must allocate a globally unique client_session_id"
    );

    // Online START report for Boot 2 succeeds and invokes `prune_superseded_offline_events`:
    // MUST NOT delete Boot 1's persisted offline STOPPED event!
    fail_reports.store(false, Ordering::SeqCst);
    let start2 = core2
        .report_playback_event(PlaybackEventInput {
            client_session_id: Some(plan2.client_session_id.clone()),
            server_id: Some(plan2.server_id.clone()),
            item_id: "m-1".into(),
            media_source_id: plan2.media_source_id.clone(),
            play_session_id: plan2.play_session_id.clone(),
            kind: PlaybackEventKind::Start,
            position_ms: 0,
            is_paused: false,
        })
        .await
        .unwrap();
    assert_eq!(start2, PlaybackReportResult::Sent);
    assert_eq!(
        core2.get_offline_queue_count().await.unwrap(),
        1,
        "Boot 2 online report MUST NOT prune Boot 1's persisted offline STOPPED event"
    );

    // Boot 2 goes offline and queues its own STOPPED event: both sessions MUST coexist without overwriting.
    fail_reports.store(true, Ordering::SeqCst);
    let stop2 = core2
        .report_playback_event(PlaybackEventInput {
            client_session_id: Some(plan2.client_session_id.clone()),
            server_id: Some(plan2.server_id.clone()),
            item_id: "m-1".into(),
            media_source_id: plan2.media_source_id.clone(),
            play_session_id: plan2.play_session_id.clone(),
            kind: PlaybackEventKind::Stopped,
            position_ms: 900_000,
            is_paused: true,
        })
        .await
        .unwrap();
    assert_eq!(stop2, PlaybackReportResult::QueuedOffline);
    assert_eq!(
        core2.get_offline_queue_count().await.unwrap(),
        2,
        "Boot 1 and Boot 2 offline STOPPED events must remain isolated in persistent SQLite"
    );

    let _ = std::fs::remove_dir_all(&tmp);
}

#[tokio::test]
async fn fnos_continue_watching_poster_series_filter_episode_context_and_iso_playback() {
    use std::sync::Mutex;

    let item_list_requests = Arc::new(Mutex::new(Vec::<serde_json::Value>::new()));
    let list_req_r = item_list_requests.clone();

    let app = Router::new()
        .route(
            "/v/api/v1/sys/version",
            get(|| async {
                Json(serde_json::json!({
                    "code": 0,
                    "data": { "version": "0.9.10", "machine_id": "fnos-fix-01", "server_name": "飞牛回归测试" }
                }))
            }),
        )
        .route(
            "/v/api/v2/user/loginByPassword",
            post(|| async {
                Json(serde_json::json!({
                    "code": 0,
                    "data": { "token": "fnos-fix-tok", "user_guid": "fn-u-fix", "username": "admin", "secret": "fn-sec" }
                }))
            }),
        )
        .route(
            "/v/api/v1/mediadb/list",
            get(|| async {
                Json(serde_json::json!({
                    "code": 0,
                    "data": [
                        { "guid": "mdb-tv", "name": "剧集", "category": "tv", "poster": "/img/tv_lib.webp" },
                        { "guid": "mdb-mv", "name": "电影", "category": "movie", "poster": "/img/mv_lib.webp" }
                    ]
                }))
            }),
        )
        .route(
            "/v/api/v1/play/list",
            get(|| async {
                Json(serde_json::json!({
                    "code": 0,
                    "data": [
                        {
                            "guid": "fn-mv-1",
                            "ancestor_guid": "mdb-mv",
                            "title": "沙丘 2",
                            "type": "Movie",
                            "poster": "/img/dune2_poster.webp",
                            "douban_rating": "8.6",
                            "duration": 9960,
                            "ts": 1200
                        },
                        {
                            "guid": "fn-ep-1",
                            "ancestor_guid": "mdb-tv",
                            "parent_guid": "fn-sea-1",
                            "title": "第一集",
                            "tv_title": "三体",
                            "type": "Episode",
                            "tv_poster": "/img/three_body_poster.webp",
                            "still_path": "/img/three_body_ep1.webp",
                            "season_number": 1,
                            "episode_number": 1,
                            "duration": 2700,
                            "ts": 450
                        }
                    ]
                }))
            }),
        )
        .route(
            "/v/api/v1/item/list",
            post(move |Json(body): Json<serde_json::Value>| {
                let store = list_req_r.clone();
                async move {
                    store.lock().unwrap().push(body.clone());
                    let anc = body["ancestor_guid"].as_str().unwrap_or_default();
                    if anc == "mdb-tv" {
                        Json(serde_json::json!({
                            "code": 0,
                            "data": {
                                "total": 2,
                                "list": [
                                    {
                                        "guid": "fn-tv-1",
                                        "ancestor_guid": "mdb-tv",
                                        "title": "三体",
                                        "type": "TV",
                                        "poster": "/img/three_body_poster.webp",
                                        "ratings": { "douban": 8.7 }
                                    },
                                    {
                                        "guid": "fn-ep-1",
                                        "ancestor_guid": "mdb-tv",
                                        "tv_guid": "fn-tv-1",
                                        "parent_guid": "fn-sea-1",
                                        "title": "第一集",
                                        "type": "Episode"
                                    }
                                ]
                            }
                        }))
                    } else {
                        Json(serde_json::json!({
                            "code": 0,
                            "data": {
                                "total": 1,
                                "list": [
                                    {
                                        "guid": "fn-mv-1",
                                        "ancestor_guid": "mdb-mv",
                                        "title": "沙丘 2",
                                        "type": "Movie",
                                        "poster": "/img/dune2_poster.webp",
                                        "tmdb_score": 86
                                    }
                                ]
                            }
                        }))
                    }
                }
            }),
        )
        .route(
            "/v/api/v1/item/fn-mv-1",
            get(|| async {
                Json(serde_json::json!({
                    "code": 0,
                    "data": {
                        "guid": "fn-mv-1",
                        "ancestor_guid": "mdb-mv",
                        "title": "沙丘 2",
                        "type": "Movie",
                        "poster": "/img/dune2_poster.webp",
                        "douban_rating": 8.6,
                        "duration": 9960
                    }
                }))
            }),
        )
        .route(
            "/v/api/v1/item/fn-ep-1",
            get(|| async {
                Json(serde_json::json!({
                    "code": 0,
                    "data": {
                        "guid": "fn-ep-1",
                        "ancestor_guid": "mdb-tv",
                        "parent_guid": "fn-sea-1",
                        "title": "第一集",
                        "tv_title": "三体",
                        "type": "Episode",
                        "season_number": 1,
                        "episode_number": 1,
                        "duration": 2700
                    }
                }))
            }),
        )
        .route(
            "/v/api/v1/item/fn-sea-1",
            get(|| async {
                Json(serde_json::json!({
                    "code": 0,
                    "data": {
                        "guid": "fn-sea-1",
                        "parent_guid": "fn-tv-1",
                        "tv_guid": "fn-tv-1",
                        "title": "第 1 季",
                        "type": "Season",
                        "season_number": 1
                    }
                }))
            }),
        )
        .route(
            "/v/api/v1/season/list/mdb-tv",
            get(|| async { StatusCode::NOT_FOUND }),
        )
        .route(
            "/v/api/v1/season/list/fn-tv-1",
            get(|| async {
                Json(serde_json::json!({
                    "code": 0,
                    "data": [{ "guid": "fn-sea-1", "parent_guid": "fn-tv-1", "title": "第 1 季", "type": "Season", "season_number": 1 }]
                }))
            }),
        )
        .route(
            "/v/api/v1/episode/list/fn-sea-1",
            get(|| async {
                Json(serde_json::json!({
                    "code": 0,
                    "data": [
                        { "guid": "fn-ep-1", "parent_guid": "fn-sea-1", "tv_guid": "fn-tv-1", "title": "第一集", "type": "Episode", "season_number": 1, "episode_number": 1, "duration": 2700 },
                        { "guid": "fn-ep-2", "parent_guid": "fn-sea-1", "tv_guid": "fn-tv-1", "title": "第二集", "type": "Episode", "season_number": 1, "episode_number": 2, "duration": 2760 }
                    ]
                }))
            }),
        )
        .route(
            "/v/api/v1/item/fn-iso-ok",
            get(|| async {
                Json(serde_json::json!({
                    "code": 0,
                    "data": { "guid": "fn-iso-ok", "title": "星际穿越 ISO", "type": "Movie", "duration": 10140 }
                }))
            }),
        )
        .route(
            "/v/api/v1/item/fn-iso-nohls",
            get(|| async {
                Json(serde_json::json!({
                    "code": 0,
                    "data": { "guid": "fn-iso-nohls", "title": "无转码 ISO", "type": "Movie", "duration": 7200 }
                }))
            }),
        )
        .route(
            "/v/api/v1/play/info",
            post(|Json(body): Json<serde_json::Value>| async move {
                let guid = body["item_guid"].as_str().unwrap_or_default();
                if guid == "fn-iso-ok" {
                    Json(serde_json::json!({
                        "code": 0,
                        "data": { "guid": "fn-iso-ok", "media_guid": "mg-iso-ok", "duration": 10140 }
                    }))
                } else {
                    Json(serde_json::json!({
                        "code": 0,
                        "data": { "guid": "fn-iso-nohls", "media_guid": "mg-iso-nohls", "duration": 7200 }
                    }))
                }
            }),
        )
        .route(
            "/v/api/v1/stream/list/fn-iso-ok",
            get(|| async {
                Json(serde_json::json!({
                    "code": 0,
                    "data": {
                        "files": [{ "guid": "mg-iso-ok", "file_name": "Interstellar.iso", "size": 42_000_000_000u64 }],
                        "video_streams": [{ "guid": "v-1", "media_guid": "mg-iso-ok", "index": 0, "codec_name": "hevc", "width": 3840, "height": 2160 }],
                        "audio_streams": [],
                        "subtitle_streams": []
                    }
                }))
            }),
        )
        .route(
            "/v/api/v1/stream/list/fn-iso-nohls",
            get(|| async {
                Json(serde_json::json!({
                    "code": 0,
                    "data": {
                        "files": [{ "guid": "mg-iso-nohls", "file_name": "RawDisc.iso", "size": 30_000_000_000u64 }],
                        "video_streams": [],
                        "audio_streams": [],
                        "subtitle_streams": []
                    }
                }))
            }),
        )
        .route(
            "/v/api/v1/play/play",
            post(|Json(body): Json<serde_json::Value>| async move {
                if body["item_guid"] == "fn-iso-ok" {
                    Json(serde_json::json!({
                        "code": 0,
                        "data": { "play_link": "/v/media/mg-iso-ok/preset.m3u8" }
                    }))
                } else {
                    Json(serde_json::json!({
                        "code": 0,
                        "data": { "play_link": "/v/api/v1/media/range/mg-iso-nohls" }
                    }))
                }
            }),
        );

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });

    let tmp = std::env::temp_dir().join(format!("frama-fnos-fixes-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&tmp);
    let core = EmbyCore::new(
        tmp.to_string_lossy().into_owned(),
        DeviceInfo {
            client_name: "Frama".into(),
            device_name: "TCL 85T7K".into(),
            device_id: "tcl-fnos-fix".into(),
            app_version: core_version(),
        },
    )
    .unwrap();

    core.add_and_login_server(ServerLoginInput {
        server_kind: ServerKind::FnOs,
        server_url: format!("http://{addr}"),
        username: "admin".into(),
        password: "pw".into(),
        display_name: None,
        proxy_url: None,
    })
    .await
    .unwrap();

    let home = core.get_home_data().await.unwrap();

    // 1. Continue watching posters must work and never fabricate fake Emby backdrop URLs.
    assert_eq!(home.resume_items.len(), 2);
    let resume_mv = home
        .resume_items
        .iter()
        .find(|c| c.id == "fn-mv-1")
        .unwrap();
    assert!(resume_mv
        .poster_url
        .as_deref()
        .is_some_and(|u| u.contains("/img/dune2_poster.webp")));
    assert!(
        resume_mv.backdrop_url.is_none(),
        "fnOS card without backdrop must leave backdrop_url=None instead of fake Emby /Items/.../Backdrop/0"
    );
    assert_eq!(resume_mv.rating, Some(8.6));

    let resume_ep = home
        .resume_items
        .iter()
        .find(|c| c.id == "fn-ep-1")
        .unwrap();
    assert!(resume_ep
        .poster_url
        .as_deref()
        .is_some_and(|u| u.contains("/img/three_body_poster.webp")));
    assert!(resume_ep
        .backdrop_url
        .as_deref()
        .is_some_and(|u| u.contains("/img/three_body_ep1.webp")));

    // 2. Home TV section must only display Series (no leaked Episodes) and preserve rating.
    let tv_section = home
        .latest_sections
        .iter()
        .find(|s| s.id == "mdb-tv")
        .expect("TV shelf missing");
    assert_eq!(tv_section.items.len(), 1);
    assert_eq!(tv_section.items[0].id, "fn-tv-1");
    assert_eq!(tv_section.items[0].item_type, "Series");
    assert_eq!(tv_section.items[0].rating, Some(8.7));

    // Verify TV shelf requested exclude_grouped_video=1 and tags.type=["TV"].
    {
        let reqs = item_list_requests.lock().unwrap();
        let tv_req = reqs
            .iter()
            .find(|r| r["ancestor_guid"] == "mdb-tv")
            .expect("missing mdb-tv item/list request");
        assert_eq!(tv_req["exclude_grouped_video"], 1);
        assert_eq!(tv_req["tags"]["type"], serde_json::json!(["TV"]));
    }

    // 3. Movie detail must NOT treat library ancestor_guid as series_id.
    let mv_detail = core.get_item_detail("fn-mv-1".into()).await.unwrap();
    assert!(mv_detail.series_id.is_none());
    assert_eq!(mv_detail.rating, Some(8.6));

    // 4. Episode playback context recovers real TV series_id via Season lookup even when episode
    //    had no tv_guid and ancestor_guid pointed to library mdb-tv.
    let ep_ctx = core
        .get_episode_playback_context("fn-ep-1".into())
        .await
        .unwrap();
    assert_eq!(ep_ctx.series_id.as_deref(), Some("fn-tv-1"));
    assert_eq!(ep_ctx.season_id.as_deref(), Some("fn-sea-1"));
    assert_eq!(ep_ctx.season_episodes.len(), 2);
    assert_eq!(
        ep_ctx.next_episode.as_ref().map(|e| e.id.as_str()),
        Some("fn-ep-2")
    );

    // 5. ISO with server HLS succeeds; ISO with only raw /media/range/ yields clear UnsupportedMedia.
    let iso_plan = core
        .resolve_playback("fn-iso-ok".into(), None)
        .await
        .unwrap();
    assert!(iso_plan
        .stream_url
        .ends_with("/v/media/mg-iso-ok/preset.m3u8"));

    let iso_err = core
        .resolve_playback("fn-iso-nohls".into(), None)
        .await
        .unwrap_err();
    assert!(
        matches!(iso_err, CoreError::UnsupportedMedia { ref detail } if detail.contains("ISO")),
        "expected explicit ISO UnsupportedMedia error, got: {iso_err:?}"
    );

    let _ = std::fs::remove_dir_all(&tmp);
}

#[tokio::test]
async fn emby_strict_rating_fields_and_iso_hls_transcoding_fallback() {
    use axum::extract::RawQuery;

    let app = Router::new()
        .route(
            "/System/Info/Public",
            get(|| async {
                Json(serde_json::json!({
                    "Id": "srv-emby-strict",
                    "ServerName": "Strict Emby 4.8",
                    "Version": "4.8.11"
                }))
            }),
        )
        .route(
            "/Users/AuthenticateByName",
            post(|| async {
                Json(serde_json::json!({
                    "User": { "Id": "u-s", "Name": "viewer" },
                    "AccessToken": "tok-strict",
                    "ServerId": "srv-emby-strict"
                }))
            }),
        )
        .route(
            "/Users/u-s/Views",
            get(|| async {
                Json(serde_json::json!({
                    "Items": [{ "Id": "lib-mv", "Name": "电影", "Type": "CollectionFolder", "CollectionType": "movies" }],
                    "TotalRecordCount": 1
                }))
            }),
        )
        .route(
            "/Users/u-s/Items/Resume",
            get(|RawQuery(q): RawQuery| async move {
                let query = q.unwrap_or_default();
                let include_rating = !query.contains("UserData,") && query.contains("CommunityRating");
                let mut item = serde_json::json!({
                    "Id": "emby-m1",
                    "Name": "奥本海默",
                    "Type": "Movie",
                    "ProductionYear": 2023,
                    "UserData": { "PlaybackPositionTicks": 600_000_000u64, "Played": false }
                });
                if include_rating {
                    item["CommunityRating"] = serde_json::json!(8.9);
                }
                Json(serde_json::json!({ "Items": [item], "TotalRecordCount": 1 }))
            }),
        )
        .route(
            "/Users/u-s/Items/Latest",
            get(|RawQuery(q): RawQuery| async move {
                let query = q.unwrap_or_default();
                let include_rating = !query.contains("UserData,") && query.contains("CommunityRating");
                let mut item = serde_json::json!({
                    "Id": "emby-m2",
                    "Name": "沙丘 2",
                    "Type": "Movie",
                    "ProductionYear": 2024
                });
                if include_rating {
                    item["CommunityRating"] = serde_json::json!(8.5);
                }
                Json(serde_json::json!([item]))
            }),
        )
        .route(
            "/Users/u-s/Items",
            get(|| async { Json(serde_json::json!({ "Items": [], "TotalRecordCount": 0 })) }),
        )
        .route(
            "/Users/u-s/Items/emby-m1",
            get(|RawQuery(q): RawQuery| async move {
                let query = q.unwrap_or_default();
                // Detail endpoint must not send Fields= with invalid UserData.
                assert!(!query.contains("Fields="), "detail query should omit Fields=: {query}");
                Json(serde_json::json!({
                    "Id": "emby-m1",
                    "Name": "奥本海默",
                    "Type": "Movie",
                    "ProductionYear": 2023,
                    "CommunityRating": 8.9
                }))
            }),
        )
        .route(
            "/Users/u-s/Items/emby-iso-ok",
            get(|| async {
                Json(serde_json::json!({
                    "Id": "emby-iso-ok",
                    "Name": "银翼杀手 ISO",
                    "Type": "Movie",
                    "RunTimeTicks": 98_400_000_000u64
                }))
            }),
        )
        .route(
            "/Users/u-s/Items/emby-iso-fail",
            get(|| async {
                Json(serde_json::json!({
                    "Id": "emby-iso-fail",
                    "Name": "无转码 ISO",
                    "Type": "Movie",
                    "RunTimeTicks": 72_000_000_000u64
                }))
            }),
        )
        .route(
            "/Items/emby-iso-ok/PlaybackInfo",
            post(|| async {
                Json(serde_json::json!({
                    "PlaySessionId": "ps-emby-iso-ok",
                    "MediaSources": [{
                        "Id": "src-iso-ok",
                        "Name": "BladeRunner.iso",
                        "Path": "/media/BladeRunner.iso",
                        "Container": "iso",
                        "VideoType": "Iso",
                        "IsoType": "BluRay",
                        "SupportsDirectPlay": false,
                        "SupportsDirectStream": false,
                        "SupportsTranscoding": true,
                        "TranscodingUrl": "/videos/emby-iso-ok/master.m3u8?MediaSourceId=src-iso-ok&api_key=TOK_LEAK_GUARD",
                        "TranscodingSubProtocol": "hls",
                        "MediaStreams": []
                    }]
                }))
            }),
        )
        .route(
            "/Items/emby-iso-fail/PlaybackInfo",
            post(|| async {
                Json(serde_json::json!({
                    "PlaySessionId": "ps-emby-iso-fail",
                    "MediaSources": [{
                        "Id": "src-iso-fail",
                        "Name": "RawOnly.iso",
                        "Path": "/media/RawOnly.iso",
                        "Container": "iso",
                        "VideoType": "Iso",
                        "SupportsDirectPlay": true,
                        "SupportsDirectStream": true,
                        "SupportsTranscoding": false,
                        "MediaStreams": []
                    }]
                }))
            }),
        );

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });

    let tmp = std::env::temp_dir().join(format!("frama-emby-fixes-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&tmp);
    let core = EmbyCore::new(
        tmp.to_string_lossy().into_owned(),
        DeviceInfo {
            client_name: "Frama".into(),
            device_name: "Sony 75X9500H".into(),
            device_id: "sony-emby-fix".into(),
            app_version: core_version(),
        },
    )
    .unwrap();

    core.add_and_login_server(ServerLoginInput {
        server_kind: ServerKind::Emby,
        server_url: format!("http://{addr}"),
        username: "viewer".into(),
        password: "pw".into(),
        display_name: None,
        proxy_url: None,
    })
    .await
    .unwrap();

    let home = core.get_home_data().await.unwrap();
    assert_eq!(home.resume_items[0].rating, Some(8.9));
    assert_eq!(home.latest_sections[0].items[0].rating, Some(8.5));

    let detail = core.get_item_detail("emby-m1".into()).await.unwrap();
    assert_eq!(detail.rating, Some(8.9));

    let iso_plan = core
        .resolve_playback("emby-iso-ok".into(), None)
        .await
        .unwrap();
    assert!(iso_plan
        .stream_url
        .contains("/videos/emby-iso-ok/master.m3u8"));
    assert!(!iso_plan.stream_url.contains("TOK_LEAK_GUARD"));
    assert!(!iso_plan.stream_url.contains("api_key="));

    let iso_err = core
        .resolve_playback("emby-iso-fail".into(), None)
        .await
        .unwrap_err();
    assert!(
        matches!(iso_err, CoreError::UnsupportedMedia { ref detail } if detail.contains("ISO")),
        "expected explicit ISO UnsupportedMedia error, got: {iso_err:?}"
    );

    let _ = std::fs::remove_dir_all(&tmp);
}

#[tokio::test]
async fn v0_3_0_custom_series_skip_and_remote_subtitle_search_download_flow() {
    use axum::{
        routing::{get, post},
        Json, Router,
    };
    use serde_json::json;
    use std::sync::atomic::{AtomicBool, Ordering};
    use tokio::net::TcpListener;

    let downloaded_sub = Arc::new(AtomicBool::new(false));
    let dl_read = downloaded_sub.clone();
    let dl_write = downloaded_sub.clone();

    let app = Router::new()
        .route(
            "/System/Info/Public",
            get(|| async {
                Json(json!({"Id": "srv-v030", "ServerName": "V030 Emby", "Version": "4.8.10"}))
            }),
        )
        .route(
            "/Users/AuthenticateByName",
            post(|| async {
                Json(json!({
                    "AccessToken": "tok-v030",
                    "ServerId": "srv-v030",
                    "User": {"Id": "u3", "Name": "viewer"}
                }))
            }),
        )
        .route(
            "/Users/u3/Items/ep-1",
            get(|| async {
                Json(json!({
                    "Id": "ep-1",
                    "Name": "第 1 集",
                    "Type": "Episode",
                    "SeriesId": "series-v030",
                    "RunTimeTicks": 27_000_000_000u64,
                    "Chapters": [],
                    "UserData": {"PlaybackPositionTicks": 0, "Played": false}
                }))
            }),
        )
        .route(
            "/Users/u3/Items/ep-2",
            get(|| async {
                Json(json!({
                    "Id": "ep-2",
                    "Name": "第 2 集",
                    "Type": "Episode",
                    "SeriesId": "series-v030",
                    "RunTimeTicks": 27_000_000_000u64,
                    "Chapters": [],
                    "UserData": {"PlaybackPositionTicks": 0, "Played": false}
                }))
            }),
        )
        .route(
            "/Items/ep-1/PlaybackInfo",
            post(move || {
                let has_dl = dl_read.clone();
                async move {
                    let mut streams = vec![json!({
                        "Index": 0, "Type": "Video", "Codec": "hevc", "Width": 3840, "Height": 2160
                    })];
                    if has_dl.load(Ordering::SeqCst) {
                        streams.push(json!({
                            "Index": 5,
                            "Type": "Subtitle",
                            "Codec": "srt",
                            "Language": "chi",
                            "DisplayTitle": "中文字幕 (在线下载)",
                            "IsExternal": true,
                            "DeliveryUrl": "/Videos/ep-1/src-1/Subtitles/5/Stream.srt"
                        }));
                    }
                    Json(json!({
                        "PlaySessionId": "ps-v030-ep1",
                        "MediaSources": [{
                            "Id": "src-1",
                            "Name": "4K",
                            "Container": "mkv",
                            "SupportsDirectPlay": true,
                            "SupportsDirectStream": true,
                            "RunTimeTicks": 27_000_000_000u64,
                            "MediaStreams": streams
                        }]
                    }))
                }
            }),
        )
        .route(
            "/Items/ep-2/PlaybackInfo",
            post(|| async {
                Json(json!({
                    "PlaySessionId": "ps-v030-ep2",
                    "MediaSources": [{
                        "Id": "src-2",
                        "Name": "4K",
                        "Container": "mkv",
                        "SupportsDirectPlay": true,
                        "SupportsDirectStream": true,
                        "RunTimeTicks": 27_000_000_000u64,
                        "MediaStreams": []
                    }]
                }))
            }),
        )
        .route(
            "/Items/ep-1/RemoteSearch/Subtitles/chi",
            get(|| async {
                Json(json!([
                    {
                        "Id": "sub-low",
                        "Name": "普通匹配.srt",
                        "ProviderName": "SubHD",
                        "Format": "srt",
                        "ThreeLetterISOLanguageName": "chi",
                        "DownloadCount": 120,
                        "IsHashMatch": false
                    },
                    {
                        "Id": "sub-hash-1",
                        "Name": "精准匹配双语.ass",
                        "ProviderName": "OpenSubtitles",
                        "Format": "ass",
                        "ThreeLetterISOLanguageName": "chi",
                        "DownloadCount": 80,
                        "IsHashMatch": true
                    }
                ]))
            }),
        )
        .route(
            "/Items/ep-1/RemoteSearch/Subtitles/sub-hash-1",
            post(move || {
                let has_dl = dl_write.clone();
                async move {
                    has_dl.store(true, Ordering::SeqCst);
                    axum::http::StatusCode::NO_CONTENT
                }
            }),
        );

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move {
        axum::serve(listener, app).await.unwrap();
    });

    let tmp = std::env::temp_dir().join(format!(
        "frama-v030-flow-{}-{}",
        std::process::id(),
        now_epoch_secs()
    ));
    let _ = std::fs::remove_dir_all(&tmp);
    let core = EmbyCore::new(
        tmp.to_string_lossy().into_owned(),
        DeviceInfo {
            client_name: "Frama".into(),
            device_name: "TV".into(),
            device_id: "dev-v030".into(),
            app_version: core_version(),
        },
    )
    .unwrap();

    // Capabilities truthfully advertise remote subtitle search ONLY on Emby/Jellyfin.
    assert!(get_backend_capabilities(ServerKind::Emby).supports_remote_subtitle_search);
    assert!(get_backend_capabilities(ServerKind::Jellyfin).supports_remote_subtitle_search);
    assert!(!get_backend_capabilities(ServerKind::Plex).supports_remote_subtitle_search);
    assert!(!get_backend_capabilities(ServerKind::FnOs).supports_remote_subtitle_search);

    core.add_and_login_server(ServerLoginInput {
        server_kind: ServerKind::Emby,
        server_url: format!("http://{addr}"),
        username: "viewer".into(),
        password: "pw".into(),
        display_name: None,
        proxy_url: None,
    })
    .await
    .unwrap();

    // Initially no chapters & no custom skip preference -> intro/outro are None.
    let initial = core.resolve_playback("ep-1".into(), None).await.unwrap();
    assert_eq!(initial.intro_end_ms, None);
    assert_eq!(initial.outro_start_ms, None);
    assert!(initial.external_subtitles.is_empty());

    // Save per-series custom skip (95s intro, 120s outro) -> applies across episodes immediately!
    core.save_series_skip_preference("series-v030".into(), Some(95_000), Some(120_000))
        .await
        .unwrap();
    let ep2_plan = core.resolve_playback("ep-2".into(), None).await.unwrap();
    assert_eq!(ep2_plan.intro_start_ms, Some(0));
    assert_eq!(ep2_plan.intro_end_ms, Some(95_000));
    assert_eq!(ep2_plan.outro_start_ms, Some(2_580_000));
    assert_eq!(ep2_plan.custom_intro_end_ms, Some(95_000));
    assert_eq!(ep2_plan.custom_outro_duration_ms, Some(120_000));

    // Remote subtitle search sorts hash matches first, then downloading exposes the new external track.
    let candidates = core
        .search_remote_subtitles("ep-1".into(), "chi".into())
        .await
        .unwrap();
    assert_eq!(candidates.len(), 2);
    assert_eq!(candidates[0].id, "sub-hash-1");
    assert!(candidates[0].is_hash_match);

    core.download_remote_subtitle("ep-1".into(), "sub-hash-1".into())
        .await
        .unwrap();
    let refreshed = core.resolve_playback("ep-1".into(), None).await.unwrap();
    assert_eq!(refreshed.external_subtitles.len(), 1);
    assert_eq!(refreshed.external_subtitles[0].emby_index, 5);

    // Resetting series custom skip clears markers cleanly.
    core.save_series_skip_preference("series-v030".into(), None, None)
        .await
        .unwrap();
    let cleared = core.resolve_playback("ep-2".into(), None).await.unwrap();
    assert_eq!(cleared.intro_end_ms, None);
    assert_eq!(cleared.outro_start_ms, None);
    assert_eq!(cleared.custom_intro_end_ms, None);

    let _ = std::fs::remove_dir_all(&tmp);
}

#[tokio::test]
async fn v0_3_2_local_media_relay_grants_stream_and_revokes_on_exit_and_switch() {
    use axum::http::header::{LOCATION, RANGE};
    use axum::http::{HeaderMap as AxumHeaderMap, StatusCode};
    use axum::response::Response;
    use axum::routing::{get, post};
    use axum::{body::Body, Json, Router};
    use serde_json::json;
    use std::sync::atomic::{AtomicBool, Ordering};
    use tokio::net::TcpListener;

    let cdn_saw_secret = Arc::new(AtomicBool::new(false));
    let cdn_saw_c = Arc::clone(&cdn_saw_secret);
    let cdn_app = Router::new().route(
        "/cdn/movie.mkv",
        get(move |headers: AxumHeaderMap| {
            let saw = Arc::clone(&cdn_saw_c);
            async move {
                if headers.contains_key("authorization")
                    || headers.contains_key("x-emby-authorization")
                    || headers.contains_key("x-emby-token")
                {
                    saw.store(true, Ordering::SeqCst);
                }
                let range = headers
                    .get(RANGE)
                    .and_then(|v| v.to_str().ok())
                    .unwrap_or("");
                if range == "bytes=0-3" {
                    Response::builder()
                        .status(StatusCode::PARTIAL_CONTENT)
                        .header("content-type", "video/x-matroska")
                        .header("content-range", "bytes 0-3/8")
                        .header("content-length", "4")
                        .body(Body::from("MKV0"))
                        .unwrap()
                } else {
                    Response::builder()
                        .status(StatusCode::OK)
                        .body(Body::from("MKV01234"))
                        .unwrap()
                }
            }
        }),
    );
    let cdn_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let cdn_port = cdn_listener.local_addr().unwrap().port();
    tokio::spawn(async move {
        axum::serve(cdn_listener, cdn_app).await.unwrap();
    });

    let origin_app = Router::new()
        .route(
            "/System/Info/Public",
            get(|| async {
                Json(
                    json!({"Id": "srv-relay-e2e", "ServerName": "Relay Emby", "Version": "4.8.11"}),
                )
            }),
        )
        .route(
            "/Users/AuthenticateByName",
            post(|| async {
                Json(json!({
                    "AccessToken": "TOK_RELAY_E2E_SECRET",
                    "ServerId": "srv-relay-e2e",
                    "User": {"Id": "u-relay", "Name": "viewer"}
                }))
            }),
        )
        .route(
            "/Users/u-relay/Items/m-relay",
            get(|| async {
                Json(json!({
                    "Id": "m-relay",
                    "Name": "Relay Movie",
                    "Type": "Movie",
                    "RunTimeTicks": 60_000_000_000u64,
                    "MediaSources": [{
                        "Id": "src-relay",
                        "Name": "4K MKV",
                        "Container": "mkv",
                        "SupportsDirectPlay": true,
                        "SupportsDirectStream": true,
                        "MediaStreams": [{
                            "Index": 2,
                            "Type": "Subtitle",
                            "Codec": "ass",
                            "Language": "chi",
                            "DisplayTitle": "简中特效",
                            "IsExternal": true,
                            "DeliveryUrl": "/Videos/m-relay/src-relay/Subtitles/2/0/Stream.ass"
                        }]
                    }]
                }))
            }),
        )
        .route(
            "/Items/m-relay/PlaybackInfo",
            post(|| async {
                Json(json!({
                    "PlaySessionId": "ps-relay-1",
                    "MediaSources": [{
                        "Id": "src-relay",
                        "Name": "4K MKV",
                        "Container": "mkv",
                        "SupportsDirectPlay": true,
                        "SupportsDirectStream": true,
                        "MediaStreams": [{
                            "Index": 2,
                            "Type": "Subtitle",
                            "Codec": "ass",
                            "Language": "chi",
                            "DisplayTitle": "简中特效",
                            "IsExternal": true,
                            "DeliveryUrl": "/Videos/m-relay/src-relay/Subtitles/2/0/Stream.ass"
                        }]
                    }]
                }))
            }),
        )
        .route(
            "/Videos/m-relay/stream",
            get(move |headers: AxumHeaderMap| async move {
                assert!(headers.contains_key("x-emby-token"));
                Response::builder()
                    .status(StatusCode::FOUND)
                    .header(
                        LOCATION,
                        format!("http://127.0.0.1:{cdn_port}/cdn/movie.mkv"),
                    )
                    .body(Body::empty())
                    .unwrap()
            }),
        )
        .route(
            "/Videos/m-relay/src-relay/Subtitles/2/0/Stream.ass",
            get(|headers: AxumHeaderMap| async move {
                assert!(headers.contains_key("x-emby-token"));
                "[Script Info]\nTitle: Relay ASS"
            }),
        );

    let origin_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let origin_addr = origin_listener.local_addr().unwrap();
    tokio::spawn(async move {
        axum::serve(origin_listener, origin_app).await.unwrap();
    });

    let tmp = std::env::temp_dir().join(format!(
        "frama-v032-relay-{}-{}",
        std::process::id(),
        now_epoch_secs()
    ));
    let _ = std::fs::remove_dir_all(&tmp);
    let core = EmbyCore::new(
        tmp.to_string_lossy().into_owned(),
        DeviceInfo {
            client_name: "Frama".into(),
            device_name: "TV".into(),
            device_id: "dev-v032".into(),
            app_version: core_version(),
        },
    )
    .unwrap();

    // Relay is lazy-started: zero listening ports before playback resolves.
    assert!(!core.media_relay.is_running().await);

    core.add_and_login_server(ServerLoginInput {
        server_kind: ServerKind::Emby,
        server_url: format!("http://{origin_addr}"),
        username: "viewer".into(),
        password: "pw".into(),
        display_name: None,
        proxy_url: None,
    })
    .await
    .unwrap();

    // Default preference enables local media relay.
    let plan = core.resolve_playback("m-relay".into(), None).await.unwrap();
    let relay_video = plan
        .relay_stream_url
        .clone()
        .expect("default enable_local_media_relay=true should issue loopback video URL");
    assert!(relay_video.starts_with("http://127.0.0.1:"));
    assert!(relay_video.contains("/r/"));
    let relay_sub = plan.external_subtitles[0]
        .relay_url
        .clone()
        .expect("external subtitle should also get allowlisted relay URL");

    let http = core.api.build_media_relay_http_client().unwrap();
    let video_resp = http
        .get(&relay_video)
        .header("Range", "bytes=0-3")
        .send()
        .await
        .unwrap();
    assert_eq!(video_resp.status(), StatusCode::PARTIAL_CONTENT);
    assert_eq!(&video_resp.bytes().await.unwrap()[..], b"MKV0");
    assert!(!cdn_saw_secret.load(Ordering::SeqCst));

    let sub_resp = http.get(&relay_sub).send().await.unwrap();
    assert_eq!(sub_resp.status(), StatusCode::OK);
    assert!(sub_resp.text().await.unwrap().contains("Relay ASS"));

    // Exiting playback immediately revokes both stream & subtitle handles.
    core.revoke_playback_relay(plan.client_session_id.clone())
        .await;
    assert_eq!(
        http.get(&relay_video).send().await.unwrap().status(),
        StatusCode::NOT_FOUND
    );
    assert_eq!(
        http.get(&relay_sub).send().await.unwrap().status(),
        StatusCode::NOT_FOUND
    );

    // Switching profile revokes any active grants across sessions.
    let plan2 = core.resolve_playback("m-relay".into(), None).await.unwrap();
    let relay_video2 = plan2.relay_stream_url.clone().unwrap();
    let kids = core.create_profile("儿童".into()).await.unwrap();
    core.switch_profile(kids.id).await.unwrap();
    assert_eq!(
        http.get(&relay_video2).send().await.unwrap().status(),
        StatusCode::NOT_FOUND
    );

    // Disabling local media relay falls back cleanly to direct stream URLs (`relay_* == None`).
    core.switch_profile("default".into()).await.unwrap();
    let mut prefs = core.get_app_preferences().await.unwrap();
    prefs.enable_local_media_relay = false;
    let saved = core.save_app_preferences(prefs).await.unwrap();
    assert!(!saved.enable_local_media_relay);
    let direct_plan = core.resolve_playback("m-relay".into(), None).await.unwrap();
    assert!(direct_plan.relay_stream_url.is_none());
    assert!(direct_plan.external_subtitles[0].relay_url.is_none());

    let _ = std::fs::remove_dir_all(&tmp);
}

#[tokio::test]
async fn audit_v032_p1_in_flight_lifecycle_isolation_49_subs_hls_and_redacted_debug() {
    use axum::http::StatusCode;
    use axum::routing::{get, post};
    use axum::{Json, Router};
    use serde_json::json;
    use tokio::net::TcpListener;
    use tokio::sync::Notify;

    let slow_started = Arc::new(Notify::new());
    let slow_release = Arc::new(Notify::new());
    let s_started = Arc::clone(&slow_started);
    let s_release = Arc::clone(&slow_release);

    let sub_streams_49: Vec<serde_json::Value> = (0..49)
        .map(|i| {
            json!({
                "Index": i + 2,
                "Type": "Subtitle",
                "Codec": "srt",
                "Language": "chi",
                "DisplayTitle": format!("字幕 {i}"),
                "IsExternal": true,
                "DeliveryUrl": format!("/Videos/m-many/src-many/Subtitles/{}/0/Stream.srt", i + 2)
            })
        })
        .collect();
    let sub_streams_for_pb = sub_streams_49.clone();

    let app_a = Router::new()
        .route(
            "/System/Info/Public",
            get(|| async {
                Json(json!({"Id": "srv-audit-a", "ServerName": "Audit A", "Version": "4.8.11"}))
            }),
        )
        .route(
            "/Users/AuthenticateByName",
            post(|| async {
                Json(json!({
                    "AccessToken": "TOK_AUDIT_A_SECRET",
                    "ServerId": "srv-audit-a",
                    "User": {"Id": "u-a", "Name": "alice"}
                }))
            }),
        )
        .route(
            "/Users/u-a/Items/m-slow",
            get(move || {
                let started = Arc::clone(&s_started);
                let release = Arc::clone(&s_release);
                async move {
                    started.notify_one();
                    release.notified().await;
                    Json(json!({
                        "Id": "m-slow",
                        "Name": "Slow Resolve",
                        "Type": "Movie",
                        "RunTimeTicks": 30_000_000_000u64,
                        "Chapters": [
                            {"Name": "Intro", "StartPositionTicks": 0u64},
                            {"Name": "Main", "StartPositionTicks": 900_000_000u64},
                            {"Name": "Ending", "StartPositionTicks": 28_000_000_000u64}
                        ],
                        "MediaSources": [{
                            "Id": "src-slow",
                            "Name": "Direct",
                            "Container": "mkv",
                            "SupportsDirectPlay": true,
                            "SupportsDirectStream": true,
                            "MediaStreams": []
                        }]
                    }))
                }
            }),
        )
        .route(
            "/Items/m-slow/PlaybackInfo",
            post(|| async {
                Json(json!({
                    "PlaySessionId": "ps-slow",
                    "MediaSources": [{
                        "Id": "src-slow",
                        "Name": "Direct",
                        "Container": "mkv",
                        "SupportsDirectPlay": true,
                        "SupportsDirectStream": true,
                        "MediaStreams": []
                    }]
                }))
            }),
        )
        .route(
            "/Users/u-a/Items/m-many",
            get(move || {
                let subs = sub_streams_49.clone();
                async move {
                    Json(json!({
                        "Id": "m-many",
                        "Name": "49 Subtitles Movie",
                        "Type": "Movie",
                        "RunTimeTicks": 30_000_000_000u64,
                        "Chapters": [
                            {"Name": "Opening", "StartPositionTicks": 0u64},
                            {"Name": "Part A", "StartPositionTicks": 850_000_000u64},
                            {"Name": "Credits", "StartPositionTicks": 28_500_000_000u64}
                        ],
                        "MediaSources": [{
                            "Id": "src-many",
                            "Name": "4K MKV",
                            "Container": "mkv",
                            "SupportsDirectPlay": true,
                            "SupportsDirectStream": true,
                            "MediaStreams": subs
                        }]
                    }))
                }
            }),
        )
        .route(
            "/Items/m-many/PlaybackInfo",
            post(move || {
                let subs = sub_streams_for_pb.clone();
                async move {
                    Json(json!({
                        "PlaySessionId": "ps-many",
                        "MediaSources": [{
                            "Id": "src-many",
                            "Name": "4K MKV",
                            "Container": "mkv",
                            "SupportsDirectPlay": true,
                            "SupportsDirectStream": true,
                            "MediaStreams": subs
                        }]
                    }))
                }
            }),
        )
        .route(
            "/Users/u-a/Items/m-iso",
            get(|| async {
                Json(json!({
                    "Id": "m-iso",
                    "Name": "Blu-ray ISO",
                    "Type": "Movie",
                    "RunTimeTicks": 60_000_000_000u64,
                    "MediaSources": [{
                        "Id": "src-iso",
                        "Name": "BD ISO",
                        "Container": "iso",
                        "VideoType": "Iso",
                        "SupportsDirectPlay": false,
                        "SupportsDirectStream": false,
                        "SupportsTranscoding": true,
                        "TranscodingUrl": "/videos/m-iso/master.m3u8?MediaSourceId=src-iso&PlaySessionId=ps-iso",
                        "MediaStreams": []
                    }]
                }))
            }),
        )
        .route(
            "/Items/m-iso/PlaybackInfo",
            post(|| async {
                Json(json!({
                    "PlaySessionId": "ps-iso",
                    "MediaSources": [{
                        "Id": "src-iso",
                        "Name": "BD ISO",
                        "Container": "iso",
                        "VideoType": "Iso",
                        "SupportsDirectPlay": false,
                        "SupportsDirectStream": false,
                        "SupportsTranscoding": true,
                        "TranscodingUrl": "/videos/m-iso/master.m3u8?MediaSourceId=src-iso&PlaySessionId=ps-iso",
                        "MediaStreams": []
                    }]
                }))
            }),
        )
        .route("/Videos/m-many/stream", get(|| async { "PRIMARY_49_OK" }));

    let app_b = Router::new()
        .route(
            "/System/Info/Public",
            get(|| async {
                Json(json!({"Id": "srv-audit-b", "ServerName": "Audit B", "Version": "4.8.11"}))
            }),
        )
        .route(
            "/Users/AuthenticateByName",
            post(|| async {
                Json(json!({
                    "AccessToken": "TOK_AUDIT_B_SECRET",
                    "ServerId": "srv-audit-b",
                    "User": {"Id": "u-b", "Name": "bob"}
                }))
            }),
        );

    let la = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr_a = la.local_addr().unwrap();
    tokio::spawn(async move {
        axum::serve(la, app_a).await.unwrap();
    });
    let lb = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr_b = lb.local_addr().unwrap();
    tokio::spawn(async move {
        axum::serve(lb, app_b).await.unwrap();
    });

    let tmp = std::env::temp_dir().join(format!(
        "frama-v032-audit-{}-{}",
        std::process::id(),
        now_epoch_secs()
    ));
    let _ = std::fs::remove_dir_all(&tmp);
    let core = EmbyCore::new(
        tmp.to_string_lossy().into_owned(),
        DeviceInfo {
            client_name: "Frama".into(),
            device_name: "TV".into(),
            device_id: "dev-audit-032".into(),
            app_version: core_version(),
        },
    )
    .unwrap();

    core.add_and_login_server(ServerLoginInput {
        server_kind: ServerKind::Emby,
        server_url: format!("http://{addr_a}"),
        username: "alice".into(),
        password: "pw".into(),
        display_name: Some("Server A".into()),
        proxy_url: None,
    })
    .await
    .unwrap();

    // P2-06: ServerAuthContext Debug must redact secrets.
    let auth_ctx = core.get_active_server_auth_context().await.unwrap();
    let dbg_str = format!("{auth_ctx:?}");
    assert!(!dbg_str.contains("TOK_AUDIT_A_SECRET"));
    assert!(dbg_str.contains("<redacted>"));

    // P1-04 & P2-03: 49 external subtitles never evict primary stream, and chapter markers are preserved.
    let plan_49 = core.resolve_playback("m-many".into(), None).await.unwrap();
    let primary_49 = plan_49.relay_stream_url.clone().unwrap();
    let granted_subs = plan_49
        .external_subtitles
        .iter()
        .filter(|s| s.relay_url.is_some())
        .count();
    assert_eq!(plan_49.external_subtitles.len(), 49);
    assert_eq!(granted_subs, 47);
    assert_eq!(plan_49.chapter_intro_start_ms, Some(0));
    assert_eq!(plan_49.chapter_intro_end_ms, Some(85_000));
    assert_eq!(plan_49.chapter_outro_start_ms, Some(2_850_000));
    let http = core.api.build_media_relay_http_client().unwrap();
    assert_eq!(
        http.get(&primary_49).send().await.unwrap().status(),
        StatusCode::OK
    );

    // ISO HLS (.m3u8) skips single-file loopback relay so relative HLS segments resolve via EmbyOriginSafeHttp.
    let iso_plan = core.resolve_playback("m-iso".into(), None).await.unwrap();
    assert!(iso_plan.stream_url.contains("master.m3u8"));
    assert!(iso_plan.relay_stream_url.is_none());

    // P1-03 (part 1): add_and_login_server activating Server B immediately revokes Server A's relay handles.
    let active_handle = core
        .resolve_playback("m-many".into(), None)
        .await
        .unwrap()
        .relay_stream_url
        .unwrap();
    assert_eq!(
        http.get(&active_handle).send().await.unwrap().status(),
        StatusCode::OK
    );
    core.add_and_login_server(ServerLoginInput {
        server_kind: ServerKind::Emby,
        server_url: format!("http://{addr_b}"),
        username: "bob".into(),
        password: "pw".into(),
        display_name: Some("Server B".into()),
        proxy_url: None,
    })
    .await
    .unwrap();
    assert_eq!(
        http.get(&active_handle).send().await.unwrap().status(),
        StatusCode::NOT_FOUND
    );

    // Switch back to Server A and test P1-03 (part 2): importing config with enable_local_media_relay=false revokes handles.
    let servers = core.list_servers().await.unwrap();
    let srv_a_id = servers
        .iter()
        .find(|s| s.name == "Server A")
        .unwrap()
        .id
        .clone();
    core.switch_active_server(srv_a_id).await.unwrap();
    let handle_before_import = core
        .resolve_playback("m-many".into(), None)
        .await
        .unwrap()
        .relay_stream_url
        .unwrap();
    let mut off_prefs = core.get_app_preferences().await.unwrap();
    off_prefs.enable_local_media_relay = false;
    let tmp_export = std::env::temp_dir().join(format!(
        "frama-v032-exp-{}-{}",
        std::process::id(),
        now_epoch_secs()
    ));
    let _ = std::fs::remove_dir_all(&tmp_export);
    let exp_core = EmbyCore::new(
        tmp_export.to_string_lossy().into_owned(),
        DeviceInfo {
            client_name: "Frama".into(),
            device_name: "TV".into(),
            device_id: "dev-exp".into(),
            app_version: core_version(),
        },
    )
    .unwrap();
    exp_core.save_app_preferences(off_prefs).await.unwrap();
    let bundle = exp_core
        .export_encrypted_config("RelayAuditPass".into())
        .await
        .unwrap();
    core.import_encrypted_config(bundle, "RelayAuditPass".into())
        .await
        .unwrap();
    assert_eq!(
        http.get(&handle_before_import)
            .send()
            .await
            .unwrap()
            .status(),
        StatusCode::NOT_FOUND
    );
    let _ = std::fs::remove_dir_all(&tmp_export);

    // Re-enable relay and test P1-02: disabling relay while resolve_playback is in-flight rejects stale plan.
    let mut on_prefs = core.get_app_preferences().await.unwrap();
    on_prefs.enable_local_media_relay = true;
    core.save_app_preferences(on_prefs).await.unwrap();
    let core_c1 = Arc::clone(&core);
    let in_flight_toggle =
        tokio::spawn(async move { core_c1.resolve_playback("m-slow".into(), None).await });
    slow_started.notified().await;
    let mut disable_prefs = core.get_app_preferences().await.unwrap();
    disable_prefs.enable_local_media_relay = false;
    core.save_app_preferences(disable_prefs).await.unwrap();
    slow_release.notify_one();
    let toggle_res = in_flight_toggle.await.unwrap();
    assert!(
        toggle_res.is_err(),
        "in-flight resolve_playback must fail when relay toggle disables grants mid-flight"
    );
    assert_eq!(core.media_relay.active_grant_count(), 0);

    // P1-01: switching profile while resolve_playback is in-flight MUST reject instead of returning old member's direct credentials.
    let mut re_on = core.get_app_preferences().await.unwrap();
    re_on.enable_local_media_relay = true;
    core.save_app_preferences(re_on).await.unwrap();
    let kids = core.create_profile("儿童空间".into()).await.unwrap();
    let core_c2 = Arc::clone(&core);
    let in_flight_prof =
        tokio::spawn(async move { core_c2.resolve_playback("m-slow".into(), None).await });
    slow_started.notified().await;
    core.switch_profile(kids.id).await.unwrap();
    slow_release.notify_one();
    let prof_res = in_flight_prof.await.unwrap();
    assert!(
        prof_res.is_err(),
        "in-flight resolve_playback must reject instead of returning Member A's direct auth_context after switching to Member B"
    );
    assert_eq!(core.media_relay.active_grant_count(), 0);

    let _ = std::fs::remove_dir_all(&tmp);
}

#[tokio::test]
async fn audit_v032_recheck_p1_01_p1_03_and_p2_03_security_blocks_direct_fallback_late_resolve_and_debug_leaks(
) {
    use axum::http::StatusCode;
    use axum::routing::{get, post};
    use axum::{Json, Router};
    use serde_json::json;
    use tokio::net::TcpListener;
    use tokio::sync::Notify;

    let slow_a_started = Arc::new(Notify::new());
    let slow_a_release = Arc::new(Notify::new());
    let sa_s = Arc::clone(&slow_a_started);
    let sa_r = Arc::clone(&slow_a_release);

    let app = Router::new()
        .route(
            "/System/Info/Public",
            get(|| async {
                Json(json!({"Id": "srv-recheck", "ServerName": "Recheck Emby", "Version": "4.8.11"}))
            }),
        )
        .route(
            "/Users/AuthenticateByName",
            post(|| async {
                Json(json!({
                    "AccessToken": "TOK_RECHECK_SECRET_888",
                    "ServerId": "srv-recheck",
                    "User": {"Id": "u-r", "Name": "alice"}
                }))
            }),
        )
        // P1-01: primary stream URL embeds userinfo -> MUST fail outright, NEVER fall back to direct!
        .route(
            "/Users/u-r/Items/m-evil-primary",
            get(|| async {
                Json(json!({
                    "Id": "m-evil-primary",
                    "Name": "Evil Primary",
                    "Type": "Movie",
                    "MediaSources": [{
                        "Id": "src-evil",
                        "Container": "mkv",
                        "SupportsDirectPlay": true,
                        "DirectStreamUrl": "http://eviluser:evilpass@169.254.169.254/v.mkv",
                        "MediaStreams": []
                    }]
                }))
            }),
        )
        .route(
            "/Items/m-evil-primary/PlaybackInfo",
            post(|| async {
                Json(json!({
                    "PlaySessionId": "ps-evil",
                    "MediaSources": [{
                        "Id": "src-evil",
                        "Container": "mkv",
                        "SupportsDirectPlay": true,
                        "DirectStreamUrl": "http://eviluser:evilpass@169.254.169.254/v.mkv",
                        "MediaStreams": []
                    }]
                }))
            }),
        )
        // P1-01: safe primary + 1 safe subtitle + 1 unsafe subtitle (link-local/userinfo) -> unsafe subtitle stripped!
        .route(
            "/Users/u-r/Items/m-mixed-sub",
            get(|| async {
                Json(json!({
                    "Id": "m-mixed-sub",
                    "Name": "Mixed Subs",
                    "Type": "Movie",
                    "MediaSources": [{
                        "Id": "src-mix",
                        "Container": "mkv",
                        "SupportsDirectPlay": true,
                        "MediaStreams": [
                            {
                                "Index": 2,
                                "Type": "Subtitle",
                                "Codec": "srt",
                                "Language": "chi",
                                "DisplayTitle": "合法外挂",
                                "IsExternal": true,
                                "DeliveryUrl": "/Videos/m-mixed-sub/src-mix/Subtitles/2/0/Stream.srt"
                            },
                            {
                                "Index": 3,
                                "Type": "Subtitle",
                                "Codec": "srt",
                                "Language": "eng",
                                "DisplayTitle": "恶意元数据字幕",
                                "IsExternal": true,
                                "DeliveryUrl": "http://169.254.169.254/latest/meta-data/sub.srt"
                            }
                        ]
                    }]
                }))
            }),
        )
        .route(
            "/Items/m-mixed-sub/PlaybackInfo",
            post(|| async {
                Json(json!({
                    "PlaySessionId": "ps-mix",
                    "MediaSources": [{
                        "Id": "src-mix",
                        "Container": "mkv",
                        "SupportsDirectPlay": true,
                        "MediaStreams": [
                            {
                                "Index": 2,
                                "Type": "Subtitle",
                                "Codec": "srt",
                                "Language": "chi",
                                "DisplayTitle": "合法外挂",
                                "IsExternal": true,
                                "DeliveryUrl": "/Videos/m-mixed-sub/src-mix/Subtitles/2/0/Stream.srt"
                            },
                            {
                                "Index": 3,
                                "Type": "Subtitle",
                                "Codec": "srt",
                                "Language": "eng",
                                "DisplayTitle": "恶意元数据字幕",
                                "IsExternal": true,
                                "DeliveryUrl": "http://169.254.169.254/latest/meta-data/sub.srt"
                            }
                        ]
                    }]
                }))
            }),
        )
        // P1-03: slow resolve A (started earlier) vs fast resolve B (started later, finishes first)
        .route(
            "/Users/u-r/Items/m-slow-a",
            get(move || {
                let s = Arc::clone(&sa_s);
                let r = Arc::clone(&sa_r);
                async move {
                    s.notify_one();
                    r.notified().await;
                    Json(json!({
                        "Id": "m-slow-a",
                        "Name": "Slow A",
                        "Type": "Movie",
                        "MediaSources": [{
                            "Id": "src-a",
                            "Container": "mkv",
                            "SupportsDirectPlay": true,
                            "MediaStreams": []
                        }]
                    }))
                }
            }),
        )
        .route(
            "/Items/m-slow-a/PlaybackInfo",
            post(|| async {
                Json(json!({
                    "PlaySessionId": "ps-a",
                    "MediaSources": [{
                        "Id": "src-a",
                        "Container": "mkv",
                        "SupportsDirectPlay": true,
                        "MediaStreams": []
                    }]
                }))
            }),
        )
        .route(
            "/Users/u-r/Items/m-fast-b",
            get(|| async {
                Json(json!({
                    "Id": "m-fast-b",
                    "Name": "Fast B",
                    "Type": "Movie",
                    "MediaSources": [{
                        "Id": "src-b",
                        "Container": "mkv",
                        "SupportsDirectPlay": true,
                        "MediaStreams": []
                    }]
                }))
            }),
        )
        .route(
            "/Items/m-fast-b/PlaybackInfo",
            post(|| async {
                Json(json!({
                    "PlaySessionId": "ps-b",
                    "MediaSources": [{
                        "Id": "src-b",
                        "Container": "mkv",
                        "SupportsDirectPlay": true,
                        "MediaStreams": []
                    }]
                }))
            }),
        )
        .route("/Videos/m-fast-b/stream", get(|| async { "FAST_B_LIVE" }));

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move {
        axum::serve(listener, app).await.unwrap();
    });

    let tmp = std::env::temp_dir().join(format!(
        "frama-recheck-p1-{}-{}",
        std::process::id(),
        now_epoch_secs()
    ));
    let _ = std::fs::remove_dir_all(&tmp);
    let core = EmbyCore::new(
        tmp.to_string_lossy().into_owned(),
        DeviceInfo {
            client_name: "Frama".into(),
            device_name: "TV".into(),
            device_id: "dev-recheck".into(),
            app_version: core_version(),
        },
    )
    .unwrap();

    core.add_and_login_server(ServerLoginInput {
        server_kind: ServerKind::Emby,
        server_url: format!("http://{addr}"),
        username: "alice".into(),
        password: "pw".into(),
        display_name: None,
        proxy_url: None,
    })
    .await
    .unwrap();

    // P1-01 (primary): unsafe primary stream is rejected outright (even when relay is disabled!).
    assert!(core
        .resolve_playback("m-evil-primary".into(), None)
        .await
        .is_err());
    let mut off_prefs = core.get_app_preferences().await.unwrap();
    off_prefs.enable_local_media_relay = false;
    core.save_app_preferences(off_prefs).await.unwrap();
    assert!(core
        .resolve_playback("m-evil-primary".into(), None)
        .await
        .is_err());

    // Re-enable relay and verify unsafe external subtitle is stripped (not kept for direct Android fetch).
    let mut on_prefs = core.get_app_preferences().await.unwrap();
    on_prefs.enable_local_media_relay = true;
    core.save_app_preferences(on_prefs).await.unwrap();
    let mix_plan = core
        .resolve_playback("m-mixed-sub".into(), None)
        .await
        .unwrap();
    assert_eq!(mix_plan.external_subtitles.len(), 1);
    assert_eq!(mix_plan.external_subtitles[0].emby_index, 2);

    // P2-03: PlaybackPlan & ExternalSubtitleTrack Debug must redact relay handles and secrets.
    let relay_token_hex = mix_plan
        .relay_stream_url
        .as_deref()
        .unwrap()
        .rsplit("/r/")
        .next()
        .unwrap()
        .to_string();
    let plan_dbg = format!("{mix_plan:?}");
    assert!(!plan_dbg.contains("TOK_RECHECK_SECRET_888"));
    assert!(!plan_dbg.contains(&relay_token_hex));
    assert!(plan_dbg.contains("/<redacted>"));

    // P1-03: slow resolve A starts first, fast resolve B starts second and completes -> A finishes late,
    // is rejected as stale, and B's relay stream stays 100% intact and playable!
    let core_a = Arc::clone(&core);
    let task_a =
        tokio::spawn(async move { core_a.resolve_playback("m-slow-a".into(), None).await });
    slow_a_started.notified().await;

    let plan_b = core
        .resolve_playback("m-fast-b".into(), None)
        .await
        .unwrap();
    let url_b = plan_b.relay_stream_url.clone().unwrap();

    slow_a_release.notify_one();
    let res_a = task_a.await.unwrap();
    assert!(
        res_a.is_err(),
        "late resolution A must fail instead of registering and evicting active session B"
    );

    let http = core.api.build_media_relay_http_client().unwrap();
    let resp_b = http.get(&url_b).send().await.unwrap();
    assert_eq!(resp_b.status(), StatusCode::OK);
    assert_eq!(resp_b.text().await.unwrap(), "FAST_B_LIVE");

    let _ = std::fs::remove_dir_all(&tmp);
}

#[test]
fn build_video_badge_handles_cinemascope_widescreen_resolutions() {
    let make_source = |width: Option<u32>, height: Option<u32>, video_range: Option<&str>| {
        serde_json::from_value::<emby_api::MediaSourceDto>(serde_json::json!({
            "Id": "src-1",
            "Container": "mkv",
            "Bitrate": 11_000_000,
            "MediaStreams": [{
                "Index": 0,
                "Type": "Video",
                "Codec": "hevc",
                "Width": width,
                "Height": height,
                "VideoRange": video_range,
                "IsDefault": true,
                "IsExternal": false
            }]
        }))
        .unwrap()
    };

    // 2.39:1 cinemascope 1080p BluRay (e.g. 1920x800) must be labeled 1080p, NOT 720p.
    let badge_1080_wide =
        crate::mappers::build_video_badge(&make_source(Some(1920), Some(800), Some("HDR10")))
            .unwrap();
    assert!(
        badge_1080_wide.starts_with("1080p · HDR10 · HEVC"),
        "expected 1080p badge for 1920x800, got: {badge_1080_wide}"
    );

    // 2.39:1 cinemascope 720p (1280x536) must be labeled 720p, NOT SD.
    let badge_720_wide =
        crate::mappers::build_video_badge(&make_source(Some(1280), Some(536), None)).unwrap();
    assert!(
        badge_720_wide.starts_with("720p · HEVC"),
        "expected 720p badge for 1280x536, got: {badge_720_wide}"
    );

    // 2.39:1 4K (3840x1608) stays 4K, SD (720x480) stays SD, width-only 1920xNone -> 1080p.
    let badge_4k_wide =
        crate::mappers::build_video_badge(&make_source(Some(3840), Some(1608), Some("DOVI")))
            .unwrap();
    assert!(badge_4k_wide.starts_with("4K · DOVI · HEVC"));

    let badge_sd =
        crate::mappers::build_video_badge(&make_source(Some(720), Some(480), None)).unwrap();
    assert!(badge_sd.starts_with("SD · HEVC"));

    let badge_width_only =
        crate::mappers::build_video_badge(&make_source(Some(1920), None, None)).unwrap();
    assert!(badge_width_only.starts_with("1080p · HEVC"));
}

#[tokio::test]
async fn emby_core_encrypts_credentials_at_rest_and_recovers_after_keystore_reset() {
    let app = Router::new()
        .route(
            "/System/Info/Public",
            get(|| async {
                Json(serde_json::json!({
                    "Id": "srv-enc-01",
                    "ServerName": "Encrypted Emby",
                    "Version": "4.8.10.0"
                }))
            }),
        )
        .route(
            "/Users/AuthenticateByName",
            post(|| async {
                Json(serde_json::json!({
                    "AccessToken": "EMBY_RAW_SECRET_TOK_7788",
                    "ServerId": "srv-enc-01",
                    "User": { "Id": "u-enc", "Name": "tester" }
                }))
            }),
        )
        .route(
            "/Users/u-enc/Views",
            get(|| async { Json(serde_json::json!({ "Items": [] })) }),
        );

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let base_url = format!("http://{addr}");
    tokio::spawn(async move {
        let _ = axum::serve(listener, app).await;
    });
    let tmp = std::env::temp_dir().join(format!(
        "frama_core_cred_enc_{}_{}",
        std::process::id(),
        std::time::SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    std::fs::create_dir_all(&tmp).unwrap();
    let dev_info = || DeviceInfo {
        client_name: "Frama".into(),
        device_name: "SonyTest".into(),
        device_id: "dev-cred-test".into(),
        app_version: "0.1.0".into(),
    };
    let key_old = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa".to_string();
    let key_new = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb".to_string();

    // Invalid key length must fail cleanly without echoing the secret input.
    let bad = EmbyCore::new_with_credential_key(
        tmp.to_string_lossy().to_string(),
        dev_info(),
        Some("NOT_A_VALID_HEX_KEY_SECRET".to_string()),
    );
    let bad_err = bad.err().unwrap().to_string();
    assert!(!bad_err.contains("NOT_A_VALID_HEX_KEY_SECRET"));

    // 1. Open with key_old and login.
    {
        let core = EmbyCore::new_with_credential_key(
            tmp.to_string_lossy().to_string(),
            dev_info(),
            Some(key_old.clone()),
        )
        .unwrap();
        core.add_and_login_server(ServerLoginInput {
            server_kind: ServerKind::Emby,
            server_url: base_url.clone(),
            username: "tester".into(),
            password: "pw".into(),
            display_name: Some("客厅主服".into()),
            proxy_url: None,
        })
        .await
        .unwrap();
        let views = core.get_library_views().await.unwrap();
        assert!(views.is_empty());
    }

    // Verify raw sqlite file on disk contains NO plaintext access token.
    let raw_db_bytes = std::fs::read(tmp.join("frama.sqlite3")).unwrap();
    let raw_db_lossy = String::from_utf8_lossy(&raw_db_bytes);
    assert!(
        !raw_db_lossy.contains("EMBY_RAW_SECRET_TOK_7788"),
        "raw SQLite file on disk must never contain plaintext access token"
    );

    // Blank/whitespace credential keys MUST be rejected with InvalidInput instead of disabling encryption (P1-01).
    assert!(matches!(
        EmbyCore::new_with_credential_key(
            tmp.to_string_lossy().to_string(),
            dev_info(),
            Some("   ".into()),
        ),
        Err(CoreError::InvalidInput { .. })
    ));

    // Unconfirmed key mismatch (key_rotated = false) MUST fail closed without wiping existing DB credentials.
    assert!(matches!(
        EmbyCore::new_with_credential_key(
            tmp.to_string_lossy().to_string(),
            dev_info(),
            Some(key_new.clone()),
        ),
        Err(CoreError::Storage { .. })
    ));

    // 2. Reopen with key_new + explicit key_rotated = true (confirmed AndroidKeyStore permanent reset):
    //    - Core starts cleanly without crashing
    //    - Saved server bookmark stays intact in list_servers()
    //    - Authenticated requests return AuthFailed prompting re-login instead of sending empty token
    {
        let core_rotated = EmbyCore::new_with_managed_credential_key(
            tmp.to_string_lossy().to_string(),
            dev_info(),
            key_new.clone(),
            true,
            true,
        )
        .unwrap();
        let servers = core_rotated.list_servers().await.unwrap();
        assert_eq!(servers.len(), 1);
        assert_eq!(servers[0].name, "客厅主服");

        let auth_ctx_err = core_rotated
            .get_active_server_auth_context()
            .await
            .unwrap_err();
        assert!(
            matches!(auth_ctx_err, CoreError::AuthFailed { .. }),
            "expected AuthFailed after keystore reset, got: {auth_ctx_err:?}"
        );
        let views_err = core_rotated.get_library_views().await.unwrap_err();
        assert!(matches!(views_err, CoreError::AuthFailed { .. }));

        // Re-login under key_new restores full access seamlessly.
        core_rotated
            .add_and_login_server(ServerLoginInput {
                server_kind: ServerKind::Emby,
                server_url: base_url.clone(),
                username: "tester".into(),
                password: "pw".into(),
                display_name: Some("客厅主服".into()),
                proxy_url: None,
            })
            .await
            .unwrap();
        let views = core_rotated.get_library_views().await.unwrap();
        assert!(views.is_empty());
    }

    let _ = std::fs::remove_dir_all(&tmp);
}

#[tokio::test]
async fn playback_diagnostics_sanitizes_pii_tracks_threshold_and_clears() {
    let tmp = std::env::temp_dir().join(format!(
        "frama-core-diag-{}-{}",
        std::process::id(),
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    let _ = std::fs::remove_dir_all(&tmp);
    let core = EmbyCore::new(
        tmp.to_string_lossy().to_string(),
        DeviceInfo {
            client_name: "Frama".into(),
            device_name: "Sony 75X9500H".into(),
            device_id: "diag-dev-1".into(),
            app_version: core_version(),
        },
    )
    .unwrap();

    let empty = core.get_playback_diagnostics_summary().await.unwrap();
    assert_eq!(empty.total_samples, 0);
    assert_eq!(empty.libmpv_threshold, 100);
    assert!(!empty.threshold_reached);

    // Attempt to sneak URL, api_key, and local file path into diagnostic metadata fields.
    let after_one = core
        .record_playback_failure_sample(PlaybackFailureSampleInput {
            category: PlaybackFailureCategory::DecoderUnsupported,
            error_code: "ERROR_CODE_DECODING_FAILED".into(),
            video_codec: Some("video/hevc".into()),
            audio_codec: Some("https://secret.example.com/stream?api_key=LEAK_TOKEN_999".into()),
            container: Some("/data/media/private_movie.mkv".into()),
            hdr_format: Some("HDR10+".into()),
            device_abi: "armeabi-v7a".into(),
            memory_tier: "low_32bit".into(),
            android_sdk: 29,
            used_local_relay: true,
            ass_libass_enabled: true,
            auto_frame_rate_enabled: true,
        })
        .await
        .unwrap();

    assert_eq!(after_one.total_samples, 1);
    assert!(!after_one.threshold_reached);
    assert_eq!(after_one.buckets.len(), 1);
    assert_eq!(
        after_one.buckets[0].category,
        PlaybackFailureCategory::DecoderUnsupported
    );
    assert_eq!(after_one.buckets[0].count, 1);
    let latest = &after_one.recent_samples[0];
    assert_eq!(latest.error_code, "ERROR_CODE_DECODING_FAILED");
    assert_eq!(latest.video_codec.as_deref(), Some("video/hevc"));
    // Sensitive URL and absolute path MUST be dropped cleanly.
    assert_eq!(latest.audio_codec, None);
    assert_eq!(latest.container, None);
    assert_eq!(latest.hdr_format.as_deref(), Some("HDR10+"));
    assert_eq!(latest.device_abi, "armeabi-v7a");
    assert_eq!(latest.memory_tier, "low_32bit");
    assert!(latest.auto_frame_rate_enabled);

    // Unknown ABI/tier & sensitive error_code fall back safely.
    let after_two = core
        .record_playback_failure_sample(PlaybackFailureSampleInput {
            category: PlaybackFailureCategory::AudioSink,
            error_code: "http://user:pass@192.168.1.10/audio".into(),
            video_codec: None,
            audio_codec: Some("audio/true-hd".into()),
            container: Some("mkv".into()),
            hdr_format: None,
            device_abi: "mips64".into(),
            memory_tier: "super_tier".into(),
            android_sdk: 30,
            used_local_relay: false,
            ass_libass_enabled: false,
            auto_frame_rate_enabled: false,
        })
        .await
        .unwrap();
    assert_eq!(after_two.total_samples, 2);
    assert_eq!(after_two.recent_samples[0].error_code, "UNKNOWN_ERROR");
    assert_eq!(after_two.recent_samples[0].device_abi, "unknown");
    assert_eq!(after_two.recent_samples[0].memory_tier, "unknown");
    assert_eq!(
        after_two.recent_samples[0].audio_codec.as_deref(),
        Some("audio/true-hd")
    );

    // P1-05 strict allowlist adversarial checks: hostnames, IPv4, relative paths, overlong ASCII,
    // and mixed non-ASCII/ASCII strings MUST ALL be rejected (never truncated or persisted).
    let after_three = core
        .record_playback_failure_sample(PlaybackFailureSampleInput {
            category: PlaybackFailureCategory::NetworkHttp,
            error_code: "media.example.com".into(),
            video_codec: Some("192.168.1.100".into()),
            audio_codec: Some("private/movie.mkv".into()),
            container: Some("A".repeat(80)),
            hdr_format: Some("绝密片名_HDR10_2026".into()),
            device_abi: "arm64-v8a".into(),
            memory_tier: "standard".into(),
            android_sdk: 30,
            used_local_relay: true,
            ass_libass_enabled: true,
            auto_frame_rate_enabled: false,
        })
        .await
        .unwrap();
    assert_eq!(after_three.total_samples, 3);
    let adv = &after_three.recent_samples[0];
    assert_eq!(adv.error_code, "UNKNOWN_ERROR");
    assert_eq!(adv.video_codec, None);
    assert_eq!(adv.audio_codec, None);
    assert_eq!(adv.container, None);
    assert_eq!(adv.hdr_format, None);

    let cleared = core.clear_playback_failure_samples().await.unwrap();
    assert_eq!(cleared, 3);
    let after_clear = core.get_playback_diagnostics_summary().await.unwrap();
    assert_eq!(after_clear.total_samples, 0);
    assert!(after_clear.buckets.is_empty());

    let _ = std::fs::remove_dir_all(&tmp);
}

#[tokio::test]
async fn detail_cache_skips_redundant_item_detail_on_resolve_and_invalidates_on_stop_or_played() {
    let detail_hits = Arc::new(AtomicU32::new(0));
    let playback_info_hits = Arc::new(AtomicU32::new(0));
    let detail_hits_route = detail_hits.clone();
    let playback_info_hits_route = playback_info_hits.clone();

    let app = Router::new()
        .route(
            "/System/Info/Public",
            get(|| async {
                Json(serde_json::json!({
                    "Id": "srv-detail-cache",
                    "ServerName": "Cache Mock",
                    "Version": "4.8.10"
                }))
            }),
        )
        .route(
            "/Users/AuthenticateByName",
            post(|| async {
                Json(serde_json::json!({
                    "User": { "Id": "u-1", "Name": "tvuser" },
                    "AccessToken": "tok-cache-test",
                    "ServerId": "srv-detail-cache"
                }))
            }),
        )
        .route(
            "/Users/u-1/Items/m-fast",
            get(move || {
                let hits = detail_hits_route.clone();
                async move {
                    hits.fetch_add(1, Ordering::SeqCst);
                    Json(serde_json::json!({
                        "Id": "m-fast",
                        "Name": "Fast Startup Movie",
                        "Type": "Movie",
                        "RunTimeTicks": 72000000000u64,
                        "UserData": { "PlaybackPositionTicks": 0u64, "Played": false },
                        "MediaSources": [{
                            "Id": "src-1",
                            "Name": "4K HEVC",
                            "Container": "mkv",
                            "SupportsDirectPlay": true,
                            "MediaStreams": [
                                { "Index": 0, "Type": "Video", "Codec": "hevc", "Width": 3840, "Height": 2160 }
                            ]
                        }]
                    }))
                }
            }),
        )
        .route(
            "/Items/m-fast/PlaybackInfo",
            post(move || {
                let hits = playback_info_hits_route.clone();
                async move {
                    let n = hits.fetch_add(1, Ordering::SeqCst) + 1;
                    Json(serde_json::json!({
                        "PlaySessionId": format!("ps-cache-{n}"),
                        "MediaSources": [{
                            "Id": "src-1",
                            "Name": "4K HEVC",
                            "Container": "mkv",
                            "SupportsDirectPlay": true,
                            "MediaStreams": [
                                { "Index": 0, "Type": "Video", "Codec": "hevc", "Width": 3840, "Height": 2160 }
                            ]
                        }]
                    }))
                }
            }),
        )
        .route("/Sessions/Playing/Stopped", post(|| async { StatusCode::NO_CONTENT }))
        .route("/Users/u-1/PlayedItems/m-fast", post(|| async { StatusCode::OK }));

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move {
        axum::serve(listener, app).await.unwrap();
    });

    let tmp = std::env::temp_dir().join(format!(
        "frama-core-detail-cache-{}",
        std::time::SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    std::fs::create_dir_all(&tmp).unwrap();
    let core = EmbyCore::new(
        tmp.to_string_lossy().to_string(),
        DeviceInfo {
            client_name: "Frama".into(),
            device_name: "TestTV".into(),
            device_id: "dev-cache-1".into(),
            app_version: "0.1.0".into(),
        },
    )
    .unwrap();
    core.add_and_login_server(ServerLoginInput {
        server_kind: ServerKind::Emby,
        server_url: format!("http://{addr}"),
        username: "tvuser".into(),
        password: "pw".into(),
        display_name: Some("Cache Mock".into()),
        proxy_url: None,
    })
    .await
    .unwrap();

    // 1. Opening DetailScreen fetches item detail once and populates the short-lived cache.
    let detail = core.get_item_detail("m-fast".into()).await.unwrap();
    assert_eq!(detail.title, "Fast Startup Movie");
    assert_eq!(detail_hits.load(Ordering::SeqCst), 1);

    // 2. Pressing Play immediately afterwards MUST reuse cached detail (0 extra detail GETs)
    //    while still calling live PlaybackInfo for a fresh PlaySessionId.
    let plan1 = core.resolve_playback("m-fast".into(), None).await.unwrap();
    assert_eq!(detail_hits.load(Ordering::SeqCst), 1);
    assert_eq!(playback_info_hits.load(Ordering::SeqCst), 1);
    assert_eq!(plan1.play_session_id, "ps-cache-1");

    // 3. Reporting Stopped MUST invalidate the cached detail so the next resolve fetches fresh metadata/progress.
    core.report_playback_event(PlaybackEventInput {
        client_session_id: Some(plan1.client_session_id.clone()),
        server_id: Some(plan1.server_id.clone()),
        item_id: "m-fast".into(),
        media_source_id: plan1.media_source_id.clone(),
        play_session_id: plan1.play_session_id.clone(),
        kind: PlaybackEventKind::Stopped,
        position_ms: 120_000,
        is_paused: true,
    })
    .await
    .unwrap();

    let _plan2 = core.resolve_playback("m-fast".into(), None).await.unwrap();
    assert_eq!(detail_hits.load(Ordering::SeqCst), 2);
    assert_eq!(playback_info_hits.load(Ordering::SeqCst), 2);

    // 4. Marking item played MUST also invalidate the cached detail immediately.
    core.set_item_played("m-fast".into(), true).await.unwrap();
    let _plan3 = core.resolve_playback("m-fast".into(), None).await.unwrap();
    assert_eq!(detail_hits.load(Ordering::SeqCst), 3);
    assert_eq!(playback_info_hits.load(Ordering::SeqCst), 3);

    let _ = std::fs::remove_dir_all(&tmp);
}

#[tokio::test]
async fn per_account_http_proxy_isolates_accounts_offline_flush_prelogin_relay_and_import() {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    // 1. Mock Emby backend serving two distinct accounts (u-proxy & u-direct) on the SAME server.
    //    Tracks direct-vs-proxied arrivals via an injected `X-Test-Via-Proxy: 1` header added ONLY
    //    by our local forward proxy below.
    let direct_hits = Arc::new(AtomicU32::new(0));
    let proxied_hits = Arc::new(AtomicU32::new(0));
    let offline_stopped_via_proxy = Arc::new(AtomicU32::new(0));
    let offline_stopped_direct = Arc::new(AtomicU32::new(0));

    let direct_hits_pub = direct_hits.clone();
    let proxied_hits_pub = proxied_hits.clone();
    let direct_hits_auth = direct_hits.clone();
    let proxied_hits_auth = proxied_hits.clone();
    let direct_hits_views = direct_hits.clone();
    let proxied_hits_views = proxied_hits.clone();
    let direct_hits_stop = offline_stopped_direct.clone();
    let proxied_hits_stop = offline_stopped_via_proxy.clone();

    let count_hit = |headers: &axum::http::HeaderMap, d: &AtomicU32, p: &AtomicU32| {
        if headers.get("x-test-via-proxy").is_some() {
            p.fetch_add(1, Ordering::SeqCst);
        } else {
            d.fetch_add(1, Ordering::SeqCst);
        }
    };

    let backend_app = Router::new()
        .route(
            "/System/Info/Public",
            get(move |headers: axum::http::HeaderMap| {
                let d = direct_hits_pub.clone();
                let p = proxied_hits_pub.clone();
                async move {
                    count_hit(&headers, &d, &p);
                    Json(serde_json::json!({
                        "Id": "srv-shared-proxy",
                        "ServerName": "Shared Emby",
                        "Version": "4.8.10"
                    }))
                }
            }),
        )
        .route(
            "/Users/AuthenticateByName",
            post(move |headers: axum::http::HeaderMap, Json(body): Json<serde_json::Value>| {
                let d = direct_hits_auth.clone();
                let p = proxied_hits_auth.clone();
                async move {
                    count_hit(&headers, &d, &p);
                    let uname = body["Username"].as_str().unwrap_or("alice");
                    let uid = if uname == "proxied_user" {
                        "u-proxy"
                    } else {
                        "u-direct"
                    };
                    Json(serde_json::json!({
                        "User": { "Id": uid, "Name": uname },
                        "AccessToken": format!("tok-{uid}"),
                        "ServerId": "srv-shared-proxy"
                    }))
                }
            }),
        )
        .route(
            "/Users/{uid}/Views",
            get(move |headers: axum::http::HeaderMap| {
                let d = direct_hits_views.clone();
                let p = proxied_hits_views.clone();
                async move {
                    count_hit(&headers, &d, &p);
                    Json(serde_json::json!({
                        "Items": [{ "Id": "lib-1", "Name": "Movies", "Type": "CollectionFolder", "CollectionType": "movies" }],
                        "TotalRecordCount": 1
                    }))
                }
            }),
        )
        .route(
            "/Users/{uid}/Items/m-p1",
            get(|| async {
                Json(serde_json::json!({
                    "Id": "m-p1",
                    "Name": "Proxy Movie",
                    "Type": "Movie",
                    "RunTimeTicks": 36000000000u64,
                    "UserData": { "PlaybackPositionTicks": 0u64, "Played": false },
                    "MediaSources": [{
                        "Id": "src-p1",
                        "Name": "4K",
                        "Container": "mkv",
                        "SupportsDirectPlay": true,
                        "MediaStreams": [
                            { "Index": 0, "Type": "Video", "Codec": "hevc", "Width": 3840, "Height": 2160 }
                        ]
                    }]
                }))
            }),
        )
        .route(
            "/Items/m-p1/PlaybackInfo",
            post(|| async {
                Json(serde_json::json!({
                    "PlaySessionId": "ps-proxy-1",
                    "MediaSources": [{
                        "Id": "src-p1",
                        "Name": "4K",
                        "Container": "mkv",
                        "SupportsDirectPlay": true,
                        "MediaStreams": [
                            { "Index": 0, "Type": "Video", "Codec": "hevc", "Width": 3840, "Height": 2160 }
                        ]
                    }]
                }))
            }),
        )
        .route(
            "/Videos/m-p1/stream",
            get(|| async { "STREAM_BYTES_OK" }),
        )
        .route(
            "/Sessions/Playing/Stopped",
            post(move |headers: axum::http::HeaderMap| {
                let d = direct_hits_stop.clone();
                let p = proxied_hits_stop.clone();
                async move {
                    count_hit(&headers, &d, &p);
                    StatusCode::NO_CONTENT
                }
            }),
        );

    let backend_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let backend_addr = backend_listener.local_addr().unwrap();
    tokio::spawn(async move {
        axum::serve(backend_listener, backend_app).await.unwrap();
    });

    // 2. Real minimal HTTP forward proxy forwarding requests to `backend_addr` and tagging `X-Test-Via-Proxy: 1`.
    let proxy_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let proxy_addr = proxy_listener.local_addr().unwrap();
    let proxy_forward_client = EmbyClient::new(DeviceHeaderInfo {
        client_name: "TestProxyFwd".into(),
        device_name: "Host".into(),
        device_id: "proxy-fwd".into(),
        app_version: "0.1.0".into(),
    })
    .unwrap()
    .build_media_relay_http_client()
    .unwrap();

    tokio::spawn(async move {
        while let Ok((mut sock, _)) = proxy_listener.accept().await {
            let fwd = proxy_forward_client.clone();
            tokio::spawn(async move {
                let mut buf = Vec::new();
                let mut tmp = [0u8; 4096];
                let mut header_end = None;
                let mut content_len = 0usize;
                while let Ok(n) = sock.read(&mut tmp).await {
                    if n == 0 {
                        break;
                    }
                    buf.extend_from_slice(&tmp[..n]);
                    if header_end.is_none() {
                        if let Some(pos) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
                            header_end = Some(pos + 4);
                            let hdr_text = String::from_utf8_lossy(&buf[..pos]);
                            for line in hdr_text.lines().skip(1) {
                                if let Some((k, v)) = line.split_once(':') {
                                    if k.trim().eq_ignore_ascii_case("content-length") {
                                        content_len = v.trim().parse().unwrap_or(0);
                                    }
                                }
                            }
                        }
                    }
                    if let Some(end) = header_end {
                        if buf.len() >= end + content_len {
                            break;
                        }
                    }
                }
                let Some(end) = header_end else {
                    return;
                };
                let hdr_text = String::from_utf8_lossy(&buf[..end - 4]);
                let mut lines = hdr_text.lines();
                let Some(req_line) = lines.next() else {
                    return;
                };
                let mut parts = req_line.split_whitespace();
                let method = parts.next().unwrap_or("GET");
                let raw_target = parts.next().unwrap_or("/");
                let parsed = Url::parse(raw_target).unwrap();
                let mut path_and_q = parsed.path().to_string();
                if let Some(q) = parsed.query() {
                    path_and_q.push('?');
                    path_and_q.push_str(q);
                }
                let upstream_url = format!("http://{backend_addr}{path_and_q}");
                let mut builder = if method.eq_ignore_ascii_case("POST") {
                    fwd.post(upstream_url)
                } else if method.eq_ignore_ascii_case("HEAD") {
                    fwd.head(upstream_url)
                } else {
                    fwd.get(upstream_url)
                }
                .header("X-Test-Via-Proxy", "1");
                for line in lines {
                    if let Some((k, v)) = line.split_once(':') {
                        let kl = k.trim().to_ascii_lowercase();
                        if !matches!(kl.as_str(), "host" | "proxy-connection" | "connection") {
                            builder = builder.header(k.trim(), v.trim());
                        }
                    }
                }
                let body_bytes = buf[end..end + content_len].to_vec();
                if !body_bytes.is_empty() {
                    builder = builder.body(body_bytes);
                }
                let Ok(resp) = builder.send().await else {
                    let _ = sock
                        .write_all(b"HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                        .await;
                    return;
                };
                let status = resp.status();
                let ct = resp
                    .headers()
                    .get("content-type")
                    .and_then(|v| v.to_str().ok())
                    .unwrap_or("application/json")
                    .to_string();
                let body = resp.bytes().await.unwrap_or_default();
                let head = format!(
                    "HTTP/1.1 {} {}\r\nContent-Type: {}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                    status.as_u16(),
                    status.canonical_reason().unwrap_or("OK"),
                    ct,
                    body.len()
                );
                let _ = sock.write_all(head.as_bytes()).await;
                let _ = sock.write_all(&body).await;
            });
        }
    });

    let tmp = std::env::temp_dir().join(format!(
        "frama-core-per-acct-proxy-{}",
        std::time::SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    std::fs::create_dir_all(&tmp).unwrap();
    let core = EmbyCore::new(
        tmp.to_string_lossy().to_string(),
        DeviceInfo {
            client_name: "Frama".into(),
            device_name: "SonyTV".into(),
            device_id: "dev-proxy-test".into(),
            app_version: "0.1.0".into(),
        },
    )
    .unwrap();
    let proxy_url = format!("http://{proxy_addr}");
    let backend_url = format!("http://{backend_addr}");

    // 3. Pre-login verify_server with proxy hits proxy ONLY (0 direct hits).
    let pub_info = core
        .verify_server(
            backend_url.clone(),
            ServerKind::Emby,
            Some(proxy_url.clone()),
        )
        .await
        .unwrap();
    assert_eq!(pub_info.server_id, "srv-shared-proxy");
    assert_eq!(direct_hits.load(Ordering::SeqCst), 0);
    assert_eq!(proxied_hits.load(Ordering::SeqCst), 1);

    // 4. Same server, TWO accounts: `proxied_user` (with proxy) and `direct_user` (direct).
    let srv_proxied = core
        .add_and_login_server(ServerLoginInput {
            server_kind: ServerKind::Emby,
            server_url: backend_url.clone(),
            username: "proxied_user".into(),
            password: "pw".into(),
            display_name: Some("UHD-Proxied".into()),
            proxy_url: Some(proxy_url.clone()),
        })
        .await
        .unwrap();
    assert_eq!(srv_proxied.proxy_url.as_deref(), Some(proxy_url.as_str()));
    assert_eq!(direct_hits.load(Ordering::SeqCst), 0);
    assert!(proxied_hits.load(Ordering::SeqCst) >= 3);

    let srv_direct = core
        .add_and_login_server(ServerLoginInput {
            server_kind: ServerKind::Emby,
            server_url: backend_url.clone(),
            username: "direct_user".into(),
            password: "pw".into(),
            display_name: Some("UHD-Direct".into()),
            proxy_url: None,
        })
        .await
        .unwrap();
    assert_eq!(srv_direct.proxy_url, None);
    let proxied_before_direct_views = proxied_hits.load(Ordering::SeqCst);
    let _direct_views = core.get_library_views().await.unwrap();
    assert_eq!(
        proxied_hits.load(Ordering::SeqCst),
        proxied_before_direct_views,
        "direct account on the SAME server must NEVER hit proxy"
    );
    assert!(direct_hits.load(Ordering::SeqCst) >= 3);

    // 5. Switch to proxied account: views + playback plan + relay stream all carry proxy;
    //    test_server_proxy with dead port fails WITHOUT modifying persisted proxy.
    core.switch_active_server(srv_proxied.id.clone())
        .await
        .unwrap();
    let direct_before_proxied_views = direct_hits.load(Ordering::SeqCst);
    let _proxied_views = core.get_library_views().await.unwrap();
    assert_eq!(
        direct_hits.load(Ordering::SeqCst),
        direct_before_proxied_views,
        "proxied account views MUST go through proxy"
    );

    let plan = core.resolve_playback("m-p1".into(), None).await.unwrap();
    assert_eq!(
        plan.auth_context.proxy_url.as_deref(),
        Some(proxy_url.as_str())
    );
    let relay_url = plan.relay_stream_url.clone().expect("relay stream url");
    let raw_caller = EmbyClient::new(DeviceHeaderInfo {
        client_name: "Caller".into(),
        device_name: "TV".into(),
        device_id: "c1".into(),
        app_version: "0.1.0".into(),
    })
    .unwrap()
    .build_media_relay_http_client()
    .unwrap();
    assert_eq!(
        raw_caller
            .get(&relay_url)
            .send()
            .await
            .unwrap()
            .text()
            .await
            .unwrap(),
        "STREAM_BYTES_OK"
    );

    // Dead proxy port test MUST return reachable=false and preserve existing proxy.
    let dead_l = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let dead_port = dead_l.local_addr().unwrap().port();
    drop(dead_l);
    let dead_proxy = format!("http://127.0.0.1:{dead_port}");
    let probe_dead = core
        .test_server_proxy(srv_proxied.id.clone(), Some(dead_proxy.clone()))
        .await
        .unwrap();
    assert!(!probe_dead.reachable);
    assert_eq!(
        core.get_active_server_auth_context()
            .await
            .unwrap()
            .proxy_url
            .as_deref(),
        Some(proxy_url.as_str()),
        "failed proxy test MUST preserve original server proxy"
    );

    // 6. Enqueue an offline Stopped event on `srv_proxied`, switch active server to `srv_direct`,
    //    then flush offline queue: the event MUST still be sent via `srv_proxied`'s proxy (P2-3)!
    core.store
        .run({
            let sid = srv_proxied.id.clone();
            move |db| {
                db.enqueue_offline_playback_event(&emby_store::OfflinePlaybackEventRecord {
                    id: 0,
                    server_id: sid,
                    item_id: "m-p1".into(),
                    media_source_id: "src-p1".into(),
                    play_session_id: "ps-proxy-1".into(),
                    client_session_id: "cs-offline-proxy-1".into(),
                    event_kind: "stopped".into(),
                    position_ticks: 600_000_000,
                    is_paused: true,
                    seq: 99,
                    recorded_at: now_epoch_secs(),
                })
            }
        })
        .await
        .unwrap();
    core.switch_active_server(srv_direct.id.clone())
        .await
        .unwrap();
    let flush_res = core.flush_offline_playback_events().await.unwrap();
    assert_eq!(flush_res.sent_count, 1);
    assert_eq!(offline_stopped_via_proxy.load(Ordering::SeqCst), 1);
    assert_eq!(
        offline_stopped_direct.load(Ordering::SeqCst),
        0,
        "offline flush for proxied account MUST NOT leak through active direct account"
    );

    // 7. Switching `srv_proxied` to dead proxy MUST immediately revoke its relay handle AND
    //    fail API calls strictly without falling back to direct!
    core.switch_active_server(srv_proxied.id.clone())
        .await
        .unwrap();
    let plan_before_change = core.resolve_playback("m-p1".into(), None).await.unwrap();
    let relay_before_change = plan_before_change.relay_stream_url.unwrap();
    core.update_server_proxy(srv_proxied.id.clone(), Some(dead_proxy))
        .await
        .unwrap();
    assert_eq!(
        raw_caller
            .get(&relay_before_change)
            .send()
            .await
            .unwrap()
            .status(),
        StatusCode::NOT_FOUND,
        "updating server proxy must immediately revoke prior relay handles for that server"
    );
    let direct_before_dead_api = direct_hits.load(Ordering::SeqCst);
    assert!(
        core.get_library_views().await.is_err(),
        "dead proxy must error strictly"
    );
    assert_eq!(
        direct_hits.load(Ordering::SeqCst),
        direct_before_dead_api,
        "dead proxy MUST NEVER silently fall back to direct backend"
    );

    // 8. Export & legacy import compatibility:
    //    - Restore valid proxy on srv_proxied, export bundle, confirm proxy_url is exported.
    //    - Importing a legacy bundle without `proxy_url` succeeds and preserves existing proxy.
    //    - Importing a bundle with an invalid proxy (socks5://...) is strictly rejected.
    core.update_server_proxy(srv_proxied.id.clone(), Some(proxy_url.clone()))
        .await
        .unwrap();
    let exported = core
        .export_encrypted_config("proxy-transfer-pass".into())
        .await
        .unwrap();
    let exported_json =
        crate::transfer::inspect_decrypted_snapshot_json(&exported, "proxy-transfer-pass").unwrap();
    assert!(exported_json.contains(&proxy_url));

    let legacy_json = serde_json::json!({
        "schema_version": 1,
        "exported_at": 1700000000,
        "profile_name": "Legacy",
        "preferences": {
            "default_buffer_preset": "standard",
            "auto_play_next_episode": true,
            "auto_skip_intro": false,
            "subtitle_scale": 1.0,
            "subtitle_bottom_padding": 0.08,
            "subtitle_style_preset": "outline"
        },
        "servers": [{
            "server_kind": "emby",
            "name": "UHD-Proxied",
            "base_url": backend_url,
            "username": "proxied_user",
            "endpoints": []
        }]
    })
    .to_string();
    let legacy_bundle =
        crate::transfer::seal_raw_snapshot_json_for_test(&legacy_json, "proxy-transfer-pass")
            .unwrap();
    core.import_encrypted_config(legacy_bundle, "proxy-transfer-pass".into())
        .await
        .unwrap();
    assert_eq!(
        core.get_active_server_auth_context()
            .await
            .unwrap()
            .proxy_url
            .as_deref(),
        Some(proxy_url.as_str()),
        "importing legacy bundle without proxy_url must preserve existing proxy"
    );

    let bad_proxy_json = serde_json::json!({
        "schema_version": 1,
        "exported_at": 1700000000,
        "profile_name": "BadProxy",
        "preferences": {
            "default_buffer_preset": "standard",
            "auto_play_next_episode": true,
            "auto_skip_intro": false,
            "subtitle_scale": 1.0,
            "subtitle_bottom_padding": 0.08,
            "subtitle_style_preset": "outline"
        },
        "servers": [{
            "server_kind": "emby",
            "name": "Alpha-Proxied",
            "base_url": backend_url,
            "username": "proxied_user",
            "proxy_url": "socks5://192.168.1.10:7890",
            "endpoints": []
        }]
    })
    .to_string();
    let bad_bundle =
        crate::transfer::seal_raw_snapshot_json_for_test(&bad_proxy_json, "proxy-transfer-pass")
            .unwrap();
    assert!(
        core.import_encrypted_config(bad_bundle, "proxy-transfer-pass".into())
            .await
            .is_err(),
        "importing unsupported proxy scheme must fail closed instead of dropping to direct"
    );

    let _ = std::fs::remove_dir_all(&tmp);
}

#[tokio::test]
async fn ota_update_skips_sha256sums_when_already_latest_and_handles_mirror_and_404_gracefully() {
    use std::sync::atomic::{AtomicUsize, Ordering};

    let sums_hits = Arc::new(AtomicUsize::new(0));
    let sums_hits_route = sums_hits.clone();

    let tmp = std::env::temp_dir().join(format!(
        "frama-ota-edge-{}",
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    std::fs::create_dir_all(&tmp).unwrap();

    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let sums_url_str = format!("http://{addr}/releases/SHA256SUMS.txt");

    let app = Router::new()
        .route(
            "/releases/latest",
            get({
                let sums_url = sums_url_str.clone();
                move || {
                    let sums_url = sums_url.clone();
                    async move {
                        Json(serde_json::json!({
                            "tag_name": "v0.1.0",
                            "html_url": "https://github.com/Luis-suarez/frama/releases/tag/v0.1.0",
                            "body": "Initial release",
                            "assets": [
                                {
                                    "name": "frama-v0.1.0-armeabi-v7a-release.apk",
                                    "browser_download_url": "https://github.com/Luis-suarez/frama/releases/download/v0.1.0/frama-v0.1.0-armeabi-v7a-release.apk",
                                    "size": 14000000
                                },
                                {
                                    "name": "SHA256SUMS.txt",
                                    "browser_download_url": sums_url,
                                    "size": 256
                                }
                            ]
                        }))
                    }
                }
            }),
        )
        .route(
            "/releases/SHA256SUMS.txt",
            get(move || {
                let hits = sums_hits_route.clone();
                async move {
                    hits.fetch_add(1, Ordering::SeqCst);
                    (StatusCode::INTERNAL_SERVER_ERROR, "upstream failed")
                }
            }),
        )
        .route(
            "/releases/empty",
            get(|| async {
                (
                    StatusCode::NOT_FOUND,
                    Json(serde_json::json!({
                        "message": "Not Found",
                        "documentation_url": "https://docs.github.com/rest/releases/releases#get-the-latest-release"
                    })),
                )
            }),
        );

    tokio::spawn(async move {
        let _ = axum::serve(listener, app).await;
    });

    let core = EmbyCore::new(
        tmp.to_string_lossy().into_owned(),
        DeviceInfo {
            client_name: "Frama".into(),
            device_name: "Test TV".into(),
            device_id: "dev-ota".into(),
            app_version: "0.1.0".into(),
        },
    )
    .unwrap();

    // 1. When already on latest (0.1.0 vs v0.1.0), MUST NOT fetch SHA256SUMS.txt.
    let latest_url = Url::parse(&format!("http://{addr}/releases/latest")).unwrap();
    let up_to_date = core
        .check_app_update_from_url("0.1.0", "armeabi-v7a", &latest_url, None, "GitHub Releases")
        .await
        .unwrap();
    assert!(!up_to_date.has_update);
    assert_eq!(up_to_date.latest_version, "v0.1.0");
    assert_eq!(sums_hits.load(Ordering::SeqCst), 0);

    // 2. Mirror prefix keeps official api.github.com metadata URL intact and only applies mirror to asset downloads.
    let (route_url, mirror_prefix, label) =
        crate::routing::resolve_update_route(Some("https://mirror.example.com/")).unwrap();
    assert_eq!(
        route_url.as_str(),
        "https://api.github.com/repos/Luis-suarez/frama/releases/latest"
    );
    assert_eq!(mirror_prefix.as_deref(), Some("https://mirror.example.com"));
    assert_eq!(label, "GitHub 镜像加速");

    // 2b. Explicit Some("") forces official source even when a stale persisted custom source still exists in SQLite.
    assert_eq!(
        crate::routing::resolve_effective_update_source(
            Some(""),
            Some("http://192.168.1.10:18899/update.json"),
        )
        .unwrap(),
        None
    );
    assert_eq!(
        crate::routing::resolve_effective_update_source(
            None,
            Some("http://192.168.1.10:18899/update.json"),
        )
        .unwrap()
        .as_deref(),
        Some("http://192.168.1.10:18899/update.json")
    );

    // 3. Empty custom manifest (HTTP 404) surfaces a clean custom-source message instead of raw GitHub English JSON.
    let empty_url = Url::parse(&format!("http://{addr}/releases/empty")).unwrap();
    let err = core
        .check_app_update_from_url(
            "0.1.0",
            "armeabi-v7a",
            &empty_url,
            None,
            "局域网 / 自定义源",
        )
        .await
        .unwrap_err();
    let detail = err.to_string();
    assert!(
        detail.contains("自定义更新源返回 HTTP 404"),
        "expected friendly custom-source 404 message, got: {detail}"
    );
    assert!(
        !detail.contains("documentation_url"),
        "must not leak raw GitHub English JSON into TV UI: {detail}"
    );

    let _ = std::fs::remove_dir_all(&tmp);
}

#[tokio::test]
async fn ota_dual_source_fallback_inline_sha256_cooldown_and_dismiss() {
    use std::sync::atomic::{AtomicUsize, Ordering};
    use std::sync::Arc;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::TcpListener;

    let tmp = std::env::temp_dir().join(format!("frama-ota-auto-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&tmp);
    std::fs::create_dir_all(&tmp).unwrap();

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let primary_hits = Arc::new(AtomicUsize::new(0));
    let sums_hits = Arc::new(AtomicUsize::new(0));
    let primary_hits_srv = Arc::clone(&primary_hits);
    let sums_hits_srv = Arc::clone(&sums_hits);

    let sha_v7a = "a284d922eef415ffb6e633c292f26df69a417fb8f132242268b0edd5040e842f";
    let sha_v7a_next = "1111111111111111111111111111111111111111111111111111111111111111";

    tokio::spawn(async move {
        loop {
            let Ok((mut socket, _)) = listener.accept().await else {
                break;
            };
            let primary_hits = Arc::clone(&primary_hits_srv);
            let sums_hits = Arc::clone(&sums_hits_srv);
            tokio::spawn(async move {
                let mut buf = [0u8; 4096];
                let n = socket.read(&mut buf).await.unwrap_or(0);
                let req = String::from_utf8_lossy(&buf[..n]);
                let path = req
                    .lines()
                    .next()
                    .and_then(|l| l.split_whitespace().nth(1))
                    .unwrap_or("/");

                let (status, content_type, body) = match path {
                    "/oci/latest-ok.json" => {
                        primary_hits.fetch_add(1, Ordering::SeqCst);
                        (
                            "200 OK",
                            "application/json",
                            format!(
                                r#"{{"tag_name":"v0.1.1","html_url":"https://github.com/Luis-suarez/frama/releases/tag/v0.1.1","body":"OCI 东京加速源测试说明","assets":[{{"name":"frama-v0.1.1-armeabi-v7a-release.apk","browser_download_url":"http://{addr}/dl/frama-v0.1.1-armeabi-v7a-release.apk","size":14525614,"sha256":"{sha_v7a}"}},{{"name":"SHA256SUMS.txt","browser_download_url":"http://{addr}/dl/SHA256SUMS.txt","size":120}}]}}"#
                            ),
                        )
                    }
                    "/oci/latest-v012.json" => (
                        "200 OK",
                        "application/json",
                        format!(
                            r#"{{"tag_name":"v0.1.2","html_url":"https://github.com/Luis-suarez/frama/releases/tag/v0.1.2","body":"更高版本 v0.1.2","assets":[{{"name":"frama-v0.1.2-armeabi-v7a-release.apk","browser_download_url":"http://{addr}/dl/frama-v0.1.2-armeabi-v7a-release.apk","size":14600000,"sha256":"{sha_v7a_next}"}}]}}"#
                        ),
                    ),
                    "/oci/broken.json" => (
                        "502 Bad Gateway",
                        "application/json",
                        r#"{"error":"mirror down"}"#.to_string(),
                    ),
                    "/oci/missing-sha.json" => (
                        "200 OK",
                        "application/json",
                        format!(
                            r#"{{"tag_name":"v0.1.1","html_url":"https://example.invalid/v0.1.1","body":"缺摘要测试","assets":[{{"name":"frama-v0.1.1-armeabi-v7a-release.apk","browser_download_url":"http://{addr}/dl/frama-v0.1.1-armeabi-v7a-release.apk","size":14525614}}]}}"#
                        ),
                    ),
                    "/github/latest" => (
                        "200 OK",
                        "application/json",
                        format!(
                            r#"{{"tag_name":"v0.1.1","html_url":"https://github.com/Luis-suarez/frama/releases/tag/v0.1.1","body":"GitHub 兜底说明","assets":[{{"name":"frama-v0.1.1-armeabi-v7a-release.apk","browser_download_url":"http://{addr}/dl/frama-v0.1.1-armeabi-v7a-release.apk","size":14525614}},{{"name":"SHA256SUMS.txt","browser_download_url":"http://{addr}/dl/SHA256SUMS.txt","size":120}}]}}"#
                        ),
                    ),
                    "/dl/SHA256SUMS.txt" => {
                        sums_hits.fetch_add(1, Ordering::SeqCst);
                        (
                            "200 OK",
                            "text/plain",
                            format!("{sha_v7a}  frama-v0.1.1-armeabi-v7a-release.apk\n"),
                        )
                    }
                    _ => ("404 Not Found", "text/plain", "not found".to_string()),
                };

                let resp = format!(
                    "HTTP/1.1 {status}\r\nContent-Type: {content_type}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                    body.len()
                );
                let _ = socket.write_all(resp.as_bytes()).await;
            });
        }
    });

    let db_path = tmp.join("frama.db");
    let core = EmbyCore::new(
        db_path.to_string_lossy().to_string(),
        DeviceInfo {
            device_id: "ota-auto-test-dev".into(),
            device_name: "OTA Auto Test".into(),
            client_name: "Frama".into(),
            app_version: "0.1.0".into(),
        },
    )
    .unwrap();

    // 1. Primary OCI manifest with inline asset.sha256 succeeds in 1 round-trip (0 SHA256SUMS hits).
    let primary_ok = Url::parse(&format!("http://{addr}/oci/latest-ok.json")).unwrap();
    let fallback_gh = Url::parse(&format!("http://{addr}/github/latest")).unwrap();
    let info = core
        .check_app_update_with_fallback_urls(
            "0.1.0",
            "armeabi-v7a",
            &primary_ok,
            "官方加速源 (Tokyo)",
            &fallback_gh,
            "GitHub Releases",
        )
        .await
        .unwrap();
    assert!(info.has_update);
    assert_eq!(info.latest_version, "v0.1.1");
    assert_eq!(info.source_label, "官方加速源 (Tokyo)");
    assert_eq!(info.apk_sha256.as_deref(), Some(sha_v7a));
    assert!(!info.is_dismissed);
    assert_eq!(sums_hits.load(Ordering::SeqCst), 0);

    // 2. Broken primary (HTTP 502) seamlessly falls back to GitHub Releases and fetches SHA256SUMS.txt.
    let primary_broken = Url::parse(&format!("http://{addr}/oci/broken.json")).unwrap();
    let fb_info = core
        .check_app_update_with_fallback_urls(
            "0.1.0",
            "armeabi-v7a",
            &primary_broken,
            "官方加速源 (Tokyo)",
            &fallback_gh,
            "GitHub Releases",
        )
        .await
        .unwrap();
    assert!(fb_info.has_update);
    assert_eq!(fb_info.source_label, "GitHub Releases");
    assert_eq!(fb_info.apk_sha256.as_deref(), Some(sha_v7a));
    assert_eq!(sums_hits.load(Ordering::SeqCst), 1);

    // 3. Primary missing SHA-256 also triggers automatic fallback to GitHub Releases.
    let primary_no_sha = Url::parse(&format!("http://{addr}/oci/missing-sha.json")).unwrap();
    let fb_no_sha = core
        .check_app_update_with_fallback_urls(
            "0.1.0",
            "armeabi-v7a",
            &primary_no_sha,
            "官方加速源 (Tokyo)",
            &fallback_gh,
            "GitHub Releases",
        )
        .await
        .unwrap();
    assert_eq!(fb_no_sha.source_label, "GitHub Releases");
    assert_eq!(fb_no_sha.apk_sha256.as_deref(), Some(sha_v7a));

    // 4. Dismiss v0.1.1 marks v0.1.1 as dismissed, while newer v0.1.2 automatically re-prompts.
    core.dismiss_app_update("v0.1.1".into()).await.unwrap();
    let dismissed_info = core
        .check_app_update_from_url(
            "0.1.0",
            "armeabi-v7a",
            &primary_ok,
            None,
            "官方加速源 (Tokyo)",
        )
        .await
        .unwrap();
    assert!(dismissed_info.is_dismissed);

    let next_ver_url = Url::parse(&format!("http://{addr}/oci/latest-v012.json")).unwrap();
    let next_info = core
        .check_app_update_from_url(
            "0.1.0",
            "armeabi-v7a",
            &next_ver_url,
            None,
            "官方加速源 (Tokyo)",
        )
        .await
        .unwrap();
    assert!(next_info.has_update);
    assert!(!next_info.is_dismissed);

    // 5. Auto-check honors custom source + 12h cooldown + auto_check_update toggle.
    let mut prefs = core.get_app_preferences().await.unwrap();
    assert!(prefs.auto_check_update);
    prefs.update_source_url = Some(primary_ok.to_string());
    core.save_app_preferences(prefs.clone()).await.unwrap();

    let hits_before_auto = primary_hits.load(Ordering::SeqCst);
    let first_auto = core
        .check_app_update_auto("0.1.0".into(), "armeabi-v7a".into())
        .await
        .unwrap()
        .expect("first auto check should return available update");
    assert_eq!(first_auto.latest_version, "v0.1.1");
    assert!(first_auto.is_dismissed);
    assert_eq!(primary_hits.load(Ordering::SeqCst), hits_before_auto + 1);

    // Second call within 12h cooldown returns None with zero network calls.
    let second_auto = core
        .check_app_update_auto("0.1.0".into(), "armeabi-v7a".into())
        .await
        .unwrap();
    assert!(second_auto.is_none());
    assert_eq!(primary_hits.load(Ordering::SeqCst), hits_before_auto + 1);

    // Disabling auto_check_update suppresses checks even if cooldown is cleared.
    prefs.auto_check_update = false;
    core.save_app_preferences(prefs).await.unwrap();
    core.store
        .run(|db| db.set_setting(crate::routing::SETTING_LAST_AUTO_UPDATE_CHECK_AT, "0", 1))
        .await
        .unwrap();
    let disabled_auto = core
        .check_app_update_auto("0.1.0".into(), "armeabi-v7a".into())
        .await
        .unwrap();
    assert!(disabled_auto.is_none());
    assert_eq!(primary_hits.load(Ordering::SeqCst), hits_before_auto + 1);

    let _ = std::fs::remove_dir_all(&tmp);
}

#[tokio::test]
async fn offline_cached_progress_and_online_session_share_monotonic_seq_and_kids_readonly_borrow_blocks_writes(
) {
    let app = Router::new()
        .route(
            "/System/Info/Public",
            get(|| async {
                Json(serde_json::json!({
                    "Id": "emby-seq-srv",
                    "ServerName": "Monotonic Seq Cinema",
                    "Version": "4.8.10"
                }))
            }),
        )
        .route(
            "/Users/AuthenticateByName",
            post(|Json(body): Json<serde_json::Value>| async move {
                let is_second = body.get("Username").and_then(|v| v.as_str()) == Some("alice-second");
                let uid = if is_second { "u-seq-2" } else { "u-seq" };
                let uname = if is_second { "alice-second" } else { "viewer" };
                Json(serde_json::json!({
                    "AccessToken": "tok-seq",
                    "ServerId": "emby-seq-srv",
                    "User": { "Id": uid, "Name": uname }
                }))
            }),
        )
        .route(
            "/Users/u-seq/Items/ep-1",
            get(|| async {
                Json(serde_json::json!({
                    "Id": "ep-1",
                    "Name": "极昼首集",
                    "Type": "Episode",
                    "SeriesId": "ser-1",
                    "RunTimeTicks": 18_000_000_000u64,
                    "UserData": { "PlaybackPositionTicks": 0, "Played": false }
                }))
            }),
        )
        .route(
            "/Items/ep-1/PlaybackInfo",
            post(|| async {
                Json(serde_json::json!({
                    "PlaySessionId": "ps-seq-1",
                    "MediaSources": [{
                        "Id": "src-1",
                        "Name": "4K HEVC",
                        "Container": "mp4",
                        "SupportsDirectPlay": true,
                        "DirectStreamUrl": "/Videos/ep-1/stream.mp4?Static=true&MediaSourceId=src-1",
                        "RunTimeTicks": 18_000_000_000u64,
                        "MediaStreams": [
                            { "Index": 0, "Type": "Video", "Codec": "hevc", "Width": 3840, "Height": 2160 }
                        ]
                    }]
                }))
            }),
        );

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });

    let tmp = std::env::temp_dir().join(format!("frama-core-monotonic-seq-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&tmp);
    let core = EmbyCore::new(
        tmp.to_string_lossy().into_owned(),
        DeviceInfo {
            client_name: "Frama".into(),
            device_name: "MacBook Pro".into(),
            device_id: "mac-seq".into(),
            app_version: core_version(),
        },
    )
    .unwrap();

    let srv = core
        .add_and_login_server(ServerLoginInput {
            server_kind: ServerKind::Emby,
            server_url: format!("http://{addr}"),
            username: "viewer".into(),
            password: "pw".into(),
            display_name: None,
            proxy_url: None,
        })
        .await
        .unwrap();

    // 1. Offline cached file playback writes 300s (5:00) using the shared monotonic seq allocator,
    // and out-of-order stale progress with an older generation-time `client_seq` NEVER rolls back a newer stop!
    let seq_milestone_300 = core.allocate_client_playback_seq();
    let seq_stop_340 = core.allocate_client_playback_seq();
    assert!(seq_stop_340 > seq_milestone_300);

    let wrote_stop_340 = core
        .record_offline_cached_playback_progress(
            srv.id.clone(),
            "ep-1".into(),
            "src-1".into(),
            340_000,
            Some(1_800_000),
            true,
            Some(seq_stop_340),
        )
        .await
        .unwrap();
    assert!(wrote_stop_340);

    let stale_arrival_300 = core
        .record_offline_cached_playback_progress(
            srv.id.clone(),
            "ep-1".into(),
            "src-1".into(),
            300_000,
            Some(1_800_000),
            false,
            Some(seq_milestone_300),
        )
        .await
        .unwrap();
    assert!(
        !stale_arrival_300,
        "delayed milestone with older generation-time client_seq must NOT overwrite newer Stopped 340s"
    );

    // 2. Subsequent online playback in the same process resolves from 340s and writes 900s (15:00);
    // first verify that a non-terminal background `.progress` snapshot (iOS PiP / background audio)
    // immediately persists to SQLite WITHOUT terminating `client_session_id` (`[R11-CD-P1-01]`)!
    let plan1 = core.resolve_playback("ep-1".into(), None).await.unwrap();
    assert_eq!(plan1.resume_position_ms, 340_000);

    let wrote_bg_snapshot = core
        .persist_stopped_playback_immediately(PlaybackEventInput {
            server_id: Some(srv.id.clone()),
            client_session_id: Some(plan1.client_session_id.clone()),
            item_id: "ep-1".into(),
            media_source_id: plan1.media_source_id.clone(),
            play_session_id: plan1.play_session_id.clone(),
            kind: PlaybackEventKind::Progress,
            position_ms: 600_000,
            is_paused: false,
        })
        .await
        .unwrap();
    assert!(
        wrote_bg_snapshot,
        "non-terminal background progress snapshot must persist immediately"
    );

    let wrote_online = core
        .persist_stopped_playback_immediately(PlaybackEventInput {
            server_id: Some(srv.id.clone()),
            client_session_id: Some(plan1.client_session_id.clone()),
            item_id: "ep-1".into(),
            media_source_id: plan1.media_source_id.clone(),
            play_session_id: plan1.play_session_id.clone(),
            kind: PlaybackEventKind::Stopped,
            position_ms: 900_000,
            is_paused: true,
        })
        .await
        .unwrap();
    assert!(
        wrote_online,
        "final Stopped event on the SAME client_session_id must succeed after background progress snapshot"
    );

    let plan2 = core.resolve_playback("ep-1".into(), None).await.unwrap();
    assert_eq!(
        plan2.resume_position_ms, 900_000,
        "online playback seq must advance past offline cached progress instead of being blocked by timestamp seq"
    );

    // 3. Enabling Kids read-only borrow mode blocks all mutations, offline flushes, and server/config edits.
    core.set_kids_readonly_borrow_mode(true);
    let blocked_offline = core
        .record_offline_cached_playback_progress(
            srv.id.clone(),
            "ep-1".into(),
            "src-1".into(),
            1_500_000,
            Some(1_800_000),
            true,
            None,
        )
        .await
        .unwrap();
    assert!(!blocked_offline);
    let flush_while_kids = core.flush_offline_playback_events().await.unwrap();
    assert_eq!(
        flush_while_kids.sent_count, 0,
        "flush_offline_playback_events must send ZERO events while Kids read-only borrow mode is active"
    );
    assert!(core.export_encrypted_config("123456".into()).await.is_err());
    assert!(core.remove_server(srv.id.clone()).await.is_err());
    let blocked_immediate = core
        .persist_stopped_playback_immediately(PlaybackEventInput {
            server_id: Some(srv.id.clone()),
            client_session_id: Some(plan2.client_session_id.clone()),
            item_id: "ep-1".into(),
            media_source_id: plan2.media_source_id.clone(),
            play_session_id: plan2.play_session_id.clone(),
            kind: PlaybackEventKind::Stopped,
            position_ms: 1_500_000,
            is_paused: true,
        })
        .await
        .unwrap();
    assert!(!blocked_immediate);
    core.save_series_skip_preference("ser-1".into(), Some(85_000), Some(110_000))
        .await
        .unwrap();
    core.set_kids_readonly_borrow_mode(false);

    let plan3 = core.resolve_playback("ep-1".into(), None).await.unwrap();
    assert_eq!(
        plan3.resume_position_ms, 900_000,
        "Kids read-only borrow mode must leave parent resume progress untouched"
    );
    assert_eq!(plan3.custom_intro_end_ms, None);

    // 4. Atomic multi-server Kids readonly borrow:
    //    Personal space has 2 servers (srv1 & srv2; active = srv2). Entering atomic Kids readonly
    //    borrow for non-active srv1 MUST succeed without self-locking, activate srv1, and enforce
    //    read-only protection; requesting a nonexistent server MUST roll back to Kids profile.
    let srv2 = core
        .add_and_login_server(ServerLoginInput {
            server_kind: ServerKind::Jellyfin,
            server_url: srv.base_url.clone(),
            username: "alice-second".into(),
            password: "pw".into(),
            display_name: Some("Second Server".into()),
            proxy_url: None,
        })
        .await
        .unwrap();
    assert_ne!(srv.id, srv2.id);
    let profiles = core.list_profiles().await.unwrap();
    let personal_id = profiles.iter().find(|p| p.is_active).unwrap().id.clone();
    let kids_prof = core.create_profile("儿童模式".into()).await.unwrap();
    core.switch_profile(kids_prof.id.clone()).await.unwrap();

    // Missing server fails closed, rolls back to Kids profile, and releases borrow lock.
    let missing_borrow = core
        .enter_kids_readonly_borrow(
            personal_id.clone(),
            "nonexistent-srv".into(),
            kids_prof.id.clone(),
        )
        .await;
    assert!(missing_borrow.is_err());
    assert_eq!(
        core.list_profiles()
            .await
            .unwrap()
            .into_iter()
            .find(|p| p.is_active)
            .unwrap()
            .id,
        kids_prof.id
    );

    // Valid non-active personal server srv succeeds atomically with readonly lock armed.
    let borrowed_servers = core
        .enter_kids_readonly_borrow(personal_id.clone(), srv.id.clone(), kids_prof.id.clone())
        .await
        .unwrap();
    assert_eq!(
        borrowed_servers
            .iter()
            .find(|s| s.is_active)
            .map(|s| s.id.as_str()),
        Some(srv.id.as_str()),
        "atomic kids borrow must activate authorized non-active server srv"
    );
    assert!(
        core.switch_active_server(srv2.id.clone()).await.is_err(),
        "subsequent switch_active_server must remain blocked while readonly borrow is armed"
    );
    core.set_kids_readonly_borrow_mode(false);

    let _ = std::fs::remove_dir_all(&tmp);
}

#[tokio::test]
async fn apple_playback_cellular_cap_forces_transcode_or_rejects_unknown_bitrate_even_with_m3u8_direct_url(
) {
    use axum::{
        routing::{get, post},
        Json, Router,
    };
    use tokio::net::TcpListener;

    let app = Router::new()
        .route(
            "/System/Info/Public",
            get(|| async {
                Json(serde_json::json!({
                    "Id": "srv-cell",
                    "ServerName": "Cellular Guard Emby",
                    "Version": "4.8.10.0"
                }))
            }),
        )
        .route(
            "/Users/AuthenticateByName",
            post(|| async {
                Json(serde_json::json!({
                    "User": { "Id": "u-cell", "Name": "mobile" },
                    "AccessToken": "tok-cell",
                    "ServerId": "srv-cell"
                }))
            }),
        )
        .route(
            "/Users/u-cell/Items/ep-unknown-no-trans",
            get(|| async {
                Json(serde_json::json!({
                    "Id": "ep-unknown-no-trans",
                    "Name": "Unknown Bitrate Uncapped HLS",
                    "Type": "Movie"
                }))
            }),
        )
        .route(
            "/Items/ep-unknown-no-trans/PlaybackInfo",
            post(|| async {
                Json(serde_json::json!({
                    "PlaySessionId": "ps-no-trans",
                    "MediaSources": [{
                        "Id": "src-uncapped-hls",
                        "Name": "Original Master HLS",
                        "Container": "m3u8",
                        "SupportsDirectPlay": true,
                        "SupportsDirectStream": true,
                        "SupportsTranscoding": false,
                        "DirectStreamUrl": "/Videos/ep-unknown-no-trans/original_master.m3u8",
                        "MediaStreams": [
                            { "Index": 0, "Type": "Video", "Codec": "hevc", "Width": 3840, "Height": 2160 }
                        ]
                    }]
                }))
            }),
        )
        .route(
            "/Users/u-cell/Items/ep-unknown-with-trans",
            get(|| async {
                Json(serde_json::json!({
                    "Id": "ep-unknown-with-trans",
                    "Name": "Unknown Bitrate Transcodable",
                    "Type": "Movie"
                }))
            }),
        )
        .route(
            "/Items/ep-unknown-with-trans/PlaybackInfo",
            post(|| async {
                Json(serde_json::json!({
                    "PlaySessionId": "ps-with-trans",
                    "MediaSources": [{
                        "Id": "src-trans",
                        "Name": "4K Master",
                        "Container": "m3u8",
                        "SupportsDirectPlay": true,
                        "SupportsDirectStream": true,
                        "SupportsTranscoding": true,
                        "DirectStreamUrl": "/Videos/ep-unknown-with-trans/original_master.m3u8",
                        "TranscodingUrl": "/videos/ep-unknown-with-trans/capped_8m.m3u8?MaxStreamingBitrate=8000000",
                        "MediaStreams": [
                            { "Index": 0, "Type": "Video", "Codec": "hevc", "Width": 3840, "Height": 2160 }
                        ]
                    }]
                }))
            }),
        );

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });

    let tmp = std::env::temp_dir().join(format!("frama-core-cell-unknown-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&tmp);
    let core = EmbyCore::new(
        tmp.to_string_lossy().into_owned(),
        DeviceInfo {
            client_name: "Frama iOS".into(),
            device_name: "iPhone".into(),
            device_id: "ios-cell".into(),
            app_version: core_version(),
        },
    )
    .unwrap();

    core.add_and_login_server(ServerLoginInput {
        server_kind: ServerKind::Emby,
        server_url: format!("http://{addr}"),
        username: "mobile".into(),
        password: "pw".into(),
        display_name: None,
        proxy_url: None,
    })
    .await
    .unwrap();

    // Case 1: Unknown bitrate + server offers NO transcoding -> must reject with cellular confirmation prompt,
    // NEVER silently stream the uncapped original `.m3u8` `DirectStreamUrl`!
    let err = core
        .resolve_apple_playback("ep-unknown-no-trans".into(), None, Some(8_000_000), true)
        .await
        .unwrap_err();
    match err {
        CoreError::UnsupportedMedia { detail } => {
            assert!(
                detail.contains("蜂窝"),
                "expected cellular cap prompt message, got: {detail}"
            );
        }
        other => panic!("expected UnsupportedMedia, got: {other:?}"),
    }

    // Case 2: Unknown bitrate + server offers `TranscodingUrl` -> must pick `capped_8m.m3u8`, NOT `original_master.m3u8`!
    let plan = core
        .resolve_apple_playback("ep-unknown-with-trans".into(), None, Some(8_000_000), true)
        .await
        .unwrap();
    assert!(
        plan.stream_url.contains("capped_8m.m3u8"),
        "expected bitrate-capped transcoding URL, got: {}",
        plan.stream_url
    );
    core.revoke_playback_relay(plan.client_session_id).await;

    let _ = std::fs::remove_dir_all(&tmp);
}

#[tokio::test]
async fn ios_mkv_remux_offline_download_and_inflight_kids_borrow_aborts_offline_flush() {
    use axum::{
        routing::{get, post},
        Json, Router,
    };
    use std::sync::{
        atomic::{AtomicUsize, Ordering},
        Arc,
    };
    use tokio::net::TcpListener;
    use tokio::sync::Notify;

    let report_posts = Arc::new(AtomicUsize::new(0));
    let fetch_entered = Arc::new(Notify::new());
    let release_fetch = Arc::new(Notify::new());

    let report_posts_cl = report_posts.clone();
    let fetch_entered_cl = fetch_entered.clone();
    let release_fetch_cl = release_fetch.clone();

    let app = Router::new()
        .route(
            "/System/Info/Public",
            get(|| async {
                Json(serde_json::json!({
                    "Id": "srv-r8",
                    "ServerName": "R8 Guard Emby",
                    "Version": "4.8.10.0"
                }))
            }),
        )
        .route(
            "/Users/AuthenticateByName",
            post(|| async {
                Json(serde_json::json!({
                    "User": { "Id": "u-r8", "Name": "parent" },
                    "AccessToken": "tok-r8",
                    "ServerId": "srv-r8"
                }))
            }),
        )
        .route(
            "/Users/u-r8/Items/ep-mkv-1",
            get(move || {
                let entered = fetch_entered_cl.clone();
                let release = release_fetch_cl.clone();
                async move {
                    entered.notify_waiters();
                    release.notified().await;
                    Json(serde_json::json!({
                        "Id": "ep-mkv-1",
                        "Name": "MKV Episode",
                        "Type": "Episode",
                        "RunTimeTicks": 12_000_000_000_u64,
                        "UserData": {
                            "PlaybackPositionTicks": 1_000_000_000_u64,
                            "Played": false
                        }
                    }))
                }
            }),
        )
        .route(
            "/Items/ep-mkv-1/PlaybackInfo",
            post(|| async {
                Json(serde_json::json!({
                    "PlaySessionId": "ps-remux",
                    "MediaSources": [{
                        "Id": "src-mkv-remuxable",
                        "Name": "4K MKV Remux",
                        "Container": "mkv",
                        "SupportsDirectPlay": true,
                        "SupportsDirectStream": true,
                        "SupportsTranscoding": true,
                        "MediaStreams": [
                            { "Index": 0, "Type": "Video", "Codec": "hevc", "Width": 3840, "Height": 2160 }
                        ]
                    }]
                }))
            }),
        )
        .route(
            "/Sessions/Playing/Stopped",
            post(move || {
                let cnt = report_posts_cl.clone();
                async move {
                    cnt.fetch_add(1, Ordering::SeqCst);
                    axum::http::StatusCode::NO_CONTENT
                }
            }),
        );

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move {
        let _ = axum::serve(listener, app).await;
    });

    let tmp = std::env::temp_dir().join(format!(
        "frama-r8-guard-{}-{}",
        std::process::id(),
        rand::random::<u64>()
    ));
    std::fs::create_dir_all(&tmp).unwrap();
    let core = EmbyCore::new(
        tmp.to_string_lossy().into_owned(),
        DeviceInfo {
            client_name: "Frama iOS".into(),
            device_name: "iPhone".into(),
            device_id: "ios-r8".into(),
            app_version: "0.2.0".into(),
        },
    )
    .unwrap();

    let srv = core
        .add_and_login_server(ServerLoginInput {
            server_kind: ServerKind::Emby,
            server_url: format!("http://{addr}"),
            username: "parent".into(),
            password: "pw".into(),
            display_name: None,
            proxy_url: None,
        })
        .await
        .unwrap();

    // 1) iOS (`require_avplayer_compatible = true`) offline download of `.mkv` on a transcoding-capable
    //    Emby server MUST resolve a lossless-video MP4 remux stream (`container == Some("mp4")`)!
    let unblock_bg = {
        let rel = release_fetch.clone();
        tokio::spawn(async move {
            for _ in 0..8 {
                tokio::time::sleep(std::time::Duration::from_millis(15)).await;
                rel.notify_waiters();
            }
        })
    };
    let dl_plan = core
        .resolve_apple_offline_download("ep-mkv-1".into(), None, true, Some(srv.id.clone()))
        .await
        .unwrap();
    let _ = unblock_bg.await;
    assert!(
        dl_plan.stream_url.contains("stream.mp4") && dl_plan.stream_url.contains("VideoCodec=copy"),
        "expected server-side MP4 remux URL for iOS MKV offline cache, got: {}",
        dl_plan.stream_url
    );
    assert_eq!(
        dl_plan
            .media_sources
            .first()
            .and_then(|s| s.container.as_deref()),
        Some("mp4"),
        "remuxed offline plan must mark media_source container as mp4 for AVPlayer"
    );
    core.revoke_playback_relay(dl_plan.client_session_id).await;

    // 2) Enqueue an offline stopped event in Personal Space, start `flush_offline_playback_events`,
    //    flip into Kids read-only borrow mode WHILE `fetch_remote_progress` is suspended -> 0 POSTs!
    let seq = core.allocate_client_playback_seq();
    assert!(core
        .record_offline_cached_playback_progress(
            srv.id.clone(),
            "ep-mkv-1".into(),
            "src-mkv-remuxable".into(),
            300_000,
            Some(1_200_000),
            true,
            Some(seq),
        )
        .await
        .unwrap());

    let core_flush = core.clone();
    let entered_wait = fetch_entered.notified();
    let flush_handle =
        tokio::spawn(async move { core_flush.flush_offline_playback_events().await });
    entered_wait.await;
    // User switches into Kids read-only borrow while `fetch_remote_progress` is in-flight!
    core.set_kids_readonly_borrow_mode(true);
    release_fetch.notify_waiters();
    let flush_res = flush_handle.await.unwrap().unwrap();
    assert_eq!(
        flush_res.sent_count, 0,
        "in-flight switch to Kids borrow MUST abort POST!"
    );
    assert_eq!(
        report_posts.load(Ordering::SeqCst),
        0,
        "zero playback POSTs allowed after Kids switch!"
    );

    let _ = std::fs::remove_dir_all(&tmp);
}

#[test]
fn offline_source_picker_inherits_series_remembered_lightweight_version_and_skip_markers() {
    use crate::apple_playback::pick_offline_media_source_dto;
    use crate::session::resolve_effective_skip_markers;
    use emby_api::{ChapterDto, MediaSourceDto};

    let sample_source = |id: &str, name: &str, bitrate: u64, container: &str| MediaSourceDto {
        id: id.to_string(),
        name: Some(name.to_string()),
        container: Some(container.to_string()),
        bitrate: Some(bitrate),
        run_time_ticks: Some(27_000_000_000),
        supports_direct_play: true,
        supports_direct_stream: true,
        supports_transcoding: true,
        ..Default::default()
    };

    let sources = vec![
        sample_source("src-4k", "4K REMUX 原盘", 65_000_000, "mkv"),
        sample_source("src-1080", "1080p 轻量版", 6_000_000, "mkv"),
    ];
    let series_mem = emby_store::PlaybackTrackMemoryRecord {
        server_id: "srv-1".to_string(),
        scope_key: "series:1".to_string(),
        media_source_id: Some("ep1-src-1080".to_string()),
        media_source_name: Some("1080p 轻量版".to_string()),
        media_source_badge: None,
        audio_language: None,
        audio_label: None,
        audio_codec: None,
        audio_track_index: None,
        subtitle_mode: None,
        subtitle_language: None,
        subtitle_label: None,
        subtitle_codec: None,
        subtitle_track_index: None,
        subtitle_external_id: None,
        updated_at: 0,
    };
    let picked = pick_offline_media_source_dto(&sources, None, None, Some(&series_mem), false)
        .expect("should pick remembered lightweight source");
    assert_eq!(picked.id, "src-1080");

    let chapters = vec![
        ChapterDto {
            start_position_ticks: 0,
            name: Some("Intro".to_string()),
        },
        ChapterDto {
            start_position_ticks: 900_000_000,
            name: Some("Part 1".to_string()),
        },
        ChapterDto {
            start_position_ticks: 24_000_000_000,
            name: Some("Credits".to_string()),
        },
    ];
    let markers = resolve_effective_skip_markers(&chapters, Some(2_700_000), None, None);
    assert_eq!(markers.intro_start_ms, Some(0));
    assert_eq!(markers.intro_end_ms, Some(90_000));
    assert_eq!(markers.outro_start_ms, Some(2_400_000));
}

#[test]
fn resolve_update_route_labels_official_github_releases_accurately() {
    use crate::preferences::{resolve_update_route, GITHUB_LATEST_RELEASE_URL};

    let (_, proxy, label) = resolve_update_route(Some(GITHUB_LATEST_RELEASE_URL)).unwrap();
    assert!(proxy.is_none());
    assert_eq!(label, "GitHub Releases");

    let (_, custom_proxy, custom_label) =
        resolve_update_route(Some("http://192.168.1.10:8080/update/latest.json")).unwrap();
    assert!(custom_proxy.is_none());
    assert_eq!(custom_label, "局域网 / 自定义源");
}

#[tokio::test]
async fn kids_readonly_borrow_preserves_lock_on_nested_failure_guards_profile_switch_and_scopes_search(
) {
    let app = Router::new()
        .route(
            "/System/Info/Public",
            get(|| async {
                Json(serde_json::json!({
                    "Id": "emby-kids-atom",
                    "ServerName": "Atomic Kids Cinema",
                    "Version": "4.8.10"
                }))
            }),
        )
        .route(
            "/Users/AuthenticateByName",
            post(|| async {
                Json(serde_json::json!({
                    "AccessToken": "tok-kids-atom",
                    "ServerId": "emby-kids-atom",
                    "User": { "Id": "u-atom", "Name": "parent" }
                }))
            }),
        )
        .route(
            "/Users/u-atom/Views",
            get(|| async {
                Json(serde_json::json!({
                    "Items": [
                        { "Id": "lib-kids", "Name": "儿童动画", "CollectionType": "tvshows" },
                        { "Id": "lib-adult", "Name": "成人悬疑", "CollectionType": "movies" }
                    ]
                }))
            }),
        )
        .route(
            "/Users/u-atom/Items",
            get(|uri: axum::http::Uri| async move {
                let query = uri.query().unwrap_or("");
                let items = if query.contains("ParentId=lib-kids") {
                    serde_json::json!([{
                        "Id": "kid-anime-1",
                        "Name": "小熊星际冒险",
                        "Type": "Series"
                    }])
                } else {
                    serde_json::json!([{
                        "Id": "adult-thriller-1",
                        "Name": "小熊午夜迷案",
                        "Type": "Movie"
                    }])
                };
                Json(serde_json::json!({ "Items": items, "TotalRecordCount": 1 }))
            }),
        );

    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move {
        let _ = axum::serve(listener, app).await;
    });

    let tmp = std::env::temp_dir().join(format!(
        "frama-kids-atomic-test-{}",
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    let _ = std::fs::create_dir_all(&tmp);
    let core = EmbyCore::new(
        tmp.to_string_lossy().into_owned(),
        DeviceInfo {
            client_name: "Frama".into(),
            device_name: "Pixel 7".into(),
            device_id: "dev-kids-atom".into(),
            app_version: core_version(),
        },
    )
    .unwrap();

    let personal_srv = core
        .add_and_login_server(ServerLoginInput {
            server_kind: ServerKind::Emby,
            server_url: format!("http://{addr}"),
            username: "parent".into(),
            password: "pw".into(),
            display_name: Some("主空间服".into()),
            proxy_url: None,
        })
        .await
        .unwrap();
    let profiles = core.list_profiles().await.unwrap();
    let personal_prof = profiles[0].id.clone();
    let kids_prof = core.create_profile("儿童空间".into()).await.unwrap();
    core.switch_profile(kids_prof.id.clone()).await.unwrap();

    // 1. Read-only parent library lookup MUST NOT mutate SQLite active_profile!
    let snap = core
        .list_profile_home_libraries(personal_prof.clone())
        .await
        .unwrap()
        .expect("should resolve personal libraries without switching active profile");
    assert_eq!(snap.server_id, personal_srv.id);
    assert_eq!(snap.libraries.len(), 2);
    let active_after_peek = core
        .list_profiles()
        .await
        .unwrap()
        .into_iter()
        .find(|p| p.is_active)
        .unwrap();
    assert_eq!(
        active_after_peek.id, kids_prof.id,
        "list_profile_home_libraries MUST keep kids profile active"
    );

    // 2. Enter atomic read-only borrow
    let borrowed = core
        .enter_kids_readonly_borrow(
            personal_prof.clone(),
            personal_srv.id.clone(),
            kids_prof.id.clone(),
        )
        .await
        .unwrap();
    assert!(borrowed
        .iter()
        .any(|s| s.is_active && s.id == personal_srv.id));
    assert!(core.is_kids_readonly_borrow());

    // 3. Uncontrolled switch_profile MUST be blocked while borrow lock is active
    assert!(
        core.switch_profile(kids_prof.id.clone()).await.is_err(),
        "switch_profile must be rejected while kids_readonly_borrow is active"
    );

    // 4. Nested/concurrent failed enter_kids_readonly_borrow MUST roll back SQLite tx AND keep lock = true
    assert!(core
        .enter_kids_readonly_borrow(
            personal_prof.clone(),
            "non-existent-server-id".into(),
            kids_prof.id.clone(),
        )
        .await
        .is_err());
    assert!(
        core.is_kids_readonly_borrow(),
        "failed nested enter_kids_readonly_borrow MUST NOT clear active borrow lock!"
    );
    assert!(
        core.switch_active_server(personal_srv.id.clone())
            .await
            .is_err(),
        "personal server writes must remain blocked after nested failure"
    );

    // 5. Server-side ParentId-scoped search stays strictly inside authorized library
    let results = core
        .search_items_in_library("小熊".into(), "lib-kids".into(), 20, None)
        .await
        .unwrap();
    assert_eq!(results.len(), 1);
    assert_eq!(results[0].id, "kid-anime-1");

    // 6. Atomic exit_kids_readonly_borrow switches back to kids profile and clears lock
    let exited = core
        .exit_kids_readonly_borrow(kids_prof.id.clone())
        .await
        .unwrap();
    assert_eq!(exited.id, kids_prof.id);
    assert!(!core.is_kids_readonly_borrow());

    let _ = std::fs::remove_dir_all(&tmp);
}
