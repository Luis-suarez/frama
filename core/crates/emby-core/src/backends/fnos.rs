use std::collections::HashMap;

use emby_api::{
    ApiError, EmbyClient, ItemsResponse, MediaItemDto, MediaSourceDto, PlaybackInfoResponse,
    PublicSystemInfo,
};
use emby_store::ServerRecord;
use url::Url;

use crate::backends::{
    build_direct_external_subtitles, pick_direct_or_hls_stream_url, AuthHeaderSpec,
    HomeFetchBundle, MediaProvider, PlaybackReportRequest, HOME_FAVORITE_LIMIT,
    HOME_LATEST_SECTION_LIMIT, HOME_MAX_LATEST_SECTIONS, HOME_RESUME_LIMIT,
};
use crate::mappers::{map_library_view, map_media_card};
use crate::types::{
    CoreError, ExternalSubtitleTrack, HomeSection, LibraryQuery, MediaCard, MediaLibraryView,
    ServerKind, ServerLoginInput,
};

#[derive(Debug, Clone, Copy)]
pub(crate) struct FnOsProvider;

impl MediaProvider for FnOsProvider {
    async fn verify(
        &self,
        api: &EmbyClient,
        base_url: &Url,
    ) -> Result<(PublicSystemInfo, Url), CoreError> {
        Ok(api.fnos_get_version_with_redirect(base_url).await?)
    }

    async fn probe_unauthenticated_endpoint(
        &self,
        api: &EmbyClient,
        url: &Url,
    ) -> Result<(PublicSystemInfo, u64), ApiError> {
        api.fnos_probe_latency(url).await
    }

    fn auth_headers(&self, _api: &EmbyClient, active: &ServerRecord) -> AuthHeaderSpec {
        let signing_secret = if active.auth_extra.trim().is_empty() {
            "trimemedia-web".to_string()
        } else {
            active.auth_extra.clone()
        };
        AuthHeaderSpec {
            auth_header_name: "Authorization".to_string(),
            authorization_header: active.access_token.clone(),
            secondary_header_name: Some("X-Trim-Client".to_string()),
            secondary_header_value: Some("web".to_string()),
            fnos_signing_secret: Some(signing_secret),
        }
    }

    async fn login(
        &self,
        api: &EmbyClient,
        base_url: &Url,
        input: &ServerLoginInput,
        now: i64,
    ) -> Result<ServerRecord, CoreError> {
        let username = input.username.trim();
        if username.is_empty() {
            return Err(CoreError::InvalidInput {
                detail: "请输入飞牛账号".to_string(),
            });
        }
        let login = api.fnos_login(base_url, username, &input.password).await?;
        let display_name = input
            .display_name
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or(&login.server_name)
            .to_string();
        Ok(ServerRecord {
            id: format!("fnos:{}:{}", login.server_id, login.user_id),
            server_type: input.server_kind.as_storage_key().to_string(),
            name: display_name,
            base_url: login.resolved_base_url,
            user_id: login.user_id,
            username: login.username,
            access_token: login.token,
            auth_extra: login.secret,
            proxy_url: None,
            is_active: true,
            created_at: now,
            updated_at: now,
        })
    }

    async fn get_library_views(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
    ) -> Result<Vec<MediaItemDto>, CoreError> {
        Ok(api
            .fnos_get_libraries(base_url, &server.access_token, &server.auth_extra)
            .await?)
    }

