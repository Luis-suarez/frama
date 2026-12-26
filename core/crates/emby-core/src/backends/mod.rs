pub(crate) mod emby;
pub(crate) mod emby_query;
pub(crate) mod fnos;
pub(crate) mod plex;

use std::collections::HashMap;

use emby_api::{
    normalize_subtitle_format, ticks_to_ms, ApiError, EmbyClient, ItemsResponse, MediaItemDto,
    MediaSourceDto, PlaybackInfoResponse, PublicSystemInfo,
};
use emby_store::ServerRecord;
use url::Url;

use crate::mappers::format_stream_label;
use crate::types::{
    CoreError, ExternalSubtitleTrack, HomeSection, LibraryQuery, MediaCard, MediaLibraryView,
    PlaybackEventKind, ServerAuthContext, ServerKind, ServerLoginInput, ServerPublicInfo,
};

pub(crate) const HOME_RESUME_LIMIT: u32 = 20;
pub(crate) const HOME_FAVORITE_LIMIT: u32 = 24;
pub(crate) const HOME_LATEST_SECTION_LIMIT: u32 = 30;
pub(crate) const HOME_MAX_LATEST_SECTIONS: usize = 6;

pub(crate) struct HomeFetchBundle {
    pub libraries: Vec<MediaLibraryView>,
    pub resume_items: Vec<MediaCard>,
    pub favorite_items: Vec<MediaCard>,
    pub latest_sections: Vec<HomeSection>,
    pub resume_parent_series: HashMap<String, String>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct RemoteProgressSnapshot {
    pub position_ms: u64,
    pub played: bool,
    pub duration_ms: Option<u64>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum RemoteProgressState {
    Known(RemoteProgressSnapshot),
    Unknown,
}

pub(crate) struct AuthHeaderSpec {
    pub auth_header_name: String,
    pub authorization_header: String,
    pub secondary_header_name: Option<String>,
    pub secondary_header_value: Option<String>,
    pub fnos_signing_secret: Option<String>,
}

pub(crate) struct PlaybackReportRequest<'a> {
    pub item_id: &'a str,
    pub media_source_id: &'a str,
    pub play_session_id: &'a str,
    pub kind: PlaybackEventKind,
    pub position_ms: u64,
    pub is_paused: bool,
    pub duration_ms: Option<u64>,
}

/// Unified compile-time contract implemented by every media server backend (Emby/Jellyfin, Plex,
/// fnOS). All backend-specific routing enters through [`provider_for`] / [`provider_for_server`].
pub(crate) trait MediaProvider {
    async fn verify(
        &self,
        api: &EmbyClient,
        base_url: &Url,
    ) -> Result<(PublicSystemInfo, Url), CoreError>;

    async fn probe_unauthenticated_endpoint(
        &self,
        api: &EmbyClient,
        url: &Url,
    ) -> Result<(PublicSystemInfo, u64), ApiError>;

    fn auth_headers(&self, api: &EmbyClient, active: &ServerRecord) -> AuthHeaderSpec;

    async fn login(
        &self,
        api: &EmbyClient,
        base_url: &Url,
        input: &ServerLoginInput,
        now: i64,
    ) -> Result<ServerRecord, CoreError>;

    async fn get_library_views(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
    ) -> Result<Vec<MediaItemDto>, CoreError>;

    async fn fetch_home_bundle(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
    ) -> Result<HomeFetchBundle, CoreError>;

    async fn get_library_items(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
        query: &LibraryQuery,
    ) -> Result<ItemsResponse, CoreError>;

    async fn get_item_detail_dto(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
        item_id: &str,
    ) -> Result<MediaItemDto, ApiError>;

    async fn get_seasons(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
        series_id: &str,
    ) -> Result<Vec<MediaItemDto>, CoreError>;

    async fn get_episodes(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
        series_id: &str,
        season_id: &str,
    ) -> Result<Vec<MediaItemDto>, CoreError>;

    async fn search_items(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
        keyword: &str,
        limit: u32,
        include_item_types: Option<&str>,
    ) -> Result<Vec<MediaItemDto>, CoreError>;

    async fn set_item_played(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
        item_id: &str,
        played: bool,
    ) -> Result<(), CoreError>;

