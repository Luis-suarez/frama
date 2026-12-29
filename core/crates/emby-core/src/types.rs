use emby_api::ApiError;
use emby_store::{ServerRecord, StoreError, UserProfileRecord};
use lan_pairing::PairingError;
use thiserror::Error;

#[derive(Debug, Error, uniffi::Error)]
pub enum CoreError {
    #[error("invalid input: {detail}")]
    InvalidInput { detail: String },

    #[error("network error: {detail}")]
    Network { detail: String },

    #[error("authentication failed: {detail}")]
    AuthFailed { detail: String },

    #[error("no active Emby server configured")]
    NoActiveServer,

    #[error("storage error: {detail}")]
    Storage { detail: String },

    #[error("pairing error: {detail}")]
    Pairing { detail: String },

    #[error("unsupported media source: {detail}")]
    UnsupportedMedia { detail: String },
}

impl From<ApiError> for CoreError {
    fn from(value: ApiError) -> Self {
        match value {
            ApiError::InvalidUrl(detail) => Self::InvalidInput { detail },
            ApiError::AuthFailed {
                message: detail, ..
            } => Self::AuthFailed { detail },
            ApiError::Network(detail)
            | ApiError::HttpStatus {
                message: detail, ..
            }
            | ApiError::Deserialize(detail) => Self::Network { detail },
        }
    }
}

impl From<StoreError> for CoreError {
    fn from(value: StoreError) -> Self {
        match value {
            StoreError::InvalidOperation(detail) | StoreError::NotFound(detail) => {
                Self::InvalidInput { detail }
            }
            other => Self::Storage {
                detail: other.to_string(),
            },
        }
    }
}

