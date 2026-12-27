use super::*;
use axum::http::Uri;
use axum::routing::get;
use axum::{Json, Router};
use emby_api::{DeviceHeaderInfo, UserDataDto};
use std::collections::HashMap;
use tokio::net::TcpListener;

fn parse_query_map(uri: &Uri) -> HashMap<String, String> {
    url::form_urlencoded::parse(uri.query().unwrap_or("").as_bytes())
        .into_owned()
        .collect()
}

fn test_server_record(base_url: &str) -> ServerRecord {
    ServerRecord {
        id: "srv-test:u1".to_string(),
        server_type: "emby".to_string(),
        name: "TestProxy".to_string(),
        base_url: base_url.to_string(),
        user_id: "u1".to_string(),
        username: "tester".to_string(),
        access_token: "test-token".to_string(),
        auth_extra: String::new(),
        proxy_url: None,
        is_active: true,
        created_at: 1,
        updated_at: 1,
    }
}

fn test_client() -> EmbyClient {
    EmbyClient::new(DeviceHeaderInfo {
        client_name: "FramaTest".to_string(),
        device_name: "TV".to_string(),
        device_id: "dev-1".to_string(),
        app_version: "0.2.0".to_string(),
    })
    .unwrap()
}

#[tokio::test]
async fn emby_library_query_guards_recover_from_parent_id_proxy_filtering_and_sort_quirks() {
    let app = Router::new()
        .route(
            "/Users/u1/Items/Resume",
            get(|uri: Uri| async move {
                let q = parse_query_map(&uri);
                assert_eq!(q.get("ParentId").map(String::as_str), Some("lib-eu"));
                Json(serde_json::json!({
                    "Items": [
                        {
                            "Id": "mov-godfather",
                            "Name": "教父",
                            "Type": "Movie",
                            "ParentId": "lib-eu",
                            "ProductionYear": 1972,
                            "CommunityRating": 9.3,
                            "UserData": {
                                "PlaybackPositionTicks": 12000000000_u64,
                                "PlayedPercentage": 25.0,
                                "Played": false,
                                "IsFavorite": true,
                                "LastPlayedDate": "2026-12-25T02:00:00Z"
                            }
                        }
                    ],
                    "TotalRecordCount": 1
                }))
            }),
        )
        .route(
            "/Users/u1/Items",
            get(|uri: Uri| async move {
                let q = parse_query_map(&uri);
                let has_parent = q.contains_key("ParentId");
                let has_ancestor = q.contains_key("AncestorIds");
                let is_fav = q.get("IsFavorite").map(String::as_str) == Some("true")
                    || q.get("Filters").is_some_and(|f| f.contains("IsFavorite"));
                let is_unplayed = q.get("IsPlayed").map(String::as_str) == Some("false")
                    || q.get("Filters").is_some_and(|f| f.contains("IsUnplayed"));
                let is_played_only = q.get("IsPlayed").map(String::as_str) == Some("true")
                    || q.get("Filters").is_some_and(|f| f.contains("IsPlayed"));

                // Simulate broken ParentId-caching reverse proxy ignoring Favorite / Year / Unplayed / DatePlayed.
                if has_parent {
                    return Json(serde_json::json!({
                        "Items": [
                            {
                                "Id": "mov-2026-unwatched",
                                "Name": "2026新片",
                                "Type": "Movie",
                                "ProductionYear": 2026,
                                "UserData": { "Played": false, "IsFavorite": false }
                            },
                            {
                                "Id": "mov-1987-watched",
                                "Name": "1987老片",
                                "Type": "Movie",
                                "ProductionYear": 1987,
                                "UserData": { "Played": true, "IsFavorite": false }
                            }
                        ],
                        "TotalRecordCount": 7546
                    }));
                }

                // Global favorites endpoint (no ParentId/AncestorIds): works cleanly!
                if !has_ancestor && is_fav {
                    return Json(serde_json::json!({
                        "Items": [
                            {
                                "Id": "mov-fav-eu",
                                "Name": "收藏电影",
                                "Type": "Movie",
                                "ProductionYear": 2024,
                                "CommunityRating": 8.9,
                                "UserData": { "Played": false, "IsFavorite": true }
                            },
                            {
                                "Id": "ser-fav-other",
                                "Name": "收藏剧集",
                                "Type": "Series",
                                "ProductionYear": 2024,
                                "UserData": { "Played": false, "IsFavorite": true }
                            }
                        ],
                        "TotalRecordCount": 2
                    }));
                }

                // AncestorIds retries:
                if has_ancestor && is_fav {
                    // Simulate AncestorIds also failing for Favorite so Guard 1 reaches global fallback.
                    return Json(serde_json::json!({
                        "Items": [
                            {
                                "Id": "mov-not-fav",
                                "Name": "未收藏",
                                "Type": "Movie",
                                "ProductionYear": 2025,
                                "UserData": { "Played": false, "IsFavorite": false }
                            }
                        ],
                        "TotalRecordCount": 1
                    }));
                }

                if has_ancestor && (q.contains_key("Years") || q.contains_key("MinPremiereDate")) {
                    return Json(serde_json::json!({
                        "Items": [
                            {
                                "Id": "mov-2025",
                                "Name": "2025佳片",
                                "Type": "Movie",
                                "ProductionYear": 2025,
                                "UserData": { "Played": false, "IsFavorite": false }
                            }
                        ],
                        "TotalRecordCount": 1
                    }));
                }

                if has_ancestor && is_unplayed {
                    return Json(serde_json::json!({
                        "Items": [
                            {
                                "Id": "mov-unplayed-only",
                                "Name": "纯未看",
                                "Type": "Movie",
                                "ProductionYear": 2024,
                                "UserData": { "Played": false, "IsFavorite": false }
                            }
                        ],
                        "TotalRecordCount": 1
                    }));
                }

                if has_ancestor && is_played_only {
                    return Json(serde_json::json!({
                        "Items": [
                            {
                                "Id": "mov-played-older",
                                "Name": "十二怒汉",
                                "Type": "Movie",
                                "ProductionYear": 1957,
                                "UserData": {
                                    "Played": true,
                                    "IsFavorite": false,
                                    "LastPlayedDate": "2026-12-24T10:00:00Z"
                                }
                            }
                        ],
                        "TotalRecordCount": 1
                    }));
                }

                Json(serde_json::json!({ "Items": [], "TotalRecordCount": 0 }))
            }),
        );

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });

    let api = test_client();
    let base = Url::parse(&format!("http://{addr}/")).unwrap();
    let srv = test_server_record(base.as_str());

    // Guard 1: Favorite filter falls back to global favorites & filters by Movie type.
    let fav_resp = fetch_emby_library_items_guarded(
        &api,
        &srv,
        &base,
        &LibraryQuery {
            parent_id: "lib-eu".to_string(),
            start_index: 0,
            limit: 42,
            sort_by: Some("CommunityRating,SortName".to_string()),
            sort_order: Some("Descending".to_string()),
            include_item_types: Some("Movie".to_string()),
            filters: Some("IsFavorite".to_string()),
            min_year: None,
            max_year: None,
            genre: None,
        },
    )
    .await
    .unwrap();
    assert_eq!(fav_resp.total_record_count, 1);
    assert_eq!(fav_resp.items.len(), 1);
    assert_eq!(fav_resp.items[0].id, "mov-fav-eu");

    // Guard 2: Year filter recovers via AncestorIds + alternate date query.
    let year_resp = fetch_emby_library_items_guarded(
        &api,
        &srv,
        &base,
        &LibraryQuery {
            parent_id: "lib-eu".to_string(),
            start_index: 0,
            limit: 42,
            sort_by: Some("DateCreated,SortName".to_string()),
            sort_order: Some("Descending".to_string()),
            include_item_types: Some("Movie".to_string()),
            filters: None,
            min_year: Some(2024),
            max_year: None,
            genre: None,
        },
    )
    .await
    .unwrap();
    assert_eq!(year_resp.items.len(), 1);
    assert_eq!(year_resp.items[0].id, "mov-2025");

    // Guard 3: Unplayed filter recovers via AncestorIds and removes played movies.
    let unplayed_resp = fetch_emby_library_items_guarded(
        &api,
        &srv,
        &base,
        &LibraryQuery {
            parent_id: "lib-eu".to_string(),
            start_index: 0,
            limit: 42,
            sort_by: Some("DateCreated,SortName".to_string()),
            sort_order: Some("Descending".to_string()),
            include_item_types: Some("Movie".to_string()),
            filters: Some("IsUnplayed".to_string()),
            min_year: None,
            max_year: None,
            genre: None,
        },
    )
    .await
    .unwrap();
    assert_eq!(unplayed_resp.items.len(), 1);
    assert_eq!(unplayed_resp.items[0].id, "mov-unplayed-only");

    // Guard 4: DatePlayed promotes Resume + Played items ahead of unplayed 2026 items.
    let played_resp = fetch_emby_library_items_guarded(
        &api,
        &srv,
        &base,
        &LibraryQuery {
            parent_id: "lib-eu".to_string(),
            start_index: 0,
            limit: 42,
            sort_by: Some("DatePlayed,SortName".to_string()),
            sort_order: Some("Descending".to_string()),
            include_item_types: Some("Movie".to_string()),
            filters: None,
            min_year: None,
            max_year: None,
            genre: None,
        },
    )
    .await
    .unwrap();
    assert_eq!(played_resp.items[0].id, "mov-godfather");
    assert_eq!(played_resp.items[1].id, "mov-played-older");
}