    async fn set_item_favorite(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
        item_id: &str,
        favorite: bool,
    ) -> Result<(), CoreError>;

    async fn get_person_items(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
        person_id: &str,
        search_keyword: &str,
        limit: u32,
    ) -> Result<Vec<MediaItemDto>, CoreError>;

    async fn resolve_playback_raw(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
        item_id: &str,
        media_source_id: Option<&str>,
        cached_detail: Option<MediaItemDto>,
    ) -> Result<(MediaItemDto, PlaybackInfoResponse), CoreError>;

    fn build_stream_url(
        &self,
        server: &ServerRecord,
        base_url: &Url,
        item_id: &str,
        selected: &MediaSourceDto,
        play_session_id: &str,
    ) -> Option<String>;

    fn build_external_subtitles(
        &self,
        server: &ServerRecord,
        base_url: &Url,
        item_id: &str,
        selected: &MediaSourceDto,
    ) -> Vec<ExternalSubtitleTrack>;

    async fn send_playback_report(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
        report: &PlaybackReportRequest<'_>,
    ) -> Result<(), ApiError>;
}

#[derive(Debug, Clone, Copy)]
pub(crate) enum BackendProvider {
    Emby(emby::EmbyProvider),
    Plex(plex::PlexProvider),
    FnOs(fnos::FnOsProvider),
}

pub(crate) fn provider_for(kind: ServerKind) -> BackendProvider {
    match kind {
        ServerKind::Emby | ServerKind::Jellyfin => {
            BackendProvider::Emby(emby::EmbyProvider::new(kind))
        }
        ServerKind::Plex => BackendProvider::Plex(plex::PlexProvider),
        ServerKind::FnOs => BackendProvider::FnOs(fnos::FnOsProvider),
    }
}

pub(crate) fn provider_for_server(server: &ServerRecord) -> BackendProvider {
    provider_for(ServerKind::from_storage_key(&server.server_type))
}

macro_rules! dispatch_provider {
    ($self:expr, $method:ident ( $($arg:expr),* $(,)? ) .await) => {
        match $self {
            BackendProvider::Emby(p) => p.$method($($arg),*).await,
            BackendProvider::Plex(p) => p.$method($($arg),*).await,
            BackendProvider::FnOs(p) => p.$method($($arg),*).await,
        }
    };
    ($self:expr, $method:ident ( $($arg:expr),* $(,)? )) => {
        match $self {
            BackendProvider::Emby(p) => p.$method($($arg),*),
            BackendProvider::Plex(p) => p.$method($($arg),*),
            BackendProvider::FnOs(p) => p.$method($($arg),*),
        }
    };
}

impl MediaProvider for BackendProvider {
    async fn verify(
        &self,
        api: &EmbyClient,
        base_url: &Url,
    ) -> Result<(PublicSystemInfo, Url), CoreError> {
        dispatch_provider!(self, verify(api, base_url).await)
    }

    async fn probe_unauthenticated_endpoint(
        &self,
        api: &EmbyClient,
        url: &Url,
    ) -> Result<(PublicSystemInfo, u64), ApiError> {
        dispatch_provider!(self, probe_unauthenticated_endpoint(api, url).await)
    }

    fn auth_headers(&self, api: &EmbyClient, active: &ServerRecord) -> AuthHeaderSpec {
        dispatch_provider!(self, auth_headers(api, active))
    }

    async fn login(
        &self,
        api: &EmbyClient,
        base_url: &Url,
        input: &ServerLoginInput,
        now: i64,
    ) -> Result<ServerRecord, CoreError> {
        dispatch_provider!(self, login(api, base_url, input, now).await)
    }

    async fn get_library_views(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
    ) -> Result<Vec<MediaItemDto>, CoreError> {
        dispatch_provider!(self, get_library_views(api, server, base_url).await)
    }

    async fn fetch_home_bundle(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
    ) -> Result<HomeFetchBundle, CoreError> {
        dispatch_provider!(self, fetch_home_bundle(api, server, base_url).await)
    }

    async fn get_library_items(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
        query: &LibraryQuery,
    ) -> Result<ItemsResponse, CoreError> {
        dispatch_provider!(self, get_library_items(api, server, base_url, query).await)
    }

