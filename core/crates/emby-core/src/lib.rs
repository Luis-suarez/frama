mod apple_playback;
mod backends;
mod browse;
mod capabilities;
mod diagnostics;
mod edition_match;
mod mappers;
mod playback;
mod playback_extras;
mod playback_sync;
mod preferences;
mod proxy;
mod reconcile;
mod routing;
pub mod session;
mod transfer;
mod types;

#[cfg(test)]
mod tests;

use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::Instant;

use emby_api::{client::normalize_base_url, DeviceHeaderInfo, EmbyClient, MediaItemDto};
use emby_store::EmbyStore;
use frama_proxy::{MediaRelayServer, RelayDnsResolver, SystemProxyDetector};
use lan_pairing::PairingHandle;
use session::PlaybackSessionCoordinator;

pub use types::*;

uniffi::setup_scaffolding!();

#[uniffi::export]
pub fn core_version() -> String {
    env!("CARGO_PKG_VERSION").to_string()
}

#[uniffi::export]
pub fn get_backend_capabilities(server_kind: ServerKind) -> BackendCapabilities {
    capabilities::capabilities_for_server_kind(server_kind)
}

#[uniffi::export]
pub fn validate_tv_proxy_url(raw_proxy_url: String) -> Result<String, CoreError> {
    Ok(emby_api::normalize_http_proxy_url(&raw_proxy_url)?)
}

#[uniffi::export]
pub fn redact_diagnostic_text(raw: String) -> String {
    emby_api::redact_sensitive_text(&raw)
}

#[uniffi::export]
pub fn redact_diagnostic_url(raw_url: String) -> String {
    emby_api::redact_url(&raw_url)
}

#[uniffi::export]
pub fn build_fnos_authx_for_get_url(
    raw_url: String,
    signing_secret: String,
    nonce: String,
    timestamp_ms: u64,
) -> Result<String, CoreError> {
    let parsed = url::Url::parse(raw_url.trim()).map_err(|e| CoreError::InvalidInput {
        detail: emby_api::redact_sensitive_text(&e.to_string()),
    })?;
    let query_material = emby_api::fnos_sorted_query_material(&parsed);
    Ok(emby_api::fnos_build_authx_header(
        &signing_secret,
        parsed.path(),
        &query_material,
        &nonce,
        timestamp_ms,
    ))
}

#[derive(uniffi::Object)]
pub struct EmbyCore {
    pub(crate) api: EmbyClient,
    pub(crate) store: EmbyStore,
    pub(crate) media_relay: MediaRelayServer,
    pub(crate) pairing: Mutex<Option<PairingHandle>>,
    pub(crate) sessions: PlaybackSessionCoordinator,
    pub(crate) duration_cache: Mutex<HashMap<(String, String), u64>>,
    pub(crate) last_endpoint_probe: Mutex<HashMap<String, Instant>>,
    pub(crate) recent_item_details: Mutex<HashMap<(String, String), (Instant, MediaItemDto)>>,
    pub(crate) kids_readonly_borrow: std::sync::atomic::AtomicBool,
    pub(crate) profile_switch_lock: tokio::sync::Mutex<()>,
    pub(crate) offline_flush_lock: tokio::sync::Mutex<()>,
}