    async fn fetch_home_bundle(
        &self,
        api: &EmbyClient,
        active: &ServerRecord,
        base_url: &Url,
    ) -> Result<HomeFetchBundle, CoreError> {
        let mut resume_parent_series: HashMap<String, String> = HashMap::new();
        let (views_res, resume_res, fav_res) = tokio::join!(
            api.fnos_get_libraries(base_url, &active.access_token, &active.auth_extra),
            api.fnos_get_continue_watching(
                base_url,
                &active.access_token,
                &active.auth_extra,
                HOME_RESUME_LIMIT
            ),
            api.fnos_get_favorites(
                base_url,
                &active.access_token,
                &active.auth_extra,
                HOME_FAVORITE_LIMIT,
            ),
        );
        let libraries: Vec<MediaLibraryView> = views_res?
            .into_iter()
            .map(|dto| map_library_view(ServerKind::FnOs, base_url, dto))
            .collect();
        let resume_items: Vec<MediaCard> = match resume_res {
            Ok(dtos) => dtos
                .into_iter()
                .map(|dto| {
                    if let Some(sid) = dto
                        .series_id
                        .as_deref()
                        .map(str::trim)
                        .filter(|s| !s.is_empty())
                    {
                        resume_parent_series.insert(dto.id.clone(), sid.to_string());
                    } else if let Some(sea_id) = dto
                        .season_id
                        .as_deref()
                        .map(str::trim)
                        .filter(|s| !s.is_empty())
                    {
                        resume_parent_series.insert(dto.id.clone(), sea_id.to_string());
                    }
                    map_media_card(ServerKind::FnOs, base_url, dto)
                })
                .collect(),
            Err(ApiError::AuthFailed { message, .. }) => {
                return Err(CoreError::AuthFailed { detail: message });
            }
            Err(_) => Vec::new(),
        };
        let favorite_items: Vec<MediaCard> = match fav_res {
            Ok(dtos) => dtos
                .into_iter()
                .map(|dto| map_media_card(ServerKind::FnOs, base_url, dto))
                .collect(),
            Err(ApiError::AuthFailed { message, .. }) => {
                return Err(CoreError::AuthFailed { detail: message });
            }
            Err(_) => Vec::new(),
        };
        async fn fetch_fnos_latest_section(
            api: &EmbyClient,
            active: &ServerRecord,
            base_url: &Url,
            lib: &MediaLibraryView,
        ) -> Option<HomeSection> {
            let inferred_types = match lib.collection_type.as_deref() {
                Some("tvshows") => Some("Series"),
                Some("movies") => Some("Movie"),
                _ => None,
            };
            let latest_dtos = api
                .fnos_get_items(
                    base_url,
                    &active.access_token,
                    &active.auth_extra,
                    &lib.id,
                    0,
                    HOME_LATEST_SECTION_LIMIT,
                    Some("DateCreated"),
                    Some("Descending"),
                    inferred_types,
                    None,
                    None,
                    None,
                )
                .await
                .map(|r| r.items)
                .unwrap_or_default();
            if latest_dtos.is_empty() {
                None
            } else {
                Some(HomeSection {
                    id: lib.id.clone(),
                    title: lib.name.clone(),
                    items: latest_dtos
                        .into_iter()
                        .map(|dto| map_media_card(ServerKind::FnOs, base_url, dto))
                        .collect(),
                })
            }
        }

        let target_libs: Vec<&MediaLibraryView> =
            libraries.iter().take(HOME_MAX_LATEST_SECTIONS).collect();
        let mut latest_sections = Vec::with_capacity(target_libs.len());
        for chunk in target_libs.chunks(3) {
            match chunk {
                [a, b, c] => {
                    let (ra, rb, rc) = tokio::join!(
                        fetch_fnos_latest_section(api, active, base_url, a),
                        fetch_fnos_latest_section(api, active, base_url, b),
                        fetch_fnos_latest_section(api, active, base_url, c),
                    );
                    latest_sections.extend([ra, rb, rc].into_iter().flatten());
                }
                [a, b] => {
                    let (ra, rb) = tokio::join!(
                        fetch_fnos_latest_section(api, active, base_url, a),
                        fetch_fnos_latest_section(api, active, base_url, b),
                    );
                    latest_sections.extend([ra, rb].into_iter().flatten());
                }
                [a] => {
                    if let Some(ra) = fetch_fnos_latest_section(api, active, base_url, a).await {
                        latest_sections.push(ra);
                    }
                }
                _ => {}
            }
        }
        Ok(HomeFetchBundle {
            libraries,
            resume_items,
            favorite_items,
            latest_sections,
            resume_parent_series,
        })
    }