    async fn get_item_detail_dto(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
        item_id: &str,
    ) -> Result<MediaItemDto, ApiError> {
        dispatch_provider!(
            self,
            get_item_detail_dto(api, server, base_url, item_id).await
        )
    }

    async fn get_seasons(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
        series_id: &str,
    ) -> Result<Vec<MediaItemDto>, CoreError> {
        dispatch_provider!(self, get_seasons(api, server, base_url, series_id).await)
    }

    async fn get_episodes(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
        series_id: &str,
        season_id: &str,
    ) -> Result<Vec<MediaItemDto>, CoreError> {
        dispatch_provider!(
            self,
            get_episodes(api, server, base_url, series_id, season_id).await
        )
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
        dispatch_provider!(
            self,
            search_items(api, server, base_url, keyword, limit, include_item_types).await
        )
    }

    async fn set_item_played(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
        item_id: &str,
        played: bool,
    ) -> Result<(), CoreError> {
        dispatch_provider!(
            self,
            set_item_played(api, server, base_url, item_id, played).await
        )
    }

    async fn set_item_favorite(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
        item_id: &str,
        favorite: bool,
    ) -> Result<(), CoreError> {
        dispatch_provider!(
            self,
            set_item_favorite(api, server, base_url, item_id, favorite).await
        )
    }

    async fn get_person_items(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
        person_id: &str,
        search_keyword: &str,
        limit: u32,
    ) -> Result<Vec<MediaItemDto>, CoreError> {
        dispatch_provider!(
            self,
            get_person_items(api, server, base_url, person_id, search_keyword, limit).await
        )
    }

    async fn resolve_playback_raw(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
        item_id: &str,
        media_source_id: Option<&str>,
        cached_detail: Option<MediaItemDto>,
    ) -> Result<(MediaItemDto, PlaybackInfoResponse), CoreError> {
        dispatch_provider!(
            self,
            resolve_playback_raw(
                api,
                server,
                base_url,
                item_id,
                media_source_id,
                cached_detail
            )
            .await
        )
    }

    fn build_stream_url(
        &self,
        server: &ServerRecord,
        base_url: &Url,
        item_id: &str,
        selected: &MediaSourceDto,
        play_session_id: &str,
    ) -> Option<String> {
        dispatch_provider!(
            self,
            build_stream_url(server, base_url, item_id, selected, play_session_id)
        )
    }

    fn build_external_subtitles(
        &self,
        server: &ServerRecord,
        base_url: &Url,
        item_id: &str,
        selected: &MediaSourceDto,
    ) -> Vec<ExternalSubtitleTrack> {
        dispatch_provider!(
            self,
            build_external_subtitles(server, base_url, item_id, selected)
        )
    }

