use std::collections::HashMap;

use emby_api::{
    plex_token_fingerprint, ApiError, EmbyClient, ItemsResponse, MediaItemDto, MediaSourceDto,
    PlaybackInfoResponse, PublicSystemInfo,
};
use emby_store::ServerRecord;
use url::Url;

use crate::backends::{
    build_direct_external_subtitles, pick_direct_or_hls_stream_url, AuthHeaderSpec,
    HomeFetchBundle, MediaProvider, PlaybackReportRequest, HOME_LATEST_SECTION_LIMIT,
    HOME_MAX_LATEST_SECTIONS, HOME_RESUME_LIMIT,
};
use crate::mappers::{map_library_view, map_media_card};
use crate::routing::is_loopback_url;
use crate::types::{
    CoreError, ExternalSubtitleTrack, HomeSection, LibraryQuery, MediaCard, MediaLibraryView,
    PlaybackEventKind, ServerKind, ServerLoginInput,
};

#[derive(Debug, Clone, Copy)]
pub(crate) struct PlexProvider;

impl MediaProvider for PlexProvider {
    async fn verify(
        &self,
        api: &EmbyClient,
        base_url: &Url,
    ) -> Result<(PublicSystemInfo, Url), CoreError> {
        Ok((
            api.plex_get_identity(base_url, None).await?,
            base_url.clone(),
        ))
    }

    async fn probe_unauthenticated_endpoint(
        &self,
        api: &EmbyClient,
        url: &Url,
    ) -> Result<(PublicSystemInfo, u64), ApiError> {
        api.plex_probe_latency(url).await
    }

    fn auth_headers(&self, _api: &EmbyClient, active: &ServerRecord) -> AuthHeaderSpec {
        AuthHeaderSpec {
            auth_header_name: "X-Plex-Token".to_string(),
            authorization_header: active.access_token.clone(),
            secondary_header_name: None,
            secondary_header_value: None,
            fnos_signing_secret: None,
        }
    }

