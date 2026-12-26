mod backends;
mod capabilities;
mod diagnostics;
mod mappers;
mod playback;
mod playback_extras;
mod playback_sync;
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

use emby_api::{
    client::normalize_base_url, ms_to_ticks, DeviceHeaderInfo, EmbyClient, MediaItemDto,
};
use emby_store::{EmbyStore, DEFAULT_PROFILE_ID};
use frama_proxy::{MediaRelayServer, RelayDnsResolver};
use lan_pairing::PairingHandle;
use session::PlaybackSessionCoordinator;

use crate::mappers::{
    item_memory_scope_key, map_episode, map_item_detail, map_library_view, map_media_card,
    map_season, now_epoch_secs, pick_remembered_media_source_summary, series_memory_scope_key,
};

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
}

impl EmbyCore {
    fn build_with_store_options(
        data_dir: String,
        device_info: DeviceInfo,
        credential_key_hex: Option<&str>,
        allow_rotation_recovery: bool,
        expect_sealed: bool,
    ) -> Result<Arc<Self>, CoreError> {
        let db_path = PathBuf::from(data_dir).join("frama.sqlite3");
        let store = EmbyStore::open_with_key_options(
            &db_path,
            credential_key_hex,
            allow_rotation_recovery,
            expect_sealed,
        )?;
        let initial_seq = store.max_playback_seq()?;
        let api = EmbyClient::new(DeviceHeaderInfo {
            client_name: device_info.client_name,
            device_name: device_info.device_name,
            device_id: device_info.device_id,
            app_version: device_info.app_version,
        })?;
        let relay_dns = Arc::new(RelayDnsResolver::system());
        let relay_http = api.build_media_relay_http_client_with_resolver(relay_dns.clone())?;
        let relay_session_factory = api.media_relay_session_client_factory();
        Ok(Arc::new(Self {
            api,
            store,
            media_relay: MediaRelayServer::new_with_resolver_and_session_factory(
                relay_http,
                relay_dns,
                relay_session_factory,
            ),
            pairing: Mutex::new(None),
            sessions: PlaybackSessionCoordinator::new(initial_seq),
            duration_cache: Mutex::new(HashMap::new()),
            last_endpoint_probe: Mutex::new(HashMap::new()),
            recent_item_details: Mutex::new(HashMap::new()),
        }))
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
        Self::build_with_store_options(data_dir, device_info, normalized_key, false, false)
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
        let base_url = normalize_base_url(&input.server_url)?;
        let normalized_proxy =
            crate::proxy::normalize_optional_proxy_input(input.proxy_url.as_deref())?;
        let login_api = self.api.for_proxy(normalized_proxy.as_deref())?;
        // Capture target profile BEFORE network login so switching profiles in-flight
        // can never write credentials into another member's space (P0-01).
        let target_profile_id = self.store.run(|db| db.get_active_profile()).await?.id;
        let now = now_epoch_secs();
        let mut record = backends::login_server(&login_api, &base_url, &input, now).await?;
        record.proxy_url = normalized_proxy;
        if target_profile_id != DEFAULT_PROFILE_ID {
            record.id = format!("p:{target_profile_id}:{}", record.id);
        }
        let rec_for_store = record.clone();
        let stored_id = record.id.clone();
        let pid_for_read = target_profile_id.clone();
        self.store
            .run(move |db| {
                db.upsert_server_and_activate_in_profile(
                    &target_profile_id,
                    &rec_for_store,
                    Some("主线路"),
                    now,
                )
            })
            .await?;
        self.media_relay.revoke_all();
        // Reload persisted record so re-login without specifying proxy returns the preserved proxy_url.
        let persisted = self
            .store
            .run(move |db| db.get_server_by_id_in_profile(&pid_for_read, &stored_id))
            .await?
            .unwrap_or(record);
        Ok(ServerProfile::from(persisted))
    }

    pub async fn switch_active_server(&self, server_id: String) -> Result<(), CoreError> {
        self.store
            .run(move |db| db.switch_active_server(&server_id))
            .await?;
        self.media_relay.revoke_all();
        Ok(())
    }

    pub async fn remove_server(&self, server_id: String) -> Result<(), CoreError> {
        self.store
            .run(move |db| db.remove_server(&server_id))
            .await?;
        self.media_relay.revoke_all();
        Ok(())
    }

    pub async fn get_library_views(&self) -> Result<Vec<MediaLibraryView>, CoreError> {
        let active = self.require_active_server().await?;
        let api = self.api_for_server(&active)?;
        let server_kind = ServerKind::from_storage_key(&active.server_type);
        let base_url = normalize_base_url(&active.base_url)?;
        let items = backends::get_library_views(&api, &active, &base_url).await?;
        Ok(items
            .into_iter()
            .map(|dto| map_library_view(server_kind, &base_url, dto))
            .collect())
    }

