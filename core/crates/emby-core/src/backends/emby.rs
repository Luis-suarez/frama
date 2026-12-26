use std::collections::HashMap;

use emby_api::{
    build_direct_stream_url, build_external_subtitle_url, build_transcoding_stream_url,
    is_disc_image_media_source, is_hls_stream_url, ms_to_ticks, ApiError, EmbyClient,
    ItemsResponse, MediaItemDto, MediaSourceDto, PlaybackInfoResponse, PlaybackReportBody,
    PublicSystemInfo,
};
use emby_store::ServerRecord;
use url::Url;

use crate::backends::emby_query::fetch_emby_library_items_guarded;
use crate::backends::{
    AuthHeaderSpec, HomeFetchBundle, MediaProvider, PlaybackReportRequest, HOME_FAVORITE_LIMIT,
    HOME_LATEST_SECTION_LIMIT, HOME_MAX_LATEST_SECTIONS, HOME_RESUME_LIMIT,
};
use crate::mappers::{
    format_stream_label, map_library_view, map_media_card, playback_event_name,
    resolve_display_rating,
};
use crate::types::{
    CoreError, ExternalSubtitleTrack, HomeSection, LibraryQuery, MediaCard, MediaLibraryView,
    PlaybackEventKind, ServerKind, ServerLoginInput,
};

async fn fetch_single_emby_latest_section(
    api: &EmbyClient,
    active: &ServerRecord,
    base_url: &Url,
    server_kind: ServerKind,
    lib: &MediaLibraryView,
) -> Option<HomeSection> {
    let mut latest_dtos = api
        .get_latest_items(
            base_url,
            &active.user_id,
            &active.access_token,
            &lib.id,
            HOME_LATEST_SECTION_LIMIT,
        )
        .await
        .unwrap_or_default();
    if !latest_dtos.is_empty()
        && latest_dtos
            .iter()
            .all(|dto| resolve_display_rating(dto).is_none())
    {
        if let Ok(fallback) = api
            .get_library_items(
                base_url,
                &active.user_id,
                &active.access_token,
                &lib.id,
                0,
                HOME_LATEST_SECTION_LIMIT,
                Some("DateCreated,SortName"),
                Some("Descending"),
                None,
                None,
                None,
                None,
                None,
            )
            .await
        {
            let mut by_id: HashMap<String, (Option<f32>, Option<f32>)> = HashMap::new();
            for item in &fallback.items {
                if resolve_display_rating(item).is_some() {
                    by_id.insert(item.id.clone(), (item.community_rating, item.critic_rating));
                }
            }
            if !by_id.is_empty() {
                let mut matched_any = false;
                for dto in &mut latest_dtos {
                    if let Some(&(comm, crit)) = by_id.get(&dto.id) {
                        dto.community_rating = dto.community_rating.or(comm);
                        dto.critic_rating = dto.critic_rating.or(crit);
                        matched_any = true;
                    }
                }
                if !matched_any && !fallback.items.is_empty() {
                    latest_dtos = fallback.items;
                }
            }
        }
    }
    if latest_dtos.is_empty() {
        None
    } else {
        Some(HomeSection {
            id: lib.id.clone(),
            title: lib.name.clone(),
            items: latest_dtos
                .into_iter()
                .map(|dto| map_media_card(server_kind, base_url, dto))
                .collect(),
        })
    }
}

/// MediaProvider implementation shared by Emby and Jellyfin (differentiated by `kind` for auth
/// headers and capability semantics).
#[derive(Debug, Clone, Copy)]
pub(crate) struct EmbyProvider {
    kind: ServerKind,
}

impl EmbyProvider {
    pub(crate) const fn new(kind: ServerKind) -> Self {
        Self { kind }
    }
}

impl MediaProvider for EmbyProvider {
    async fn verify(
        &self,
        api: &EmbyClient,
        base_url: &Url,
    ) -> Result<(PublicSystemInfo, Url), CoreError> {
        Ok((
            api.get_public_system_info(base_url).await?,
            base_url.clone(),
        ))
    }

    async fn probe_unauthenticated_endpoint(
        &self,
        api: &EmbyClient,
        url: &Url,
    ) -> Result<(PublicSystemInfo, u64), ApiError> {
        api.probe_endpoint_latency(url).await
    }