#[test]
fn sort_dtos_locally_orders_by_last_played_date_desc_and_rating_desc() {
    let mut items = vec![
        MediaItemDto {
            id: "a".to_string(),
            name: "A".to_string(),
            community_rating: Some(7.5),
            user_data: Some(UserDataDto {
                played: true,
                last_played_date: Some("2026-12-20T00:00:00Z".to_string()),
                ..Default::default()
            }),
            ..Default::default()
        },
        MediaItemDto {
            id: "b".to_string(),
            name: "B".to_string(),
            community_rating: Some(9.1),
            user_data: Some(UserDataDto {
                played: true,
                last_played_date: Some("2026-12-25T00:00:00Z".to_string()),
                ..Default::default()
            }),
            ..Default::default()
        },
    ];
    sort_dtos_locally(&mut items, Some("DatePlayed"), false);
    assert_eq!(items[0].id, "b");
    sort_dtos_locally(&mut items, Some("CommunityRating"), true);
    assert_eq!(items[0].id, "a");
}

#[tokio::test]
async fn year_binary_probe_recovers_2020_2023_items_when_proxy_ignores_all_year_filters() {
    // Catalog sorted by ProductionYear DESC: [2026, 2025, 2024, 2023, 2022, 2021, 2018, 2015]
    let catalog = [
        ("id-2026", "片2026", 2026),
        ("id-2025", "片2025", 2025),
        ("id-2024", "片2024", 2024),
        ("id-2023", "片2023", 2023),
        ("id-2022", "片2022", 2022),
        ("id-2021", "片2021", 2021),
        ("id-2018", "片2018", 2018),
        ("id-2015", "片2015", 2015),
    ];
    let app = Router::new().route(
        "/Users/u1/Items",
        get(move |uri: Uri| async move {
            let q = parse_query_map(&uri);
            let start = q
                .get("StartIndex")
                .and_then(|s| s.parse::<usize>().ok())
                .unwrap_or(0);
            let limit = q
                .get("Limit")
                .and_then(|s| s.parse::<usize>().ok())
                .unwrap_or(42);
            // Proxy deliberately IGNORES Years / MinPremiereDate / MaxPremiereDate!
            let slice: Vec<_> = catalog
                .iter()
                .skip(start)
                .take(limit)
                .map(|(id, name, year)| {
                    serde_json::json!({
                        "Id": id,
                        "Name": name,
                        "Type": "Series",
                        "ProductionYear": year,
                        "UserData": { "Played": false, "IsFavorite": false }
                    })
                })
                .collect();
            Json(serde_json::json!({
                "Items": slice,
                "TotalRecordCount": catalog.len()
            }))
        }),
    );
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });

    let api = test_client();
    let base = Url::parse(&format!("http://{addr}/")).unwrap();
    let srv = test_server_record(base.as_str());

    let resp = fetch_emby_library_items_guarded(
        &api,
        &srv,
        &base,
        &LibraryQuery {
            parent_id: "lib-tv".to_string(),
            start_index: 0,
            limit: 42,
            sort_by: Some("DateCreated,SortName".to_string()),
            sort_order: Some("Descending".to_string()),
            include_item_types: Some("Series".to_string()),
            filters: None,
            min_year: Some(2020),
            max_year: Some(2023),
            genre: None,
        },
    )
    .await
    .unwrap();

    let years: Vec<u32> = resp
        .items
        .iter()
        .filter_map(|it| it.production_year)
        .collect();
    assert_eq!(years.len(), 3);
    assert!(years.iter().all(|&y| (2020..=2023).contains(&y)));
}