    pub async fn get_home_data(&self) -> Result<HomeData, CoreError> {
        let active = self.require_active_server().await?;
        let api = self.api_for_server(&active)?;
        let base_url = normalize_base_url(&active.base_url)?;
        let mut bundle = backends::fetch_home_bundle(&api, &active, &base_url).await?;

        // Persist fresh ratings from Latest/Favorites first so Resume episodes can inherit cached series ratings immediately.
        let no_parents = HashMap::new();
        for section in &mut bundle.latest_sections {
            self.cache_and_fill_card_ratings(&active.id, &mut section.items, &no_parents)
                .await;
        }
        self.cache_and_fill_card_ratings(&active.id, &mut bundle.favorite_items, &no_parents)
            .await;
        self.cache_and_fill_card_ratings(
            &active.id,
            &mut bundle.resume_items,
            &bundle.resume_parent_series,
        )
        .await;

        self.reconcile_home_with_local_progress(
            &active.id,
            &mut bundle.resume_items,
            &mut bundle.favorite_items,
            &mut bundle.latest_sections,
        )
        .await;

        Ok(HomeData {
            active_server: ServerProfile::from(active),
            libraries: bundle.libraries,
            resume_items: bundle.resume_items,
            favorite_items: bundle.favorite_items,
            latest_sections: bundle.latest_sections,
        })
    }

    pub async fn get_library_items(&self, query: LibraryQuery) -> Result<PagedItems, CoreError> {
        let active = self.require_active_server().await?;
        let api = self.api_for_server(&active)?;
        let server_kind = ServerKind::from_storage_key(&active.server_type);
        let base_url = normalize_base_url(&active.base_url)?;
        let resp = backends::get_library_items(&api, &active, &base_url, &query).await?;
        let mut cards: Vec<MediaCard> = resp
            .items
            .into_iter()
            .map(|dto| map_media_card(server_kind, &base_url, dto))
            .collect();
        self.cache_and_fill_card_ratings(&active.id, &mut cards, &HashMap::new())
            .await;
        let promote_recent = query.start_index == 0
            && query
                .sort_by
                .as_deref()
                .is_some_and(|s| s.contains("DatePlayed"))
            && !query
                .sort_order
                .as_deref()
                .is_some_and(|o| o.eq_ignore_ascii_case("Ascending"));
        self.reconcile_cards_with_local_progress(&active.id, &mut cards, promote_recent)
            .await;
        Ok(PagedItems {
            items: cards,
            total_count: resp.total_record_count,
            start_index: query.start_index,
        })
    }