    async fn login(
        &self,
        api: &EmbyClient,
        base_url: &Url,
        input: &ServerLoginInput,
        now: i64,
    ) -> Result<ServerRecord, CoreError> {
        // Plex authenticates via X-Plex-Token (supplied via password field or PIN flow).
        let input_token = if !input.password.trim().is_empty() {
            input.password.trim()
        } else {
            input.username.trim()
        };
        if input_token.is_empty() {
            return Err(CoreError::InvalidInput {
                detail: "请提供 Plex Token 或先完成 PIN 码授权".to_string(),
            });
        }
        // Prefer unauthenticated /identity first so credentials are not sent before validating target PMS;
        // fall back to authenticated root only if anonymous /identity is unavailable.
        let identity = match api.plex_get_identity(base_url, None).await {
            Ok(info) => info,
            Err(_) => api.plex_get_identity(base_url, Some(input_token)).await?,
        };

        // Attempt official plex.tv account identity & per-server accessToken exchange when reachable
        // (skipped for local loopback test endpoints unless an explicit plex_tv_base override is set).
        let query_plex_tv = api.has_plex_tv_override() || !is_loopback_url(base_url);
        let plex_account = if query_plex_tv {
            api.plex_get_account_user(input_token).await.ok()
        } else {
            None
        };
        let discovered_server_token = if query_plex_tv {
            api.plex_resolve_server_token(input_token, &identity.id)
                .await
                .ok()
                .flatten()
        } else {
            None
        };

        // Prefer server-scoped token from plex.tv/api/v2/resources if it can access library sections;
        // otherwise fall back to validating the supplied token directly (e.g. local/manual PMS token).
        let effective_token = if let Some(scoped_tok) = discovered_server_token {
            if api.plex_get_sections(base_url, &scoped_tok).await.is_ok() {
                scoped_tok
            } else {
                let _ = api.plex_get_sections(base_url, input_token).await?;
                input_token.to_string()
            }
        } else {
            let _ = api.plex_get_sections(base_url, input_token).await?;
            input_token.to_string()
        };

        let manual_username = {
            let u = input.username.trim();
            (!u.is_empty() && u != input_token).then_some(u)
        };
        let (stable_user_id, username) = if let Some(account) = plex_account {
            let uname = manual_username
                .map(str::to_string)
                .unwrap_or(account.username);
            (account.id, uname)
        } else {
            let fp = plex_token_fingerprint(&effective_token);
            let uname = manual_username
                .map(str::to_string)
                .unwrap_or_else(|| format!("Plex 用户 ({})", &fp[..6]));
            (format!("tok-{fp}"), uname)
        };
        let display_name = input
            .display_name
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or(&identity.server_name)
            .to_string();
        Ok(ServerRecord {
            id: format!("plex:{}:{}", identity.id, stable_user_id),
            server_type: input.server_kind.as_storage_key().to_string(),
            name: display_name,
            base_url: base_url.to_string(),
            user_id: stable_user_id,
            username,
            access_token: effective_token,
            auth_extra: String::new(),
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
            .plex_get_sections(base_url, &server.access_token)
            .await?)
    }

    async fn fetch_home_bundle(
        &self,
        api: &EmbyClient,
        active: &ServerRecord,
        base_url: &Url,
    ) -> Result<HomeFetchBundle, CoreError> {
        let mut resume_parent_series: HashMap<String, String> = HashMap::new();
        let (views_res, resume_res) = tokio::join!(
            api.plex_get_sections(base_url, &active.access_token),
            api.plex_get_continue_watching(base_url, &active.access_token, HOME_RESUME_LIMIT),
        );
        let libraries: Vec<MediaLibraryView> = views_res?
            .into_iter()
            .map(|dto| map_library_view(ServerKind::Plex, base_url, dto))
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
                    }
                    map_media_card(ServerKind::Plex, base_url, dto)
                })
                .collect(),
            Err(ApiError::AuthFailed { message, .. }) => {
                return Err(CoreError::AuthFailed { detail: message });
            }
            Err(_) => Vec::new(),
        };
        async fn fetch_plex_latest_section(
            api: &EmbyClient,
            active: &ServerRecord,
            base_url: &Url,
            lib: &MediaLibraryView,
        ) -> Option<HomeSection> {
            let latest_dtos = api
                .plex_get_section_recent(
                    base_url,
                    &active.access_token,
                    &lib.id,
                    HOME_LATEST_SECTION_LIMIT,
                )
                .await
                .unwrap_or_default();
            if latest_dtos.is_empty() {
                None
            } else {
                Some(HomeSection {
                    id: lib.id.clone(),
                    title: lib.name.clone(),
                    items: latest_dtos
                        .into_iter()
                        .map(|dto| map_media_card(ServerKind::Plex, base_url, dto))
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
                        fetch_plex_latest_section(api, active, base_url, a),
                        fetch_plex_latest_section(api, active, base_url, b),
                        fetch_plex_latest_section(api, active, base_url, c),
                    );
                    latest_sections.extend([ra, rb, rc].into_iter().flatten());
                }
                [a, b] => {
                    let (ra, rb) = tokio::join!(
                        fetch_plex_latest_section(api, active, base_url, a),
                        fetch_plex_latest_section(api, active, base_url, b),
                    );
                    latest_sections.extend([ra, rb].into_iter().flatten());
                }
                [a] => {
                    if let Some(ra) = fetch_plex_latest_section(api, active, base_url, a).await {
                        latest_sections.push(ra);
                    }
                }
                _ => {}
            }
        }
        Ok(HomeFetchBundle {
            libraries,
            resume_items,
            favorite_items: Vec::new(),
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
            .plex_get_section_items(
                base_url,
                &server.access_token,
                &query.parent_id,
                query.start_index,
                query.limit,
                query.sort_by.as_deref(),
                query.sort_order.as_deref(),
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
        api.plex_get_metadata(base_url, &server.access_token, item_id)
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
            .plex_get_children(base_url, &server.access_token, series_id)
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
            .plex_get_children(base_url, &server.access_token, season_id)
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
            .plex_search(
                base_url,
                &server.access_token,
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
        api.plex_set_played(base_url, &server.access_token, item_id, played)
            .await?;
        Ok(())
    }

    async fn set_item_favorite(
        &self,
        _api: &EmbyClient,
        _server: &ServerRecord,
        _base_url: &Url,
        _item_id: &str,
        _favorite: bool,
    ) -> Result<(), CoreError> {
        Err(CoreError::InvalidInput {
            detail: "Plex 服务器暂不支持服务端收藏标记".to_string(),
        })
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
            .plex_search(base_url, &server.access_token, search_keyword, limit, None)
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
            .plex_resolve_playback(base_url, &server.access_token, item_id)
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
        let state = match report.kind {
            PlaybackEventKind::Stopped => "stopped",
            PlaybackEventKind::Paused => "paused",
            _ if report.is_paused => "paused",
            _ => "playing",
        };
        api.plex_report_timeline(
            base_url,
            &server.access_token,
            report.item_id,
            state,
            report.position_ms,
            report.duration_ms,
        )
        .await
    }
}