    async fn send_playback_report(
        &self,
        api: &EmbyClient,
        server: &ServerRecord,
        base_url: &Url,
        report: &PlaybackReportRequest<'_>,
    ) -> Result<(), ApiError> {
        dispatch_provider!(
            self,
            send_playback_report(api, server, base_url, report).await
        )
    }
}

pub(crate) fn snapshot_from_media_item(dto: &MediaItemDto) -> RemoteProgressState {
    let Some(user_data) = dto.user_data.as_ref() else {
        return RemoteProgressState::Unknown;
    };
    let position_ms = ticks_to_ms(user_data.playback_position_ticks);
    let played = user_data.played;
    let duration_ms = dto.run_time_ticks.filter(|&t| t > 0).map(ticks_to_ms);
    RemoteProgressState::Known(RemoteProgressSnapshot {
        position_ms,
        played,
        duration_ms,
    })
}

/// Shared URL resolver for backends whose `MediaSourceDto` already carries absolute direct/HLS URLs
/// (Plex and fnOS), enforcing ISO disc-image HLS-only playback.
pub(crate) fn pick_direct_or_hls_stream_url(selected: &MediaSourceDto) -> Option<String> {
    let pick = |raw: Option<&str>| {
        raw.map(str::trim)
            .filter(|u| u.starts_with("http://") || u.starts_with("https://"))
            .map(str::to_string)
    };
    if emby_api::is_disc_image_media_source(selected) {
        pick(selected.transcoding_url.as_deref()).or_else(|| {
            pick(selected.direct_stream_url.as_deref()).filter(|u| emby_api::is_hls_stream_url(u))
        })
    } else {
        pick(selected.direct_stream_url.as_deref())
            .or_else(|| pick(selected.transcoding_url.as_deref()))
    }
}

/// Shared external subtitle mapper for backends whose `MediaStreamDto.delivery_url` is already an
/// absolute URL (Plex and fnOS).
pub(crate) fn build_direct_external_subtitles(
    selected: &MediaSourceDto,
) -> Vec<ExternalSubtitleTrack> {
    selected
        .media_streams
        .iter()
        .filter(|s| s.stream_type.eq_ignore_ascii_case("Subtitle") && s.is_external)
        .filter_map(|s| {
            let raw_url = s
                .delivery_url
                .as_deref()
                .map(str::trim)
                .filter(|u| u.starts_with("http://") || u.starts_with("https://"))?;
            let (ext, mime) = normalize_subtitle_format(s.codec.as_deref());
            Some(ExternalSubtitleTrack {
                emby_index: s.index,
                label: format_stream_label(s),
                language: s.language.clone(),
                format: ext.to_string(),
                mime_type: mime.to_string(),
                url: raw_url.to_string(),
                relay_url: None,
            })
        })
        .collect()
}

pub(crate) async fn verify_server(
    api: &EmbyClient,
    base_url: &Url,
    server_kind: ServerKind,
) -> Result<ServerPublicInfo, CoreError> {
    let (info, effective_url) = provider_for(server_kind).verify(api, base_url).await?;
    Ok(ServerPublicInfo {
        server_kind,
        server_id: info.id,
        server_name: info.server_name,
        version: info.version,
        normalized_url: effective_url.to_string(),
    })
}

pub(crate) async fn probe_unauthenticated_endpoint(
    api: &EmbyClient,
    kind: ServerKind,
    url: &Url,
) -> Result<(PublicSystemInfo, u64), ApiError> {
    provider_for(kind)
        .probe_unauthenticated_endpoint(api, url)
        .await
}

pub(crate) fn build_auth_context(
    api: &EmbyClient,
    active: &ServerRecord,
    base_url: &Url,
) -> Result<ServerAuthContext, CoreError> {
    let host = base_url
        .host_str()
        .ok_or_else(|| CoreError::InvalidInput {
            detail: "active server missing host".to_string(),
        })?
        .to_string();
    let port = base_url.port_or_known_default().unwrap_or(443);
    let spec = provider_for_server(active).auth_headers(api, active);
    Ok(ServerAuthContext {
        server_id: active.id.clone(),
        origin_scheme: base_url.scheme().to_string(),
        origin_host: host,
        origin_port: port,
        auth_header_name: spec.auth_header_name,
        authorization_header: spec.authorization_header,
        secondary_header_name: spec.secondary_header_name,
        secondary_header_value: spec.secondary_header_value,
        fnos_signing_secret: spec.fnos_signing_secret,
        proxy_url: active.proxy_url.clone(),
    })
}

pub(crate) async fn login_server(
    api: &EmbyClient,
    base_url: &Url,
    input: &ServerLoginInput,
    now: i64,
) -> Result<ServerRecord, CoreError> {
    provider_for(input.server_kind)
        .login(api, base_url, input, now)
        .await
}

pub(crate) async fn get_library_views(
    api: &EmbyClient,
    server: &ServerRecord,
    base_url: &Url,
) -> Result<Vec<MediaItemDto>, CoreError> {
    provider_for_server(server)
        .get_library_views(api, server, base_url)
        .await
}

pub(crate) async fn fetch_home_bundle(
    api: &EmbyClient,
    server: &ServerRecord,
    base_url: &Url,
) -> Result<HomeFetchBundle, CoreError> {
    provider_for_server(server)
        .fetch_home_bundle(api, server, base_url)
        .await
}

pub(crate) async fn get_library_items(
    api: &EmbyClient,
    server: &ServerRecord,
    base_url: &Url,
    query: &LibraryQuery,
) -> Result<ItemsResponse, CoreError> {
    provider_for_server(server)
        .get_library_items(api, server, base_url, query)
        .await
}

pub(crate) async fn get_item_detail_dto(
    api: &EmbyClient,
    server: &ServerRecord,
    base_url: &Url,
    item_id: &str,
) -> Result<MediaItemDto, ApiError> {
    provider_for_server(server)
        .get_item_detail_dto(api, server, base_url, item_id)
        .await
}

pub(crate) async fn fetch_remote_progress(
    api: &EmbyClient,
    server: &ServerRecord,
    base_url: &Url,
    item_id: &str,
) -> Result<RemoteProgressState, ApiError> {
    let dto = get_item_detail_dto(api, server, base_url, item_id).await?;
    Ok(snapshot_from_media_item(&dto))
}

pub(crate) async fn get_seasons(
    api: &EmbyClient,
    server: &ServerRecord,
    base_url: &Url,
    series_id: &str,
) -> Result<Vec<MediaItemDto>, CoreError> {
    provider_for_server(server)
        .get_seasons(api, server, base_url, series_id)
        .await
}

pub(crate) async fn get_episodes(
    api: &EmbyClient,
    server: &ServerRecord,
    base_url: &Url,
    series_id: &str,
    season_id: &str,
) -> Result<Vec<MediaItemDto>, CoreError> {
    provider_for_server(server)
        .get_episodes(api, server, base_url, series_id, season_id)
        .await
}

pub(crate) async fn search_items(
    api: &EmbyClient,
    server: &ServerRecord,
    base_url: &Url,
    keyword: &str,
    limit: u32,
    include_item_types: Option<&str>,
) -> Result<Vec<MediaItemDto>, CoreError> {
    provider_for_server(server)
        .search_items(api, server, base_url, keyword, limit, include_item_types)
        .await
}

pub(crate) async fn set_item_played(
    api: &EmbyClient,
    server: &ServerRecord,
    base_url: &Url,
    item_id: &str,
    played: bool,
) -> Result<(), CoreError> {
    provider_for_server(server)
        .set_item_played(api, server, base_url, item_id, played)
        .await
}

pub(crate) async fn set_item_favorite(
    api: &EmbyClient,
    server: &ServerRecord,
    base_url: &Url,
    item_id: &str,
    favorite: bool,
) -> Result<(), CoreError> {
    provider_for_server(server)
        .set_item_favorite(api, server, base_url, item_id, favorite)
        .await
}

pub(crate) async fn get_person_items(
    api: &EmbyClient,
    server: &ServerRecord,
    base_url: &Url,
    person_id: &str,
    search_keyword: &str,
    limit: u32,
) -> Result<Vec<MediaItemDto>, CoreError> {
    provider_for_server(server)
        .get_person_items(api, server, base_url, person_id, search_keyword, limit)
        .await
}

pub(crate) async fn resolve_playback_raw(
    api: &EmbyClient,
    server: &ServerRecord,
    base_url: &Url,
    item_id: &str,
    media_source_id: Option<&str>,
    cached_detail: Option<MediaItemDto>,
) -> Result<(MediaItemDto, PlaybackInfoResponse), CoreError> {
    provider_for_server(server)
        .resolve_playback_raw(
            api,
            server,
            base_url,
            item_id,
            media_source_id,
            cached_detail,
        )
        .await
}

pub(crate) fn build_stream_url(
    server: &ServerRecord,
    base_url: &Url,
    item_id: &str,
    selected: &MediaSourceDto,
    play_session_id: &str,
) -> Option<String> {
    provider_for_server(server).build_stream_url(
        server,
        base_url,
        item_id,
        selected,
        play_session_id,
    )
}

pub(crate) fn build_external_subtitles(
    server: &ServerRecord,
    base_url: &Url,
    item_id: &str,
    selected: &MediaSourceDto,
) -> Vec<ExternalSubtitleTrack> {
    provider_for_server(server).build_external_subtitles(server, base_url, item_id, selected)
}

pub(crate) async fn send_playback_report(
    api: &EmbyClient,
    server: &ServerRecord,
    base_url: &Url,
    report: &PlaybackReportRequest<'_>,
) -> Result<(), ApiError> {
    provider_for_server(server)
        .send_playback_report(api, server, base_url, report)
        .await
}