    pub async fn get_item_detail(&self, item_id: String) -> Result<ItemDetail, CoreError> {
        let active = self.require_active_server().await?;
        let api = self.api_for_server(&active)?;
        let server_kind = ServerKind::from_storage_key(&active.server_type);
        let base_url = normalize_base_url(&active.base_url)?;
        let dto = backends::get_item_detail_dto(&api, &active, &base_url, &item_id).await?;
        self.cache_recent_item_detail(&active.id, &item_id, &dto);
        let mut detail = map_item_detail(server_kind, &base_url, dto);
        if let Some(dur_ms) = detail.duration_ms.filter(|&d| d > 0) {
            self.remember_item_duration(&active.id, &detail.id, ms_to_ticks(dur_ms));
        }
        let srv_id = active.id.clone();
        let det_id = detail.id.clone();
        let det_rating = detail.rating.filter(|&r| r.is_finite() && r > 0.0);
        let clean_sid = detail
            .series_id
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string);
        let now = now_epoch_secs();
        let (fallback_rating, item_mem, series_mem) = self
            .store
            .run(move |db| {
                let mut fb_rating = None;
                if let Some(rating) = det_rating {
                    let _ = db.upsert_item_ratings(&srv_id, &[(det_id.clone(), rating)], now);
                } else if let Some(sid) = clean_sid.as_deref() {
                    if let Ok(cached) =
                        db.load_item_ratings_map(&srv_id, &[det_id.clone(), sid.to_string()])
                    {
                        fb_rating = cached
                            .get(&det_id)
                            .copied()
                            .or_else(|| cached.get(sid).copied());
                    }
                }
                let item_m = db
                    .get_playback_track_memory(&srv_id, &item_memory_scope_key(&det_id))
                    .ok()
                    .flatten();
                let series_m = clean_sid.as_deref().and_then(|sid| {
                    db.get_playback_track_memory(&srv_id, &series_memory_scope_key(sid))
                        .ok()
                        .flatten()
                });
                Ok((fb_rating, item_m, series_m))
            })
            .await?;
        if detail.rating.is_none_or(|r| !r.is_finite() || r <= 0.0) {
            detail.rating = fallback_rating;
        }
        detail.preferred_media_source_id = pick_remembered_media_source_summary(
            &detail.media_sources,
            item_mem.as_ref(),
            series_mem.as_ref(),
        )
        .map(|s| s.id.clone());
        self.reconcile_item_detail_with_local_progress(&active.id, &mut detail)
            .await;
        Ok(detail)
    }

    pub async fn get_seasons(&self, series_id: String) -> Result<Vec<SeasonInfo>, CoreError> {
        let active = self.require_active_server().await?;
        let api = self.api_for_server(&active)?;
        let server_kind = ServerKind::from_storage_key(&active.server_type);
        let base_url = normalize_base_url(&active.base_url)?;
        let items = backends::get_seasons(&api, &active, &base_url, &series_id).await?;
        Ok(items
            .into_iter()
            .map(|dto| map_season(server_kind, &base_url, dto))
            .collect())
    }

    pub async fn get_episodes(
        &self,
        series_id: String,
        season_id: String,
    ) -> Result<Vec<EpisodeItem>, CoreError> {
        let active = self.require_active_server().await?;
        let api = self.api_for_server(&active)?;
        let server_kind = ServerKind::from_storage_key(&active.server_type);
        let base_url = normalize_base_url(&active.base_url)?;
        let items =
            backends::get_episodes(&api, &active, &base_url, &series_id, &season_id).await?;
        let mut episodes: Vec<EpisodeItem> = items
            .into_iter()
            .map(|dto| map_episode(server_kind, &base_url, dto))
            .collect();
        self.reconcile_episodes_with_local_progress(&active.id, &mut episodes)
            .await;
        Ok(episodes)
    }

    pub async fn search_items(
        &self,
        keyword: String,
        limit: u32,
        include_item_types: Option<String>,
    ) -> Result<Vec<MediaCard>, CoreError> {
        let trimmed = keyword.trim();
        if trimmed.is_empty() {
            return Ok(Vec::new());
        }
        let active = self.require_active_server().await?;
        let api = self.api_for_server(&active)?;
        let server_kind = ServerKind::from_storage_key(&active.server_type);
        let base_url = normalize_base_url(&active.base_url)?;
        let items = backends::search_items(
            &api,
            &active,
            &base_url,
            trimmed,
            limit,
            include_item_types.as_deref(),
        )
        .await?;
        let mut cards: Vec<MediaCard> = items
            .into_iter()
            .map(|dto| map_media_card(server_kind, &base_url, dto))
            .collect();
        self.cache_and_fill_card_ratings(&active.id, &mut cards, &HashMap::new())
            .await;
        Ok(cards)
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
        let active = self.require_active_server().await?;
        let api = self.api_for_server(&active)?;
        let base_url = normalize_base_url(&active.base_url)?;
        backends::set_item_played(&api, &active, &base_url, &item_id, played).await?;
        self.invalidate_recent_item_detail(&active.id, &item_id);
        let srv_id = active.id.clone();
        let _ = self
            .store
            .run(move |db| db.delete_local_playback_progress(&srv_id, &item_id))
            .await;
        Ok(())
    }

    pub async fn set_item_favorite(
        &self,
        item_id: String,
        favorite: bool,
    ) -> Result<(), CoreError> {
        let active = self.require_active_server().await?;
        let api = self.api_for_server(&active)?;
        let base_url = normalize_base_url(&active.base_url)?;
        backends::set_item_favorite(&api, &active, &base_url, &item_id, favorite).await?;
        self.invalidate_recent_item_detail(&active.id, &item_id);
        Ok(())
    }

    pub async fn get_person_items(
        &self,
        person_id: String,
        person_name: Option<String>,
        limit: u32,
    ) -> Result<Vec<MediaCard>, CoreError> {
        let active = self.require_active_server().await?;
        let api = self.api_for_server(&active)?;
        let server_kind = ServerKind::from_storage_key(&active.server_type);
        let base_url = normalize_base_url(&active.base_url)?;
        let search_keyword = person_name
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or(person_id.as_str());
        let items =
            backends::get_person_items(&api, &active, &base_url, &person_id, search_keyword, limit)
                .await?;
        let mut cards: Vec<MediaCard> = items
            .into_iter()
            .map(|dto| map_media_card(server_kind, &base_url, dto))
            .collect();
        self.cache_and_fill_card_ratings(&active.id, &mut cards, &HashMap::new())
            .await;
        Ok(cards)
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