impl EmbyCore {
    fn build_with_store_options(
        data_dir: String,
        device_info: DeviceInfo,
        credential_key_hex: Option<&str>,
        allow_rotation_recovery: bool,
        expect_sealed: bool,
        respect_system_proxy: bool,
    ) -> Result<Arc<Self>, CoreError> {
        let db_path = PathBuf::from(data_dir).join("frama.sqlite3");
        let store = EmbyStore::open_with_key_options(
            &db_path,
            credential_key_hex,
            allow_rotation_recovery,
            expect_sealed,
        )?;
        let initial_seq = store.max_playback_seq()?;
        let api = EmbyClient::new_with_system_proxy_policy(
            DeviceHeaderInfo {
                client_name: device_info.client_name,
                device_name: device_info.device_name,
                device_id: device_info.device_id,
                app_version: device_info.app_version,
            },
            respect_system_proxy,
        )?;
        let relay_dns = Arc::new(RelayDnsResolver::system());
        let relay_http = api.build_media_relay_http_client_with_resolver(relay_dns.clone())?;
        let relay_session_factory = api.media_relay_session_client_factory();
        let max_grants = if respect_system_proxy {
            frama_proxy::APPLE_MAX_ACTIVE_GRANTS
        } else {
            frama_proxy::DEFAULT_MAX_ACTIVE_GRANTS
        };
        let sys_proxy_detector: Option<SystemProxyDetector> = if respect_system_proxy {
            Some(Arc::new(emby_api::detect_system_http_proxy_for_url))
        } else {
            None
        };
        Ok(Arc::new(Self {
            api,
            store,
            media_relay: MediaRelayServer::with_config_resolver_and_session_factory(
                relay_http,
                relay_dns,
                Some(relay_session_factory),
                max_grants,
                frama_proxy::DEFAULT_GRANT_TTL,
                frama_proxy::DEFAULT_REDIRECT_CACHE_TTL,
            )
            .with_system_proxy_detector(sys_proxy_detector),
            pairing: Mutex::new(None),
            sessions: PlaybackSessionCoordinator::new(initial_seq),
            duration_cache: Mutex::new(HashMap::new()),
            last_endpoint_probe: Mutex::new(HashMap::new()),
            recent_item_details: Mutex::new(HashMap::new()),
            kids_readonly_borrow: std::sync::atomic::AtomicBool::new(false),
            profile_switch_lock: tokio::sync::Mutex::new(()),
            offline_flush_lock: tokio::sync::Mutex::new(()),
        }))
    }