    fn auth_headers(&self, api: &EmbyClient, active: &ServerRecord) -> AuthHeaderSpec {
        let header_name = match self.kind {
            ServerKind::Jellyfin => "Authorization",
            _ => "X-Emby-Authorization",
        };
        AuthHeaderSpec {
            auth_header_name: header_name.to_string(),
            authorization_header: api.authorization_header(Some(&active.access_token)),
            secondary_header_name: Some("X-Emby-Token".to_string()),
            secondary_header_value: Some(active.access_token.clone()),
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
        let username = input.username.trim();
        if username.is_empty() {
            return Err(CoreError::InvalidInput {
                detail: "username is empty".to_string(),
            });
        }
        let public_info = api.get_public_system_info(base_url).await?;
        let auth = api
            .authenticate_by_name(base_url, username, &input.password)
            .await?;
        let server_id = if !auth.server_id.is_empty() {
            auth.server_id
        } else {
            public_info.id
        };
        let display_name = input
            .display_name
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or(&public_info.server_name)
            .to_string();
        Ok(ServerRecord {
            id: format!("{server_id}:{}", auth.user.id),
            server_type: input.server_kind.as_storage_key().to_string(),
            name: display_name,
            base_url: base_url.to_string(),
            user_id: auth.user.id,
            username: auth.user.name,
            access_token: auth.access_token,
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
            .get_user_views(base_url, &server.user_id, &server.access_token)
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
            api.get_user_views(base_url, &active.user_id, &active.access_token),
            api.get_resume_items(
                base_url,
                &active.user_id,
                &active.access_token,
                HOME_RESUME_LIMIT
            ),
            api.get_favorite_items(
                base_url,
                &active.user_id,
                &active.access_token,
                HOME_FAVORITE_LIMIT
            ),
        );
        let server_kind = self.kind;
        let views = views_res?;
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
                    map_media_card(server_kind, base_url, dto)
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
                .map(|dto| map_media_card(server_kind, base_url, dto))
                .collect(),
            Err(ApiError::AuthFailed { message, .. }) => {
                return Err(CoreError::AuthFailed { detail: message });
            }
            Err(_) => Vec::new(),
        };
        let libraries: Vec<MediaLibraryView> = views
            .into_iter()
            .map(|dto| map_library_view(server_kind, base_url, dto))
            .collect();

        // Fetch Latest for at most the first 6 video libraries in bounded batches of 3
        // (respects Emby anti-abuse <= 4 concurrent requests while cutting Home load latency by ~2.5x).
        let target_libs: Vec<&MediaLibraryView> =
            libraries.iter().take(HOME_MAX_LATEST_SECTIONS).collect();
        let mut latest_sections = Vec::with_capacity(target_libs.len());
        for chunk in target_libs.chunks(3) {
            match chunk {
                [a, b, c] => {
                    let (ra, rb, rc) = tokio::join!(
                        fetch_single_emby_latest_section(api, active, base_url, server_kind, a),
                        fetch_single_emby_latest_section(api, active, base_url, server_kind, b),
                        fetch_single_emby_latest_section(api, active, base_url, server_kind, c),
                    );
                    latest_sections.extend([ra, rb, rc].into_iter().flatten());
                }
                [a, b] => {
                    let (ra, rb) = tokio::join!(
                        fetch_single_emby_latest_section(api, active, base_url, server_kind, a),
                        fetch_single_emby_latest_section(api, active, base_url, server_kind, b),
                    );
                    latest_sections.extend([ra, rb].into_iter().flatten());
                }
                [a] => {
                    if let Some(ra) =
                        fetch_single_emby_latest_section(api, active, base_url, server_kind, a)
                            .await
                    {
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
        fetch_emby_library_items_guarded(api, server, base_url, query).await
    }

    async fn get_item_detail_dto(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
        item_id: &str,
    ) -> Result<MediaItemDto, ApiError> {
        api.get_item_detail(base_url, &server.user_id, &server.access_token, item_id)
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
            .get_seasons(base_url, &server.user_id, &server.access_token, series_id)
            .await?)
    }

    async fn get_episodes(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
        series_id: &str,
        season_id: &str,
    ) -> Result<Vec<MediaItemDto>, CoreError> {
        Ok(api
            .get_episodes(
                base_url,
                &server.user_id,
                &server.access_token,
                series_id,
                season_id,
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
            .search_items(
                base_url,
                &server.user_id,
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
        api.set_item_played(
            base_url,
            &server.user_id,
            &server.access_token,
            item_id,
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
        api.set_item_favorite(
            base_url,
            &server.user_id,
            &server.access_token,
            item_id,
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
        person_id: &str,
        _search_keyword: &str,
        limit: u32,
    ) -> Result<Vec<MediaItemDto>, CoreError> {
        Ok(api
            .get_person_items(
                base_url,
                &server.user_id,
                &server.access_token,
                person_id,
                limit,
            )
            .await?)
    }

    async fn resolve_playback_raw(
        &self,
        api: &EmbyClient,
        active: &ServerRecord,
        base_url: &Url,
        item_id: &str,
        media_source_id: Option<&str>,
        cached_detail: Option<MediaItemDto>,
    ) -> Result<(MediaItemDto, PlaybackInfoResponse), CoreError> {
        if let Some(detail) = cached_detail {
            let pb = api
                .get_playback_info(
                    base_url,
                    &active.user_id,
                    &active.access_token,
                    item_id,
                    media_source_id,
                )
                .await?;
            return Ok((detail, pb));
        }
        let (detail_res, pb_res) = tokio::join!(
            api.get_item_detail(base_url, &active.user_id, &active.access_token, item_id),
            api.get_playback_info(
                base_url,
                &active.user_id,
                &active.access_token,
                item_id,
                media_source_id,
            ),
        );
        Ok((detail_res?, pb_res?))
    }

    fn build_stream_url(
        &self,
        active: &ServerRecord,
        base_url: &Url,
        item_id: &str,
        selected: &MediaSourceDto,
        play_session_id: &str,
    ) -> Option<String> {
        let is_iso = is_disc_image_media_source(selected);
        if is_iso {
            if let Some(hls) =
                build_transcoding_stream_url(base_url, selected.transcoding_url.as_deref())
            {
                return Some(hls);
            }
            if let Some(direct_hls) = selected
                .direct_stream_url
                .as_deref()
                .filter(|u| is_hls_stream_url(u))
            {
                return build_transcoding_stream_url(base_url, Some(direct_hls));
            }
            return None;
        }
        if selected.supports_direct_play
            || selected.supports_direct_stream
            || selected
                .direct_stream_url
                .as_deref()
                .is_some_and(|u| !u.trim().is_empty())
        {
            return build_direct_stream_url(
                base_url,
                item_id,
                &selected.id,
                play_session_id,
                &active.access_token,
                selected.direct_stream_url.as_deref(),
            );
        }
        build_transcoding_stream_url(base_url, selected.transcoding_url.as_deref())
    }

    fn build_external_subtitles(
        &self,
        active: &ServerRecord,
        base_url: &Url,
        item_id: &str,
        selected: &MediaSourceDto,
    ) -> Vec<ExternalSubtitleTrack> {
        selected
            .media_streams
            .iter()
            .filter(|s| s.stream_type.eq_ignore_ascii_case("Subtitle") && s.is_external)
            .filter_map(|s| {
                let (url, ext, mime) = build_external_subtitle_url(
                    base_url,
                    item_id,
                    &selected.id,
                    s.index,
                    s.codec.as_deref(),
                    &active.access_token,
                    s.delivery_url.as_deref(),
                )?;
                Some(ExternalSubtitleTrack {
                    emby_index: s.index,
                    label: format_stream_label(s),
                    language: s.language.clone(),
                    format: ext.to_string(),
                    mime_type: mime.to_string(),
                    url,
                    relay_url: None,
                })
            })
            .collect()
    }

    async fn send_playback_report(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
        report: &PlaybackReportRequest<'_>,
    ) -> Result<(), ApiError> {
        let payload = PlaybackReportBody {
            item_id: report.item_id.to_string(),
            media_source_id: report.media_source_id.to_string(),
            play_session_id: report.play_session_id.to_string(),
            position_ticks: ms_to_ticks(report.position_ms),
            is_paused: report.is_paused,
            can_seek: true,
            play_method: "DirectPlay".to_string(),
            event_name: playback_event_name(report.kind).map(str::to_string),
        };
        match report.kind {
            PlaybackEventKind::Start => {
                api.report_playback_start(base_url, &server.access_token, &payload)
                    .await
            }
            PlaybackEventKind::Progress | PlaybackEventKind::Paused | PlaybackEventKind::Seeked => {
                api.report_playback_progress(base_url, &server.access_token, &payload)
                    .await
            }
            PlaybackEventKind::Stopped => {
                api.report_playback_stopped(base_url, &server.access_token, &payload)
                    .await
            }
        }
    }
}