impl From<PairingError> for CoreError {
    fn from(value: PairingError) -> Self {
        Self::Pairing {
            detail: value.to_string(),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum ServerKind {
    Emby,
    Jellyfin,
    Plex,
    FnOs,
}

impl ServerKind {
    pub fn as_storage_key(self) -> &'static str {
        match self {
            Self::Emby => "emby",
            Self::Jellyfin => "jellyfin",
            Self::Plex => "plex",
            Self::FnOs => "fnos",
        }
    }

    pub fn from_storage_key(raw: &str) -> Self {
        Self::try_from_storage_key(raw).unwrap_or(Self::Emby)
    }

    pub fn try_from_storage_key(raw: &str) -> Option<Self> {
        match raw.trim().to_ascii_lowercase().as_str() {
            "emby" => Some(Self::Emby),
            "jellyfin" => Some(Self::Jellyfin),
            "plex" => Some(Self::Plex),
            "fnos" | "feiniu" | "trim" => Some(Self::FnOs),
            _ => None,
        }
    }
}

/// Explicit 4-layer capability contract per media server backend so UI and routing
/// never advertise or invoke unsupported features (single source of truth in Rust Core).
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct BackendCapabilities {
    // L1: Authentication & Route Discovery
    pub supports_password_login: bool,
    pub supports_pin_auth: bool,
    pub supports_multi_endpoint_probe: bool,
    // L2: Browsing & Discovery
    pub supports_favorites_shelf: bool,
    pub supports_favorite_filter: bool,
    pub supports_boxset_filter: bool,
    pub supports_person_credits: bool,
    pub supports_year_filter: bool,
    pub supports_unplayed_filter: bool,
    // L3: Playback & Enhancement
    pub supports_chapters_skip: bool,
    pub supports_external_subtitles: bool,
    pub supports_remote_subtitle_search: bool,
    pub supports_multi_version_sources: bool,
    // L4: User Mutations
    pub supports_favorite_toggle: bool,
    pub supports_played_toggle: bool,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct PlexPinInfo {
    pub pin_id: u64,
    pub code: String,
    pub auth_url: String,
    pub expires_in_secs: u64,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ProfileLibrariesSnapshot {
    pub server_id: String,
    pub libraries: Vec<MediaLibraryView>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct DeviceInfo {
    pub client_name: String,
    pub device_name: String,
    pub device_id: String,
    pub app_version: String,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ServerPublicInfo {
    pub server_kind: ServerKind,
    pub server_id: String,
    pub server_name: String,
    pub version: String,
    pub normalized_url: String,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ServerLoginInput {
    pub server_kind: ServerKind,
    pub server_url: String,
    pub username: String,
    pub password: String,
    pub display_name: Option<String>,
    pub proxy_url: Option<String>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ServerProfile {
    pub id: String,
    pub server_kind: ServerKind,
    pub name: String,
    pub base_url: String,
    pub user_id: String,
    pub username: String,
    pub proxy_url: Option<String>,
    pub is_active: bool,
}

impl From<ServerRecord> for ServerProfile {
    fn from(r: ServerRecord) -> Self {
        Self {
            id: r.id,
            server_kind: ServerKind::from_storage_key(&r.server_type),
            name: r.name,
            base_url: r.base_url,
            user_id: r.user_id,
            username: r.username,
            proxy_url: r.proxy_url,
            is_active: r.is_active,
        }
    }
}

/// Origin-bound authentication context for Android media/image HTTP interceptors.
/// Interceptors MUST attach auth headers ONLY when target matches exact origin.
/// Implements a redacted `Debug` formatter so credentials never leak via `{:?}`.
#[derive(Clone, uniffi::Record)]
pub struct ServerAuthContext {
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

impl std::fmt::Debug for ServerAuthContext {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("ServerAuthContext")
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

#[derive(Debug, Clone, uniffi::Record)]
pub struct PairingSessionInfo {
    pub pair_url: String,
    pub token: String,
    pub port: u16,
    pub expires_in_secs: u64,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct MediaLibraryView {
    pub id: String,
    pub name: String,
    pub collection_type: Option<String>,
    pub poster_url: Option<String>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct MediaCard {
    pub id: String,
    pub title: String,
    pub subtitle: Option<String>,
    pub item_type: String,
    pub year: Option<u32>,
    pub rating: Option<f32>,
    pub poster_url: Option<String>,
    pub backdrop_url: Option<String>,
    pub played_percentage: Option<f64>,
    pub resume_position_ms: u64,
    pub duration_ms: Option<u64>,
    pub official_rating: Option<String>,
    pub genres: Vec<String>,
    pub series_id: Option<String>,
    pub season_number: Option<u32>,
    pub episode_number: Option<u32>,
    pub video_badge: Option<String>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct HomeSection {
    pub id: String,
    pub title: String,
    pub items: Vec<MediaCard>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct HomeData {
    pub active_server: ServerProfile,
    pub libraries: Vec<MediaLibraryView>,
    pub resume_items: Vec<MediaCard>,
    pub favorite_items: Vec<MediaCard>,
    pub latest_sections: Vec<HomeSection>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct LibraryQuery {
    pub parent_id: String,
    pub start_index: u32,
    pub limit: u32,
    pub sort_by: Option<String>,
    pub sort_order: Option<String>,
    pub include_item_types: Option<String>,
    pub filters: Option<String>,
    pub min_year: Option<u32>,
    pub max_year: Option<u32>,
    pub genre: Option<String>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct PagedItems {
    pub items: Vec<MediaCard>,
    pub total_count: u32,
    pub start_index: u32,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct MediaSourceSummary {
    pub id: String,
    pub name: String,
    pub container: Option<String>,
    pub size_bytes: Option<u64>,
    pub bitrate: Option<u64>,
    pub video_badge: Option<String>,
    pub video_codec: Option<String>,
    pub audio_summary: Option<String>,
    pub supports_direct_play: bool,
    pub supports_direct_stream: bool,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct PersonCredit {
    pub id: String,
    pub name: String,
    pub role: Option<String>,
    pub person_type: Option<String>,
    pub image_url: Option<String>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ItemDetail {
    pub id: String,
    pub title: String,
    pub item_type: String,
    pub overview: Option<String>,
    pub year: Option<u32>,
    pub rating: Option<f32>,
    pub official_rating: Option<String>,
    pub genres: Vec<String>,
    pub poster_url: Option<String>,
    pub backdrop_url: Option<String>,
    pub duration_ms: Option<u64>,
    pub resume_position_ms: u64,
    pub played_percentage: Option<f64>,
    pub is_played: bool,
    pub is_favorite: bool,
    pub series_id: Option<String>,
    pub season_id: Option<String>,
    pub media_sources: Vec<MediaSourceSummary>,
    pub preferred_media_source_id: Option<String>,
    pub people: Vec<PersonCredit>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct SeasonInfo {
    pub id: String,
    pub title: String,
    pub season_number: Option<u32>,
    pub poster_url: Option<String>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct EpisodeItem {
    pub id: String,
    pub title: String,
    pub season_number: Option<u32>,
    pub episode_number: Option<u32>,
    pub overview: Option<String>,
    pub poster_url: Option<String>,
    pub duration_ms: Option<u64>,
    pub resume_position_ms: u64,
    pub played_percentage: Option<f64>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct StreamTrackMetadata {
    pub emby_index: u32,
    pub stream_type: String,
    pub label: String,
    pub language: Option<String>,
    pub codec: Option<String>,
    pub channels: Option<u32>,
    pub is_default: bool,
    pub is_forced: bool,
    pub is_external: bool,
}

#[derive(Clone, uniffi::Record)]
pub struct ExternalSubtitleTrack {
    pub emby_index: u32,
    pub label: String,
    pub language: Option<String>,
    pub format: String,
    pub mime_type: String,
    pub url: String,
    pub relay_url: Option<String>,
}

impl std::fmt::Debug for ExternalSubtitleTrack {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("ExternalSubtitleTrack")
            .field("emby_index", &self.emby_index)
            .field("label", &self.label)
            .field("language", &self.language)
            .field("format", &self.format)
            .field("mime_type", &self.mime_type)
            .field("url", &emby_api::redact_url_origin_only(&self.url))
            .field(
                "relay_url",
                &self
                    .relay_url
                    .as_deref()
                    .map(emby_api::redact_url_origin_only),
            )
            .finish()
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct PlaybackSelectionMemoryInput {
    pub item_id: String,
    pub series_id: Option<String>,
    pub update_media_source: bool,
    pub media_source_id: Option<String>,
    pub media_source_name: Option<String>,
    pub media_source_badge: Option<String>,
    pub update_audio: bool,
    pub audio_language: Option<String>,
    pub audio_label: Option<String>,
    pub audio_codec: Option<String>,
    pub audio_track_index: Option<u32>,
    pub update_subtitle: bool,
    /// "off" | "track"
    pub subtitle_mode: Option<String>,
    pub subtitle_language: Option<String>,
    pub subtitle_label: Option<String>,
    pub subtitle_codec: Option<String>,
    pub subtitle_track_index: Option<u32>,
    pub subtitle_external_id: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct RememberedTrackSelection {
    pub exact_source_match: bool,
    pub audio_language: Option<String>,
    pub audio_label: Option<String>,
    pub audio_codec: Option<String>,
    pub audio_track_index: Option<u32>,
    /// None = default policy; Some("off") = explicitly disabled; Some("track") = restore remembered track
    pub subtitle_mode: Option<String>,
    pub subtitle_language: Option<String>,
    pub subtitle_label: Option<String>,
    pub subtitle_codec: Option<String>,
    pub subtitle_track_index: Option<u32>,
    pub subtitle_external_id: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct PlexDiscoveredServer {
    pub name: String,
    pub machine_identifier: String,
    pub preferred_uri: String,
    pub is_local: bool,
}

#[derive(Clone, uniffi::Record)]
pub struct PlaybackPlan {
    pub client_session_id: String,
    pub server_id: String,
    pub auth_context: ServerAuthContext,
    pub item_id: String,
    pub series_id: Option<String>,
    pub title: String,
    pub stream_url: String,
    pub relay_stream_url: Option<String>,
    pub play_session_id: String,
    pub media_source_id: String,
    pub resume_position_ms: u64,
    pub duration_ms: Option<u64>,
    pub video_badge: Option<String>,
    pub audio_tracks: Vec<StreamTrackMetadata>,
    pub subtitle_tracks: Vec<StreamTrackMetadata>,
    pub external_subtitles: Vec<ExternalSubtitleTrack>,
    pub preferred_audio_language: Option<String>,
    pub preferred_subtitle_language: Option<String>,
    pub remembered_selection: Option<RememberedTrackSelection>,
    pub media_sources: Vec<MediaSourceSummary>,
    pub intro_start_ms: Option<u64>,
    pub intro_end_ms: Option<u64>,
    pub outro_start_ms: Option<u64>,
    pub chapter_intro_start_ms: Option<u64>,
    pub chapter_intro_end_ms: Option<u64>,
    pub chapter_outro_start_ms: Option<u64>,
    pub custom_intro_end_ms: Option<u64>,
    pub custom_outro_duration_ms: Option<u64>,
}

impl std::fmt::Debug for PlaybackPlan {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("PlaybackPlan")
            .field("client_session_id", &self.client_session_id)
            .field("server_id", &self.server_id)
            .field("auth_context", &self.auth_context)
            .field("item_id", &self.item_id)
            .field("series_id", &self.series_id)
            .field("title", &self.title)
            .field(
                "stream_url",
                &emby_api::redact_url_origin_only(&self.stream_url),
            )
            .field(
                "relay_stream_url",
                &self
                    .relay_stream_url
                    .as_deref()
                    .map(emby_api::redact_url_origin_only),
            )
            .field("play_session_id", &self.play_session_id)
            .field("media_source_id", &self.media_source_id)
            .field("resume_position_ms", &self.resume_position_ms)
            .field("duration_ms", &self.duration_ms)
            .field("external_subtitles", &self.external_subtitles)
            .finish()
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct RemoteSubtitleCandidate {
    pub id: String,
    pub name: String,
    pub provider_name: Option<String>,
    pub format: Option<String>,
    pub language: Option<String>,
    pub download_count: Option<u64>,
    pub community_rating: Option<f32>,
    pub is_hash_match: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum PlaybackEventKind {
    Start,
    Progress,
    Paused,
    Seeked,
    Stopped,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct PlaybackEventInput {
    pub client_session_id: Option<String>,
    pub server_id: Option<String>,
    pub item_id: String,
    pub media_source_id: String,
    pub play_session_id: String,
    pub kind: PlaybackEventKind,
    pub position_ms: u64,
    pub is_paused: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum PlaybackReportResult {
    Sent,
    Throttled,
    QueuedOffline,
    IgnoredDuplicate,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FlushOfflineResult {
    pub sent_count: u32,
    pub dropped_count: u32,
    pub remaining_count: u32,
    pub auth_failed: bool,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct AppPreferences {
    /// "standard" | "high_bitrate" | "fast_start"
    pub default_buffer_preset: String,
    pub auto_play_next_episode: bool,
    pub auto_skip_intro: bool,
    pub subtitle_scale: f32,
    pub subtitle_bottom_padding: f32,
    /// "outline" | "shadow_box" | "yellow_outline"
    pub subtitle_style_preset: String,
    /// Enable libass native ASS/SSA styled subtitle overlay on supported platforms (default true).
    pub enable_ass_libass: bool,
    /// Enable Rust loopback media relay (`127.0.0.1`) for unified auth, fnOS `authx` signing,
    /// cross-origin 302 stripping, and streaming Range seeks (default true).
    pub enable_local_media_relay: bool,
    /// Enable automatic display refresh-rate matching (AFR) during playback (default false).
    pub enable_auto_frame_rate: bool,
    /// Optional custom OTA manifest URL (e.g. `http://192.168.1.10:18899/update.json`)
    /// or GitHub mirror prefix (e.g. `https://mirror.example.com/`). Empty/None uses the
    /// official OCI Tokyo OTA mirror with automatic GitHub Releases fallback.
    pub update_source_url: Option<String>,
    /// Silently check for app updates shortly after startup (12h cooldown, default true).
    pub auto_check_update: bool,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct EpisodePlaybackContext {
    pub series_id: Option<String>,
    pub season_id: Option<String>,
    pub season_episodes: Vec<EpisodeItem>,
    pub next_episode: Option<EpisodeItem>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ServerEndpoint {
    pub id: i64,
    pub server_id: String,
    pub label: String,
    pub base_url: String,
    pub last_latency_ms: Option<u64>,
    pub is_active_url: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct EndpointProbeResult {
    pub label: String,
    pub base_url: String,
    pub reachable: bool,
    pub latency_ms: Option<u64>,
    pub server_id_matched: bool,
    pub error_detail: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct AppUpdateInfo {
    pub current_version: String,
    pub latest_version: String,
    pub has_update: bool,
    pub release_url: String,
    pub apk_download_url: Option<String>,
    pub apk_sha256: Option<String>,
    pub apk_size_bytes: Option<u64>,
    pub notes_preview: Option<String>,
    pub source_label: String,
    /// True when the user previously chose "Ignore this version" for `latest_version`.
    pub is_dismissed: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct UserProfile {
    pub id: String,
    pub name: String,
    pub is_active: bool,
}

impl From<UserProfileRecord> for UserProfile {
    fn from(r: UserProfileRecord) -> Self {
        Self {
            id: r.id,
            name: r.name,
            is_active: r.is_active,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ImportedServerHint {
    pub server_kind: ServerKind,
    pub name: String,
    pub base_url: String,
    pub username: String,
    pub proxy_url: Option<String>,
    pub endpoint_urls: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ConfigImportReport {
    pub source_profile_name: String,
    pub preferences_applied: bool,
    pub merged_route_count: u32,
    pub pending_servers: Vec<ImportedServerHint>,
}

/// Apple-specific configuration import report where any per-server LAN HTTP proxy carried from
/// Android TV migration bundles is automatically stripped so macOS/iOS continue following the
/// system network stack and split-tunnel rules.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct AppleConfigImportReport {
    pub source_profile_name: String,
    pub preferences_applied: bool,
    pub merged_route_count: u32,
    pub stripped_tv_proxy_count: u32,
    pub pending_servers: Vec<ImportedServerHint>,
}

/// Stratified playback failure categories stored locally (zero PII/URLs) to quantify real-world
/// Media3 compatibility gaps before deciding on any heavier alternative playback engine.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum PlaybackFailureCategory {
    DecoderUnsupported,
    AudioSink,
    SubtitleRender,
    ContainerDemux,
    NetworkHttp,
    LinkExpired,
    Unknown,
}

impl PlaybackFailureCategory {
    pub fn as_storage_key(self) -> &'static str {
        match self {
            Self::DecoderUnsupported => "decoder_unsupported",
            Self::AudioSink => "audio_sink",
            Self::SubtitleRender => "subtitle_render",
            Self::ContainerDemux => "container_demux",
            Self::NetworkHttp => "network_http",
            Self::LinkExpired => "link_expired",
            Self::Unknown => "unknown",
        }
    }

    pub fn from_storage_key(raw: &str) -> Self {
        match raw.trim().to_ascii_lowercase().as_str() {
            "decoder_unsupported" => Self::DecoderUnsupported,
            "audio_sink" => Self::AudioSink,
            "subtitle_render" => Self::SubtitleRender,
            "container_demux" => Self::ContainerDemux,
            "network_http" => Self::NetworkHttp,
            "link_expired" => Self::LinkExpired,
            _ => Self::Unknown,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct PlaybackFailureSampleInput {
    pub category: PlaybackFailureCategory,
    pub error_code: String,
    pub video_codec: Option<String>,
    pub audio_codec: Option<String>,
    pub container: Option<String>,
    pub hdr_format: Option<String>,
    pub device_abi: String,
    pub memory_tier: String,
    pub android_sdk: u32,
    pub used_local_relay: bool,
    pub ass_libass_enabled: bool,
    pub auto_frame_rate_enabled: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct PlaybackFailureBucket {
    pub category: PlaybackFailureCategory,
    pub count: u32,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct PlaybackFailureSummaryItem {
    pub id: i64,
    pub category: PlaybackFailureCategory,
    pub error_code: String,
    pub video_codec: Option<String>,
    pub audio_codec: Option<String>,
    pub container: Option<String>,
    pub hdr_format: Option<String>,
    pub device_abi: String,
    pub memory_tier: String,
    pub android_sdk: u32,
    pub used_local_relay: bool,
    pub ass_libass_enabled: bool,
    pub auto_frame_rate_enabled: bool,
    pub recorded_at: i64,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct PlaybackDiagnosticsSummary {
    pub total_samples: u32,
    pub libmpv_threshold: u32,
    pub threshold_reached: bool,
    pub buckets: Vec<PlaybackFailureBucket>,
    pub recent_samples: Vec<PlaybackFailureSummaryItem>,
}
