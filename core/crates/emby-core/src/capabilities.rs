use crate::types::{BackendCapabilities, ServerKind};

/// Return the truthful 4-layer capability matrix for the given media server backend.
/// Keeps UI feature gating aligned with real protocol support across Emby, Jellyfin, Plex, and fnOS.
pub(crate) fn capabilities_for_server_kind(kind: ServerKind) -> BackendCapabilities {
    match kind {
        ServerKind::Emby | ServerKind::Jellyfin => BackendCapabilities {
            supports_password_login: true,
            supports_pin_auth: false,
            supports_multi_endpoint_probe: true,
            supports_favorites_shelf: true,
            supports_favorite_filter: true,
            supports_boxset_filter: true,
            supports_person_credits: true,
            supports_year_filter: true,
            supports_unplayed_filter: true,
            supports_chapters_skip: true,
            supports_external_subtitles: true,
            supports_remote_subtitle_search: true,
            supports_multi_version_sources: true,
            supports_favorite_toggle: true,
            supports_played_toggle: true,
        },
        ServerKind::Plex => BackendCapabilities {
            supports_password_login: false,
            supports_pin_auth: true,
            supports_multi_endpoint_probe: true,
            supports_favorites_shelf: false,
            supports_favorite_filter: false,
            supports_boxset_filter: false,
            supports_person_credits: true,
            supports_year_filter: true,
            supports_unplayed_filter: true,
            supports_chapters_skip: true,
            supports_external_subtitles: true,
            supports_remote_subtitle_search: false,
            supports_multi_version_sources: true,
            supports_favorite_toggle: false,
            supports_played_toggle: true,
        },
        ServerKind::FnOs => BackendCapabilities {
            supports_password_login: true,
            supports_pin_auth: false,
            supports_multi_endpoint_probe: true,
            supports_favorites_shelf: true,
            supports_favorite_filter: true,
            supports_boxset_filter: false,
            supports_person_credits: true,
            supports_year_filter: true,
            supports_unplayed_filter: true,
            supports_chapters_skip: false,
            supports_external_subtitles: true,
            supports_remote_subtitle_search: false,
            supports_multi_version_sources: true,
            supports_favorite_toggle: true,
            supports_played_toggle: true,
        },
    }
}