    async fn get_library_items(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
        query: &LibraryQuery,
    ) -> Result<ItemsResponse, CoreError> {
        Ok(api
            .fnos_get_items(
                base_url,
                &server.access_token,
                &server.auth_extra,
                &query.parent_id,
                query.start_index,
                query.limit,
                query.sort_by.as_deref(),
                query.sort_order.as_deref(),
                query.include_item_types.as_deref(),
                query.filters.as_deref(),
                query.min_year,
                query.max_year,
            )
            .await?)
    }

    async fn get_item_detail_dto(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
        item_id: &str,
    ) -> Result<MediaItemDto, ApiError> {
        api.fnos_get_item_detail(base_url, &server.access_token, &server.auth_extra, item_id)
            .await
    }

    async fn get_seasons(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
        series_id: &str,
    ) -> Result<Vec<MediaItemDto>, CoreError> {
        Ok(api
            .fnos_get_children(
                base_url,
                &server.access_token,
                &server.auth_extra,
                series_id,
                "season",
            )
            .await?)
    }

    async fn get_episodes(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
        _series_id: &str,
        season_id: &str,
    ) -> Result<Vec<MediaItemDto>, CoreError> {
        Ok(api
            .fnos_get_children(
                base_url,
                &server.access_token,
                &server.auth_extra,
                season_id,
                "episode",
            )
            .await?)
    }

    async fn search_items(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
        keyword: &str,
        limit: u32,
        include_item_types: Option<&str>,
    ) -> Result<Vec<MediaItemDto>, CoreError> {
        Ok(api
            .fnos_search(
                base_url,
                &server.access_token,
                &server.auth_extra,
                keyword,
                limit,
                include_item_types,
            )
            .await?)
    }

    async fn set_item_played(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
        item_id: &str,
        played: bool,
    ) -> Result<(), CoreError> {
        api.fnos_set_flag(
            base_url,
            &server.access_token,
            &server.auth_extra,
            item_id,
            "watched",
            played,
        )
        .await?;
        Ok(())
    }

    async fn set_item_favorite(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
        item_id: &str,
        favorite: bool,
    ) -> Result<(), CoreError> {
        api.fnos_set_flag(
            base_url,
            &server.access_token,
            &server.auth_extra,
            item_id,
            "favorite",
            favorite,
        )
        .await?;
        Ok(())
    }

    async fn get_person_items(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
        _person_id: &str,
        search_keyword: &str,
        limit: u32,
    ) -> Result<Vec<MediaItemDto>, CoreError> {
        Ok(api
            .fnos_search(
                base_url,
                &server.access_token,
                &server.auth_extra,
                search_keyword,
                limit,
                None,
            )
            .await?)
    }

    async fn resolve_playback_raw(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
        item_id: &str,
        _media_source_id: Option<&str>,
        _cached_detail: Option<MediaItemDto>,
    ) -> Result<(MediaItemDto, PlaybackInfoResponse), CoreError> {
        Ok(api
            .fnos_resolve_playback(base_url, &server.access_token, &server.auth_extra, item_id)
            .await?)
    }

    fn build_stream_url(
        &self,
        _server: &ServerRecord,
        _base_url: &Url,
        _item_id: &str,
        selected: &MediaSourceDto,
        _play_session_id: &str,
    ) -> Option<String> {
        pick_direct_or_hls_stream_url(selected)
    }

    fn build_external_subtitles(
        &self,
        _server: &ServerRecord,
        _base_url: &Url,
        _item_id: &str,
        selected: &MediaSourceDto,
    ) -> Vec<ExternalSubtitleTrack> {
        build_direct_external_subtitles(selected)
    }

    async fn send_playback_report(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
        report: &PlaybackReportRequest<'_>,
    ) -> Result<(), ApiError> {
        api.fnos_report_progress(
            base_url,
            &server.access_token,
            &server.auth_extra,
            report.item_id,
            report.media_source_id,
            report.position_ms,
        )
        .await
    }
}