    pub(crate) fn is_kids_readonly_borrow(&self) -> bool {
        self.kids_readonly_borrow
            .load(std::sync::atomic::Ordering::SeqCst)
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl EmbyCore {
    #[uniffi::constructor]
    pub fn new(data_dir: String, device_info: DeviceInfo) -> Result<Arc<Self>, CoreError> {
        Self::new_with_credential_key(data_dir, device_info, None)
    }

    /// Construct `EmbyCore` with an optional 64-char hex (32-byte) master key supplied by the
    /// platform keystore (e.g. AndroidKeyStore) to encrypt persisted server credentials at rest.
    /// Blank/whitespace-only keys are rejected as `InvalidInput` instead of silently disabling encryption.
    #[uniffi::constructor]
    pub fn new_with_credential_key(
        data_dir: String,
        device_info: DeviceInfo,
        credential_key_hex: Option<String>,
    ) -> Result<Arc<Self>, CoreError> {
        let normalized_key = match credential_key_hex.as_deref() {
            None => None,
            Some(raw) => {
                let trimmed = raw.trim();
                if trimmed.is_empty() {
                    return Err(CoreError::InvalidInput {
                        detail: "credential key cannot be blank".to_string(),
                    });
                }
                Some(trimmed)
            }
        };
        Self::build_with_store_options(data_dir, device_info, normalized_key, false, false, false)
    }

    /// Construct `EmbyCore` with a mandatory 64-char hex master key, an explicit platform
    /// permanent-key-rotation signal (`key_rotated`), and a host-trusted sealed-DB expectation
    /// (`expect_sealed`). When `expect_sealed == true`, legacy plaintext migration is forbidden
    /// even if all DB-internal seal markers were stripped (P1-A).
    #[uniffi::constructor]
    pub fn new_with_managed_credential_key(
        data_dir: String,
        device_info: DeviceInfo,
        credential_key_hex: String,
        key_rotated: bool,
        expect_sealed: bool,
    ) -> Result<Arc<Self>, CoreError> {
        let trimmed = credential_key_hex.trim();
        if trimmed.is_empty() {
            return Err(CoreError::InvalidInput {
                detail: "credential key cannot be blank".to_string(),
            });
        }
        Self::build_with_store_options(
            data_dir,
            device_info,
            Some(trimmed),
            key_rotated,
            expect_sealed,
            false,
        )
    }

    /// Construct `EmbyCore` for Apple native platforms (`macOS` / `iOS` / `iPadOS`), securing
    /// SQLite credentials with a Keychain-managed 32-byte master key while following the host OS
    /// system network stack and split-tunnel proxy configuration.
    #[uniffi::constructor]
    pub fn new_apple_with_managed_credential_key(
        data_dir: String,
        device_info: DeviceInfo,
        credential_key_hex: String,
        key_rotated: bool,
        expect_sealed: bool,
    ) -> Result<Arc<Self>, CoreError> {
        let trimmed = credential_key_hex.trim();
        if trimmed.is_empty() {
            return Err(CoreError::InvalidInput {
                detail: "credential key cannot be blank".to_string(),
            });
        }
        Self::build_with_store_options(
            data_dir,
            device_info,
            Some(trimmed),
            key_rotated,
            expect_sealed,
            true,
        )
    }

    pub async fn verify_server(
        &self,
        server_url: String,
        server_kind: ServerKind,
        proxy_url: Option<String>,
    ) -> Result<ServerPublicInfo, CoreError> {
        let base_url = normalize_base_url(&server_url)?;
        let api = self.api_for_optional_proxy(proxy_url.as_deref())?;
        backends::verify_server(&api, &base_url, server_kind).await
    }

    pub async fn start_plex_pin_auth(
        &self,
        proxy_url: Option<String>,
    ) -> Result<PlexPinInfo, CoreError> {
        let api = self.api_for_optional_proxy(proxy_url.as_deref())?;
        let pin = api.plex_start_pin().await?;
        Ok(PlexPinInfo {
            pin_id: pin.pin_id,
            code: pin.code,
            auth_url: pin.auth_url,
            expires_in_secs: pin.expires_in_secs,
        })
    }

    pub async fn poll_plex_pin_auth(
        &self,
        pin_id: u64,
        proxy_url: Option<String>,
    ) -> Result<Option<String>, CoreError> {
        let api = self.api_for_optional_proxy(proxy_url.as_deref())?;
        Ok(api.plex_poll_pin(pin_id).await?)
    }

    pub async fn list_profiles(&self) -> Result<Vec<UserProfile>, CoreError> {
        self.list_profiles_impl().await
    }

    pub async fn create_profile(&self, name: String) -> Result<UserProfile, CoreError> {
        self.create_profile_impl(name).await
    }

    pub async fn switch_profile(&self, profile_id: String) -> Result<UserProfile, CoreError> {
        self.switch_profile_impl(profile_id).await
    }

    pub async fn delete_profile(&self, profile_id: String) -> Result<(), CoreError> {
        self.delete_profile_impl(profile_id).await
    }

    pub async fn export_encrypted_config(&self, passphrase: String) -> Result<String, CoreError> {
        self.export_encrypted_config_impl(passphrase).await
    }

    pub async fn import_encrypted_config(
        &self,
        payload: String,
        passphrase: String,
    ) -> Result<ConfigImportReport, CoreError> {
        self.import_encrypted_config_impl(payload, passphrase).await
    }

    pub async fn import_encrypted_config_for_apple(
        &self,
        payload: String,
        passphrase: String,
    ) -> Result<AppleConfigImportReport, CoreError> {
        self.import_encrypted_config_for_apple_impl(payload, passphrase)
            .await
    }

    pub async fn push_server_to_lan_tv(
        &self,
        pair_url: String,
        input: ServerLoginInput,
    ) -> Result<(), CoreError> {
        self.push_server_to_lan_tv_impl(pair_url, input).await
    }

    pub async fn list_servers(&self) -> Result<Vec<ServerProfile>, CoreError> {
        let rows = self.store.run(|db| db.list_server_summaries()).await?;
        Ok(rows.into_iter().map(ServerProfile::from).collect())
    }

    pub async fn get_active_server_auth_context(&self) -> Result<ServerAuthContext, CoreError> {
        let active = self.require_active_server().await?;
        let base_url = normalize_base_url(&active.base_url)?;
        backends::build_auth_context(&self.api, &active, &base_url)
    }

    pub async fn add_and_login_server(
        &self,
        input: ServerLoginInput,
    ) -> Result<ServerProfile, CoreError> {
        self.add_and_login_server_impl(input).await
    }

    pub async fn switch_active_server(&self, server_id: String) -> Result<(), CoreError> {
        self.ensure_not_kids_readonly_borrow()?;
        self.store
            .run(move |db| db.switch_active_server(&server_id))
            .await?;
        self.media_relay.revoke_all();
        Ok(())
    }

    pub async fn remove_server(&self, server_id: String) -> Result<(), CoreError> {
        self.ensure_not_kids_readonly_borrow()?;
        self.store
            .run(move |db| db.remove_server(&server_id))
            .await?;
        self.media_relay.revoke_all();
        Ok(())
    }

    pub async fn get_library_views(&self) -> Result<Vec<MediaLibraryView>, CoreError> {
        self.get_library_views_impl().await
    }

    pub async fn get_home_data(&self) -> Result<HomeData, CoreError> {
        self.get_home_data_impl().await
    }

    pub async fn get_library_items(&self, query: LibraryQuery) -> Result<PagedItems, CoreError> {
        self.get_library_items_impl(query).await
    }

    pub async fn get_item_detail(&self, item_id: String) -> Result<ItemDetail, CoreError> {
        self.get_item_detail_impl(item_id).await
    }

    pub async fn get_seasons(&self, series_id: String) -> Result<Vec<SeasonInfo>, CoreError> {
        self.get_seasons_impl(series_id).await
    }

    pub async fn get_episodes(
        &self,
        series_id: String,
        season_id: String,
    ) -> Result<Vec<EpisodeItem>, CoreError> {
        self.get_episodes_impl(series_id, season_id).await
    }

    pub async fn search_items(
        &self,
        keyword: String,
        limit: u32,
        include_item_types: Option<String>,
    ) -> Result<Vec<MediaCard>, CoreError> {
        self.search_items_impl(keyword, limit, include_item_types)
            .await
    }

    pub async fn search_items_in_library(
        &self,
        keyword: String,
        parent_id: String,
        limit: u32,
        include_item_types: Option<String>,
    ) -> Result<Vec<MediaCard>, CoreError> {
        self.search_items_in_library_impl(keyword, parent_id, limit, include_item_types)
            .await
    }

    pub async fn get_app_preferences(&self) -> Result<AppPreferences, CoreError> {
        self.get_app_preferences_impl().await
    }

    pub async fn save_app_preferences(
        &self,
        prefs: AppPreferences,
    ) -> Result<AppPreferences, CoreError> {
        self.save_app_preferences_impl(prefs).await
    }

    pub async fn set_item_played(&self, item_id: String, played: bool) -> Result<(), CoreError> {
        self.set_item_played_impl(item_id, played).await
    }

    pub async fn set_item_favorite(
        &self,
        item_id: String,
        favorite: bool,
    ) -> Result<(), CoreError> {
        self.set_item_favorite_impl(item_id, favorite).await
    }

    pub async fn get_person_items(
        &self,
        person_id: String,
        person_name: Option<String>,
        limit: u32,
    ) -> Result<Vec<MediaCard>, CoreError> {
        self.get_person_items_impl(person_id, person_name, limit)
            .await
    }

    pub async fn list_server_endpoints(
        &self,
        server_id: String,
    ) -> Result<Vec<ServerEndpoint>, CoreError> {
        self.list_server_endpoints_impl(server_id).await
    }

    pub async fn add_server_endpoint(
        &self,
        server_id: String,
        label: String,
        raw_url: String,
    ) -> Result<Vec<ServerEndpoint>, CoreError> {
        self.add_server_endpoint_impl(server_id, label, raw_url)
            .await
    }

    pub async fn remove_server_endpoint(
        &self,
        server_id: String,
        endpoint_id: i64,
    ) -> Result<Vec<ServerEndpoint>, CoreError> {
        self.remove_server_endpoint_impl(server_id, endpoint_id)
            .await
    }

    pub async fn probe_server_endpoints(
        &self,
        server_id: String,
    ) -> Result<Vec<EndpointProbeResult>, CoreError> {
        self.probe_server_endpoints_impl(server_id).await
    }

    pub async fn select_server_endpoint(
        &self,
        server_id: String,
        raw_url: String,
    ) -> Result<ServerProfile, CoreError> {
        self.select_server_endpoint_impl(server_id, raw_url).await
    }

    pub async fn update_server_proxy(
        &self,
        server_id: String,
        proxy_url: Option<String>,
    ) -> Result<ServerProfile, CoreError> {
        self.update_server_proxy_impl(server_id, proxy_url).await
    }

    pub async fn test_server_proxy(
        &self,
        server_id: String,
        proxy_url: Option<String>,
    ) -> Result<EndpointProbeResult, CoreError> {
        self.test_server_proxy_impl(server_id, proxy_url).await
    }

    pub async fn check_app_update(
        &self,
        current_version: String,
        preferred_abi: String,
        custom_source_url: Option<String>,
    ) -> Result<AppUpdateInfo, CoreError> {
        self.check_app_update_impl(current_version, preferred_abi, custom_source_url)
            .await
    }

    pub async fn check_app_update_auto(
        &self,
        current_version: String,
        preferred_abi: String,
    ) -> Result<Option<AppUpdateInfo>, CoreError> {
        self.check_app_update_auto_impl(current_version, preferred_abi)
            .await
    }

    pub async fn dismiss_app_update(&self, version: String) -> Result<(), CoreError> {
        self.dismiss_app_update_impl(version).await
    }

    pub async fn get_offline_queue_count(&self) -> Result<u32, CoreError> {
        Ok(self
            .store
            .run(|db| db.count_pending_playback_events())
            .await?)
    }

    pub async fn get_episode_playback_context(
        &self,
        item_id: String,
    ) -> Result<EpisodePlaybackContext, CoreError> {
        self.get_episode_playback_context_impl(item_id).await
    }

    pub async fn save_playback_selection(
        &self,
        input: PlaybackSelectionMemoryInput,
    ) -> Result<(), CoreError> {
        self.save_playback_selection_impl(input).await
    }

    pub async fn save_series_skip_preference(
        &self,
        series_id: String,
        intro_end_ms: Option<u64>,
        outro_duration_ms: Option<u64>,
    ) -> Result<(), CoreError> {
        self.save_series_skip_preference_impl(series_id, intro_end_ms, outro_duration_ms)
            .await
    }

    pub async fn search_remote_subtitles(
        &self,
        item_id: String,
        language: String,
    ) -> Result<Vec<RemoteSubtitleCandidate>, CoreError> {
        self.search_remote_subtitles_impl(item_id, language).await
    }

    pub async fn download_remote_subtitle(
        &self,
        item_id: String,
        subtitle_id: String,
    ) -> Result<(), CoreError> {
        self.download_remote_subtitle_impl(item_id, subtitle_id)
            .await
    }

    pub async fn resolve_playback(
        &self,
        item_id: String,
        media_source_id: Option<String>,
    ) -> Result<PlaybackPlan, CoreError> {
        self.resolve_playback_impl(item_id, media_source_id).await
    }

    pub async fn resolve_apple_playback(
        &self,
        item_id: String,
        media_source_id: Option<String>,
        max_bitrate_bps: Option<u64>,
        require_avplayer_compatible: bool,
    ) -> Result<PlaybackPlan, CoreError> {
        self.resolve_apple_playback_impl(
            item_id,
            media_source_id,
            max_bitrate_bps,
            require_avplayer_compatible,
        )
        .await
    }

    pub async fn resolve_apple_offline_download(
        &self,
        item_id: String,
        media_source_id: Option<String>,
        require_avplayer_compatible: bool,
        expected_server_id: Option<String>,
    ) -> Result<PlaybackPlan, CoreError> {
        self.resolve_apple_offline_download_impl(
            item_id,
            media_source_id,
            require_avplayer_compatible,
            expected_server_id,
        )
        .await
    }

    pub async fn fetch_artwork_bytes(
        &self,
        raw_url: String,
        max_width: u32,
        expected_server_id: Option<String>,
    ) -> Result<Vec<u8>, CoreError> {
        self.fetch_artwork_bytes_impl(raw_url, max_width, expected_server_id)
            .await
    }

    pub async fn persist_stopped_playback_immediately(
        &self,
        event: PlaybackEventInput,
    ) -> Result<bool, CoreError> {
        self.persist_stopped_playback_immediately_impl(event).await
    }

    pub fn set_kids_readonly_borrow_mode(&self, enabled: bool) {
        self.kids_readonly_borrow
            .store(enabled, std::sync::atomic::Ordering::SeqCst);
    }

    /// Atomically lock read-only Kids borrow mode, switch to the personal profile, and activate
    /// ONLY the explicitly authorized server inside a single serialized SQLite transaction.
    /// Serialized by `profile_switch_lock`; on failure SQLite rolls back atomically and
    /// `kids_readonly_borrow` is restored to its exact prior value (never clearing another active borrow lock).
    pub async fn enter_kids_readonly_borrow(
        &self,
        personal_profile_id: String,
        authorized_server_id: String,
        fallback_kids_profile_id: String,
    ) -> Result<Vec<ServerProfile>, CoreError> {
        self.enter_kids_readonly_borrow_impl(
            personal_profile_id,
            authorized_server_id,
            fallback_kids_profile_id,
        )
        .await
    }

    /// Atomically exit read-only Kids borrow mode by switching SQLite active profile to
    /// `target_profile_id` FIRST under `profile_switch_lock`, and clearing `kids_readonly_borrow`
    /// only after the switch commits.
    pub async fn exit_kids_readonly_borrow(
        &self,
        target_profile_id: String,
    ) -> Result<UserProfile, CoreError> {
        self.exit_kids_readonly_borrow_impl(target_profile_id).await
    }

    /// Read-only fetch of library views for a specific profile's active server WITHOUT switching
    /// SQLite `local_profiles.is_active` (zero concurrent profile-switch race).
    pub async fn list_profile_home_libraries(
        &self,
        profile_id: String,
    ) -> Result<Option<ProfileLibrariesSnapshot>, CoreError> {
        self.list_profile_home_libraries_impl(profile_id).await
    }

    pub fn allocate_client_playback_seq(&self) -> u64 {
        self.sessions.allocate_monotonic_seq()
    }

    #[allow(clippy::too_many_arguments)]
    pub async fn record_offline_cached_playback_progress(
        &self,
        server_id: String,
        item_id: String,
        media_source_id: String,
        position_ms: u64,
        duration_ms: Option<u64>,
        is_stopped: bool,
        client_seq: Option<u64>,
    ) -> Result<bool, CoreError> {
        self.record_offline_cached_playback_progress_impl(
            server_id,
            item_id,
            media_source_id,
            position_ms,
            duration_ms,
            is_stopped,
            client_seq,
        )
        .await
    }

    pub async fn discover_plex_servers(
        &self,
        plex_token: String,
    ) -> Result<Vec<PlexDiscoveredServer>, CoreError> {
        let found = self.api.plex_discover_servers(&plex_token).await?;
        Ok(found
            .into_iter()
            .map(|item| PlexDiscoveredServer {
                name: item.name,
                machine_identifier: item.machine_identifier,
                preferred_uri: item.preferred_uri,
                is_local: item.is_local,
            })
            .collect())
    }

    pub async fn revoke_playback_relay(&self, client_session_id: String) {
        self.media_relay.revoke_session(&client_session_id);
    }

    pub async fn report_playback_event(
        &self,
        event: PlaybackEventInput,
    ) -> Result<PlaybackReportResult, CoreError> {
        self.report_playback_event_impl(event).await
    }

    pub async fn flush_offline_playback_events(&self) -> Result<FlushOfflineResult, CoreError> {
        self.flush_offline_playback_events_impl().await
    }

    pub async fn start_lan_pairing(&self, lan_ip: String) -> Result<PairingSessionInfo, CoreError> {
        self.start_lan_pairing_impl(lan_ip).await
    }

    pub async fn poll_lan_pairing_result(
        &self,
        token: String,
    ) -> Result<Option<ServerLoginInput>, CoreError> {
        self.poll_lan_pairing_result_impl(token).await
    }

    pub async fn stop_lan_pairing(&self) -> Result<(), CoreError> {
        self.stop_lan_pairing_impl().await
    }

    pub async fn record_playback_failure_sample(
        &self,
        input: PlaybackFailureSampleInput,
    ) -> Result<PlaybackDiagnosticsSummary, CoreError> {
        self.record_playback_failure_sample_impl(input).await
    }

    pub async fn get_playback_diagnostics_summary(
        &self,
    ) -> Result<PlaybackDiagnosticsSummary, CoreError> {
        self.get_playback_diagnostics_summary_impl().await
    }

    pub async fn clear_playback_failure_samples(&self) -> Result<u32, CoreError> {
        self.clear_playback_failure_samples_impl().await
    }
}
