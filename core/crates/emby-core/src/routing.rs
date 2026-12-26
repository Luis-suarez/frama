use std::time::{Duration, Instant};

use emby_api::{
    apply_github_mirror, client::normalize_base_url, is_newer_semver, normalize_sha256_hex,
    parse_sha256_for_asset, redact_sensitive_text, select_apk_asset,
};
use emby_store::{ProfileSettingsSnapshot, ServerRecord};
use rand::rngs::OsRng;
use rand::RngCore;
use url::Url;

use crate::backends;
use crate::mappers::now_epoch_secs;
use crate::types::{
    AppPreferences, AppUpdateInfo, CoreError, EndpointProbeResult, PairingSessionInfo,
    ServerEndpoint, ServerKind, ServerLoginInput, ServerProfile, UserProfile,
};
use crate::EmbyCore;

pub(crate) const SETTING_BUFFER_PRESET: &str = "default_buffer_preset";
pub(crate) const SETTING_AUTO_PLAY_NEXT: &str = "auto_play_next_episode";
pub(crate) const SETTING_AUTO_SKIP_INTRO: &str = "auto_skip_intro";
pub(crate) const SETTING_SUBTITLE_SCALE: &str = "subtitle_scale";
pub(crate) const SETTING_SUBTITLE_BOTTOM: &str = "subtitle_bottom_padding";
pub(crate) const SETTING_SUBTITLE_STYLE: &str = "subtitle_style_preset";
pub(crate) const SETTING_ENABLE_ASS_LIBASS: &str = "enable_ass_libass";
pub(crate) const SETTING_ENABLE_LOCAL_MEDIA_RELAY: &str = "enable_local_media_relay";
pub(crate) const SETTING_ENABLE_AUTO_FRAME_RATE: &str = "enable_auto_frame_rate";
pub(crate) const SETTING_AUTO_CHECK_UPDATE: &str = "auto_check_update";
pub(crate) const SETTING_UPDATE_SOURCE_URL: &str = "update_source_url";
pub(crate) const SETTING_LAST_AUTO_UPDATE_CHECK_AT: &str = "last_auto_update_check_at";
pub(crate) const SETTING_DISMISSED_UPDATE_VERSION: &str = "dismissed_update_version";
pub(crate) const AUTO_UPDATE_CHECK_COOLDOWN_SECS: i64 = 12 * 3600;
pub(crate) const DEFAULT_OTA_MIRROR_MANIFEST_URL: &str =
    "https://objectstorage.ap-tokyo-1.oraclecloud.com/n/nrbmxewmn63f/b/frama-ota/o/releases/latest.json";
pub(crate) const GITHUB_LATEST_RELEASE_URL: &str =
    "https://api.github.com/repos/Luis-suarez/frama/releases/latest";
pub(crate) const LOCAL_PROGRESS_FRESH_WINDOW_SECS: i64 = 600;
pub(crate) const LOCAL_PROGRESS_SYNC_TOLERANCE_MS: u64 = 2_000;
pub(crate) const COMPLETED_PROGRESS_THRESHOLD_PERCENT: f64 = 95.0;
pub(crate) const ENDPOINT_PROBE_COOLDOWN_SECS: u64 = 60;

pub(crate) const PROFILE_PREFERENCE_KEYS: &[&str] = &[
    SETTING_BUFFER_PRESET,
    SETTING_AUTO_PLAY_NEXT,
    SETTING_AUTO_SKIP_INTRO,
    SETTING_SUBTITLE_SCALE,
    SETTING_SUBTITLE_BOTTOM,
    SETTING_SUBTITLE_STYLE,
    SETTING_ENABLE_ASS_LIBASS,
    SETTING_ENABLE_LOCAL_MEDIA_RELAY,
    SETTING_ENABLE_AUTO_FRAME_RATE,
    SETTING_AUTO_CHECK_UPDATE,
];

pub(crate) fn preferences_from_snapshot(snapshot: &ProfileSettingsSnapshot) -> AppPreferences {
    let raw_preset = snapshot
        .values
        .get(SETTING_BUFFER_PRESET)
        .map(String::as_str);
    let raw_auto_next = snapshot
        .values
        .get(SETTING_AUTO_PLAY_NEXT)
        .map(String::as_str);
    let raw_auto_skip = snapshot
        .values
        .get(SETTING_AUTO_SKIP_INTRO)
        .map(String::as_str);
    let raw_sub_scale = snapshot
        .values
        .get(SETTING_SUBTITLE_SCALE)
        .map(String::as_str);
    let raw_sub_bottom = snapshot
        .values
        .get(SETTING_SUBTITLE_BOTTOM)
        .map(String::as_str);
    let raw_sub_style = snapshot
        .values
        .get(SETTING_SUBTITLE_STYLE)
        .map(String::as_str);
    let raw_enable_ass_libass = snapshot
        .values
        .get(SETTING_ENABLE_ASS_LIBASS)
        .map(String::as_str);
    let raw_enable_local_media_relay = snapshot
        .values
        .get(SETTING_ENABLE_LOCAL_MEDIA_RELAY)
        .map(String::as_str);
    let raw_enable_auto_frame_rate = snapshot
        .values
        .get(SETTING_ENABLE_AUTO_FRAME_RATE)
        .map(String::as_str);
    let raw_auto_check_update = snapshot
        .values
        .get(SETTING_AUTO_CHECK_UPDATE)
        .map(String::as_str);
    AppPreferences {
        default_buffer_preset: normalize_buffer_preset(raw_preset).to_string(),
        auto_play_next_episode: parse_bool_setting(raw_auto_next, true),
        auto_skip_intro: parse_bool_setting(raw_auto_skip, false),
        subtitle_scale: raw_sub_scale
            .and_then(|v| v.trim().parse::<f32>().ok())
            .filter(|v| v.is_finite())
            .unwrap_or(1.0)
            .clamp(0.7, 1.8),
        subtitle_bottom_padding: raw_sub_bottom
            .and_then(|v| v.trim().parse::<f32>().ok())
            .filter(|v| v.is_finite())
            .unwrap_or(0.07)
            .clamp(0.03, 0.20),
        subtitle_style_preset: normalize_subtitle_style(raw_sub_style).to_string(),
        enable_ass_libass: parse_bool_setting(raw_enable_ass_libass, true),
        enable_local_media_relay: parse_bool_setting(raw_enable_local_media_relay, true),
        enable_auto_frame_rate: parse_bool_setting(raw_enable_auto_frame_rate, false),
        update_source_url: snapshot
            .device_value
            .as_deref()
            .and_then(|s| normalize_update_source_url(s).ok().flatten()),
        auto_check_update: parse_bool_setting(raw_auto_check_update, true),
    }
}

pub(crate) fn normalize_app_preferences(
    prefs: AppPreferences,
) -> Result<AppPreferences, CoreError> {
    let cleaned_update_source = match prefs.update_source_url.as_deref() {
        Some(raw) => normalize_update_source_url(raw)?,
        None => None,
    };
    Ok(AppPreferences {
        default_buffer_preset: normalize_buffer_preset(Some(&prefs.default_buffer_preset))
            .to_string(),
        auto_play_next_episode: prefs.auto_play_next_episode,
        auto_skip_intro: prefs.auto_skip_intro,
        subtitle_scale: if prefs.subtitle_scale.is_finite() {
            prefs.subtitle_scale.clamp(0.7, 1.8)
        } else {
            1.0
        },
        subtitle_bottom_padding: if prefs.subtitle_bottom_padding.is_finite() {
            prefs.subtitle_bottom_padding.clamp(0.03, 0.20)
        } else {
            0.07
        },
        subtitle_style_preset: normalize_subtitle_style(Some(&prefs.subtitle_style_preset))
            .to_string(),
        enable_ass_libass: prefs.enable_ass_libass,
        enable_local_media_relay: prefs.enable_local_media_relay,
        enable_auto_frame_rate: prefs.enable_auto_frame_rate,
        update_source_url: cleaned_update_source,
        auto_check_update: prefs.auto_check_update,
    })
}

impl EmbyCore {
    pub(crate) async fn require_active_server(&self) -> Result<ServerRecord, CoreError> {
        let server = self
            .store
            .run(|db| db.get_active_server())
            .await?
            .ok_or(CoreError::NoActiveServer)?;
        if server.access_token.trim().is_empty() {
            return Err(CoreError::AuthFailed {
                detail: "本地凭据密钥已重置，请重新扫码或登录该服务器".to_string(),
            });
        }
        Ok(server)
    }

    pub(crate) async fn list_profiles_impl(&self) -> Result<Vec<UserProfile>, CoreError> {
        let rows = self.store.run(|db| db.list_profiles()).await?;
        Ok(rows.into_iter().map(UserProfile::from).collect())
    }

    pub(crate) async fn create_profile_impl(&self, name: String) -> Result<UserProfile, CoreError> {
        let clean = name.trim().to_string();
        if clean.is_empty() {
            return Err(CoreError::InvalidInput {
                detail: "成员空间名称不能为空".to_string(),
            });
        }
        if clean.chars().count() > 24 {
            return Err(CoreError::InvalidInput {
                detail: "成员空间名称不能超过 24 个字符".to_string(),
            });
        }
        let now = now_epoch_secs();
        let mut suffix = [0u8; 3];
        OsRng.fill_bytes(&mut suffix);
        let id = format!(
            "prof-{now}-{:02x}{:02x}{:02x}",
            suffix[0], suffix[1], suffix[2]
        );
        let created = self
            .store
            .run(move |db| db.create_profile(&id, &clean, now))
            .await?;
        Ok(UserProfile::from(created))
    }

    pub(crate) async fn switch_profile_impl(
        &self,
        profile_id: String,
    ) -> Result<UserProfile, CoreError> {
        let clean = profile_id.trim().to_string();
        if clean.is_empty() {
            return Err(CoreError::InvalidInput {
                detail: "profile_id 不能为空".to_string(),
            });
        }
        let now = now_epoch_secs();
        let switched = self
            .store
            .run(move |db| db.switch_active_profile(&clean, now))
            .await?;
        self.media_relay.revoke_all();
        Ok(UserProfile::from(switched))
    }

    pub(crate) async fn delete_profile_impl(&self, profile_id: String) -> Result<(), CoreError> {
        let clean = profile_id.trim().to_string();
        if clean.is_empty() {
            return Err(CoreError::InvalidInput {
                detail: "profile_id 不能为空".to_string(),
            });
        }
        let now = now_epoch_secs();
        self.store
            .run(move |db| db.delete_profile(&clean, now))
            .await?;
        self.media_relay.revoke_all();
        Ok(())
    }

    pub(crate) async fn get_app_preferences_impl(&self) -> Result<AppPreferences, CoreError> {
        let snapshot = self
            .store
            .run(|db| {
                db.read_profile_settings_snapshot(
                    PROFILE_PREFERENCE_KEYS,
                    SETTING_UPDATE_SOURCE_URL,
                )
            })
            .await?;
        Ok(preferences_from_snapshot(&snapshot))
    }

    pub(crate) async fn save_app_preferences_impl(
        &self,
        prefs: AppPreferences,
    ) -> Result<AppPreferences, CoreError> {
        let target_profile_id = self.store.run(|db| db.get_active_profile()).await?.id;
        let normalized = normalize_app_preferences(prefs)?;
        let now = now_epoch_secs();
        let norm_for_store = normalized.clone();
        self.store
            .run(move |db| {
                let auto_next = if norm_for_store.auto_play_next_episode {
                    "true"
                } else {
                    "false"
                };
                let auto_skip = if norm_for_store.auto_skip_intro {
                    "true"
                } else {
                    "false"
                };
                let sub_scale = format!("{:.2}", norm_for_store.subtitle_scale);
                let sub_bottom = format!("{:.2}", norm_for_store.subtitle_bottom_padding);
                let enable_libass = if norm_for_store.enable_ass_libass {
                    "true"
                } else {
                    "false"
                };
                let enable_relay = if norm_for_store.enable_local_media_relay {
                    "true"
                } else {
                    "false"
                };
                let enable_afr = if norm_for_store.enable_auto_frame_rate {
                    "true"
                } else {
                    "false"
                };
                let auto_check_update = if norm_for_store.auto_check_update {
                    "true"
                } else {
                    "false"
                };
                let entries = [
                    (
                        SETTING_BUFFER_PRESET,
                        norm_for_store.default_buffer_preset.as_str(),
                    ),
                    (SETTING_AUTO_PLAY_NEXT, auto_next),
                    (SETTING_AUTO_SKIP_INTRO, auto_skip),
                    (SETTING_SUBTITLE_SCALE, sub_scale.as_str()),
                    (SETTING_SUBTITLE_BOTTOM, sub_bottom.as_str()),
                    (
                        SETTING_SUBTITLE_STYLE,
                        norm_for_store.subtitle_style_preset.as_str(),
                    ),
                    (SETTING_ENABLE_ASS_LIBASS, enable_libass),
                    (SETTING_ENABLE_LOCAL_MEDIA_RELAY, enable_relay),
                    (SETTING_ENABLE_AUTO_FRAME_RATE, enable_afr),
                    (SETTING_AUTO_CHECK_UPDATE, auto_check_update),
                ];
                db.write_profile_settings_in_tx(
                    &target_profile_id,
                    &entries,
                    Some((
                        SETTING_UPDATE_SOURCE_URL,
                        norm_for_store.update_source_url.as_deref().unwrap_or(""),
                    )),
                    now,
                )
            })
            .await?;
        if !normalized.enable_local_media_relay {
            self.media_relay.revoke_all();
        }
        Ok(normalized)
    }

    pub(crate) async fn list_server_endpoints_impl(
        &self,
        server_id: String,
    ) -> Result<Vec<ServerEndpoint>, CoreError> {
        let now = now_epoch_secs();
        let sid_for_err = server_id.clone();
        let (server, rows) = self
            .store
            .run(move |db| {
                let active_profile_id = db.get_active_profile()?.id;
                let Some(server) =
                    db.get_server_by_id_in_profile(&active_profile_id, &server_id)?
                else {
                    return Ok(None);
                };
                let mut rows = db.list_server_endpoints(&server_id)?;
                if !rows.iter().any(|r| r.base_url == server.base_url) {
                    let _ = db.upsert_server_endpoint(
                        &server_id,
                        "主线路",
                        &server.base_url,
                        None,
                        now,
                    );
                    rows = db.list_server_endpoints(&server_id)?;
                }
                Ok(Some((server, rows)))
            })
            .await?
            .ok_or_else(|| CoreError::InvalidInput {
                detail: format!("server not found in active profile: {sid_for_err}"),
            })?;
        Ok(rows
            .into_iter()
            .map(|r| ServerEndpoint {
                is_active_url: r.base_url == server.base_url,
                id: r.id,
                server_id: r.server_id,
                label: r.label,
                base_url: r.base_url,
                last_latency_ms: r.last_latency_ms,
            })
            .collect())
    }

    pub(crate) async fn add_server_endpoint_impl(
        &self,
        server_id: String,
        label: String,
        raw_url: String,
    ) -> Result<Vec<ServerEndpoint>, CoreError> {
        let normalized = normalize_base_url(&raw_url)?;
        let clean_label = label.trim();
        let effective_label = if clean_label.is_empty() {
            normalized.host_str().unwrap_or("备用线路").to_string()
        } else {
            clean_label.to_string()
        };
        let norm_str = normalized.as_str().to_string();
        let now = now_epoch_secs();
        let sid_clone = server_id.clone();
        let found = self
            .store
            .run(move |db| {
                let active_profile_id = db.get_active_profile()?.id;
                if db
                    .get_server_by_id_in_profile(&active_profile_id, &sid_clone)?
                    .is_none()
                {
                    return Ok(false);
                }
                db.upsert_server_endpoint(&sid_clone, &effective_label, &norm_str, None, now)?;
                Ok(true)
            })
            .await?;
        if !found {
            return Err(CoreError::InvalidInput {
                detail: format!("server not found in active profile: {server_id}"),
            });
        }
        self.list_server_endpoints_impl(server_id).await
    }

    pub(crate) async fn remove_server_endpoint_impl(
        &self,
        server_id: String,
        endpoint_id: i64,
    ) -> Result<Vec<ServerEndpoint>, CoreError> {
        let sid_clone = server_id.clone();
        enum RemoveOutcome {
            ServerMissing,
            EndpointMissing,
            ActiveRoute,
            NotFoundInProfile,
            Removed,
        }
        let outcome = self
            .store
            .run(move |db| {
                let active_profile_id = db.get_active_profile()?.id;
                let Some(server) =
                    db.get_server_by_id_in_profile(&active_profile_id, &sid_clone)?
                else {
                    return Ok(RemoveOutcome::ServerMissing);
                };
                let rows = db.list_server_endpoints(&sid_clone)?;
                let Some(target) = rows.iter().find(|r| r.id == endpoint_id) else {
                    return Ok(RemoveOutcome::EndpointMissing);
                };
                if target.base_url == server.base_url {
                    return Ok(RemoveOutcome::ActiveRoute);
                }
                let removed = db.remove_server_endpoint_for_server(
                    &active_profile_id,
                    &sid_clone,
                    endpoint_id,
                )?;
                Ok(if removed {
                    RemoveOutcome::Removed
                } else {
                    RemoveOutcome::NotFoundInProfile
                })
            })
            .await?;
        match outcome {
            RemoveOutcome::ServerMissing => {
                return Err(CoreError::InvalidInput {
                    detail: format!("server not found in active profile: {server_id}"),
                });
            }
            RemoveOutcome::EndpointMissing => {
                return Err(CoreError::InvalidInput {
                    detail: format!("endpoint {endpoint_id} does not belong to server {server_id}"),
                });
            }
            RemoveOutcome::ActiveRoute => {
                return Err(CoreError::InvalidInput {
                    detail: "不能删除当前正在使用的线路，请先切换到其他线路".to_string(),
                });
            }
            RemoveOutcome::NotFoundInProfile => {
                return Err(CoreError::InvalidInput {
                    detail: format!("endpoint {endpoint_id} not found for active profile"),
                });
            }
            RemoveOutcome::Removed => {}
        }
        self.list_server_endpoints_impl(server_id).await
    }

    /// Probe saved routes of a server serially (manual trigger + 60s cooldown), verify server identity
    /// strictly WITHOUT sending credentials, record fresh RTT latencies, and return sorted probe results.
    pub(crate) async fn probe_server_endpoints_impl(
        &self,
        server_id: String,
    ) -> Result<Vec<EndpointProbeResult>, CoreError> {
        let sid_clone = server_id.clone();
        let (active_profile_id, server) = self
            .store
            .run(move |db| {
                let pid = db.get_active_profile()?.id;
                let srv = db.get_server_by_id_in_profile(&pid, &sid_clone)?;
                Ok(srv.map(|s| (pid, s)))
            })
            .await?
            .ok_or_else(|| CoreError::InvalidInput {
                detail: format!("server not found in active profile: {server_id}"),
            })?;

        if let Ok(guard) = self.last_endpoint_probe.lock() {
            if let Some(last) = guard.get(&server_id) {
                let elapsed = last.elapsed();
                let cooldown = Duration::from_secs(ENDPOINT_PROBE_COOLDOWN_SECS);
                if elapsed < cooldown {
                    let remaining = (cooldown - elapsed).as_secs().max(1);
                    return Err(CoreError::InvalidInput {
                        detail: format!("测速冷却中，请在 {remaining} 秒后重试（防媒体服风控）"),
                    });
                }
            }
        }

        let kind = ServerKind::from_storage_key(&server.server_type);
        let probe_api = self.api_for_server(&server)?;
        let expected_server_id = expected_remote_server_id(&server_id, kind);
        let endpoints = self.list_server_endpoints_impl(server_id.clone()).await?;
        let mut results = Vec::with_capacity(endpoints.len());
        let now = now_epoch_secs();

        for ep in endpoints {
            match normalize_base_url(&ep.base_url) {
                Ok(url) => {
                    let probe_res =
                        backends::probe_unauthenticated_endpoint(&probe_api, kind, &url).await;
                    match probe_res {
                        Ok((info, rtt_ms)) => {
                            let matched =
                                server_identity_matches(kind, &expected_server_id, &info.id);
                            let pid = active_profile_id.clone();
                            let sid = server_id.clone();
                            let ep_url = ep.base_url.clone();
                            let lat = if matched { Some(rtt_ms) } else { None };
                            let _ = self
                                .store
                                .run(move |db| {
                                    db.update_server_endpoint_latency_in_profile(
                                        &pid, &sid, &ep_url, lat, now,
                                    )
                                })
                                .await;
                            results.push(EndpointProbeResult {
                                label: ep.label,
                                base_url: ep.base_url,
                                reachable: matched,
                                latency_ms: Some(rtt_ms),
                                server_id_matched: matched,
                                error_detail: if matched {
                                    None
                                } else {
                                    Some("线路指向不同影视服务器，已拒绝".to_string())
                                },
                            });
                        }
                        Err(err) => {
                            let pid = active_profile_id.clone();
                            let sid = server_id.clone();
                            let ep_url = ep.base_url.clone();
                            let _ = self
                                .store
                                .run(move |db| {
                                    db.update_server_endpoint_latency_in_profile(
                                        &pid, &sid, &ep_url, None, now,
                                    )
                                })
                                .await;
                            results.push(EndpointProbeResult {
                                label: ep.label,
                                base_url: ep.base_url,
                                reachable: false,
                                latency_ms: None,
                                server_id_matched: false,
                                error_detail: Some(redact_sensitive_text(&err.to_string())),
                            });
                        }
                    }
                }
                Err(err) => {
                    results.push(EndpointProbeResult {
                        label: ep.label,
                        base_url: ep.base_url,
                        reachable: false,
                        latency_ms: None,
                        server_id_matched: false,
                        error_detail: Some(redact_sensitive_text(&err.to_string())),
                    });
                }
            }
        }

        if let Ok(mut guard) = self.last_endpoint_probe.lock() {
            guard.insert(server_id, Instant::now());
        }

        results.sort_by_key(|r| {
            if r.reachable {
                (0u8, r.latency_ms.unwrap_or(u64::MAX))
            } else {
                (1u8, u64::MAX)
            }
        });
        Ok(results)
    }

    pub(crate) async fn select_server_endpoint_impl(
        &self,
        server_id: String,
        raw_url: String,
    ) -> Result<ServerProfile, CoreError> {
        let normalized = normalize_base_url(&raw_url)?;
        let sid_clone = server_id.clone();
        let (active_profile_id, existing) = self
            .store
            .run(move |db| {
                let pid = db.get_active_profile()?.id;
                let srv = db.get_server_by_id_in_profile(&pid, &sid_clone)?;
                Ok(srv.map(|s| (pid, s)))
            })
            .await?
            .ok_or_else(|| CoreError::InvalidInput {
                detail: format!("server not found in active profile: {server_id}"),
            })?;

        let current_normalized = normalize_base_url(&existing.base_url).ok();
        let switching_to_new_route = current_normalized
            .as_ref()
            .map(|u| u.as_str() != normalized.as_str())
            .unwrap_or(true);

        if switching_to_new_route {
            let kind = ServerKind::from_storage_key(&existing.server_type);
            let expected_server_id = expected_remote_server_id(&server_id, kind);
            let (info, rtt_ms) =
                backends::probe_unauthenticated_endpoint(&self.api, kind, &normalized)
                    .await
                    .map_err(|e| CoreError::Network {
                        detail: format!(
                            "目标线路验身失败，已拒绝切换（防凭据错发）：{}",
                            redact_sensitive_text(&e.to_string())
                        ),
                    })?;
            if !server_identity_matches(kind, &expected_server_id, &info.id) {
                return Err(CoreError::InvalidInput {
                    detail: "目标线路指向不同影视服务器，已拒绝切换（防凭据泄漏）".to_string(),
                });
            }
            let now = now_epoch_secs();
            let pid = active_profile_id.clone();
            let sid = server_id.clone();
            let norm_url = normalized.as_str().to_string();
            let _ = self
                .store
                .run(move |db| {
                    db.update_server_endpoint_latency_in_profile(
                        &pid,
                        &sid,
                        &norm_url,
                        Some(rtt_ms),
                        now,
                    )
                })
                .await;
        }

        // Re-verify ownership right before writing in case profile switched during remote probe.
        let now = now_epoch_secs();
        let norm_url = normalized.as_str().to_string();
        let host_label = normalized.host_str().unwrap_or("主线路").to_string();
        let sid_for_err = server_id.clone();
        enum SelectOutcome {
            ProfileSwitched,
            Missing,
            Updated(Box<ServerRecord>),
        }
        let outcome = self
            .store
            .run(move |db| {
                if db.get_active_profile()?.id != active_profile_id {
                    return Ok(SelectOutcome::ProfileSwitched);
                }
                db.update_server_base_url_in_profile(
                    &active_profile_id,
                    &server_id,
                    &norm_url,
                    now,
                )?;
                let _ = db.upsert_server_endpoint(&server_id, &host_label, &norm_url, None, now);
                Ok(
                    match db.get_server_by_id_in_profile(&active_profile_id, &server_id)? {
                        Some(updated) => SelectOutcome::Updated(Box::new(updated)),
                        None => SelectOutcome::Missing,
                    },
                )
            })
            .await?;
        let updated = match outcome {
            SelectOutcome::ProfileSwitched => {
                return Err(CoreError::InvalidInput {
                    detail: "成员空间已切换，已中止线路更新".to_string(),
                });
            }
            SelectOutcome::Missing => {
                return Err(CoreError::InvalidInput {
                    detail: format!("server not found in active profile: {sid_for_err}"),
                });
            }
            SelectOutcome::Updated(s) => *s,
        };
        self.media_relay.revoke_all();
        Ok(ServerProfile::from(updated))
    }

    pub(crate) async fn check_app_update_impl(
        &self,
        current_version: String,
        preferred_abi: String,
        custom_source_url: Option<String>,
    ) -> Result<AppUpdateInfo, CoreError> {
        let persisted = if custom_source_url.is_none() {
            self.store
                .run(|db| db.get_setting(SETTING_UPDATE_SOURCE_URL))
                .await?
        } else {
            None
        };
        let effective_source =
            resolve_effective_update_source(custom_source_url.as_deref(), persisted.as_deref())?;

        if let Some(custom) = effective_source {
            let (manifest_url, mirror_prefix, source_label) =
                resolve_update_route(Some(custom.as_str()))?;
            return self
                .check_app_update_from_url(
                    &current_version,
                    &preferred_abi,
                    &manifest_url,
                    mirror_prefix.as_deref(),
                    source_label,
                )
                .await;
        }

        let primary_url =
            Url::parse(DEFAULT_OTA_MIRROR_MANIFEST_URL).map_err(|e| CoreError::InvalidInput {
                detail: e.to_string(),
            })?;
        let fallback_url =
            Url::parse(GITHUB_LATEST_RELEASE_URL).map_err(|e| CoreError::InvalidInput {
                detail: e.to_string(),
            })?;
        self.check_app_update_with_fallback_urls(
            &current_version,
            &preferred_abi,
            &primary_url,
            "官方加速源 (Tokyo)",
            &fallback_url,
            "GitHub Releases",
        )
        .await
    }

    pub(crate) async fn check_app_update_with_fallback_urls(
        &self,
        current_version: &str,
        preferred_abi: &str,
        primary_url: &Url,
        primary_label: &str,
        fallback_url: &Url,
        fallback_label: &str,
    ) -> Result<AppUpdateInfo, CoreError> {
        let primary_res = self
            .check_app_update_from_url(
                current_version,
                preferred_abi,
                primary_url,
                None,
                primary_label,
            )
            .await;

        let primary_usable = match &primary_res {
            Ok(info) if info.latest_version.is_empty() => false,
            Ok(info) if info.has_update => {
                info.apk_download_url.is_some() && info.apk_sha256.is_some()
            }
            Ok(_) => true,
            Err(_) => false,
        };
        if primary_usable {
            return primary_res;
        }

        match self
            .check_app_update_from_url(
                current_version,
                preferred_abi,
                fallback_url,
                None,
                fallback_label,
            )
            .await
        {
            Ok(fallback_info) => Ok(fallback_info),
            Err(fallback_err) => {
                if let Ok(primary_info) = primary_res {
                    if !primary_info.latest_version.is_empty() {
                        return Ok(primary_info);
                    }
                }
                Err(fallback_err)
            }
        }
    }

    pub(crate) async fn check_app_update_auto_impl(
        &self,
        current_version: String,
        preferred_abi: String,
    ) -> Result<Option<AppUpdateInfo>, CoreError> {
        let prefs = self.get_app_preferences_impl().await?;
        if !prefs.auto_check_update {
            return Ok(None);
        }
        let now = now_epoch_secs();
        let last_checked_at = self
            .store
            .run(|db| db.get_setting(SETTING_LAST_AUTO_UPDATE_CHECK_AT))
            .await?
            .and_then(|raw| raw.trim().parse::<i64>().ok())
            .unwrap_or(0);
        if last_checked_at > 0
            && now.saturating_sub(last_checked_at) < AUTO_UPDATE_CHECK_COOLDOWN_SECS
        {
            return Ok(None);
        }

        let info = self
            .check_app_update_impl(current_version, preferred_abi, None)
            .await?;

        // Persist cooldown timestamp only after a successful check so boot-time transient offline
        // failures do not consume the 12-hour window.
        let now_str = now.to_string();
        let _ = self
            .store
            .run(move |db| db.set_setting(SETTING_LAST_AUTO_UPDATE_CHECK_AT, &now_str, now))
            .await;

        if info.has_update {
            Ok(Some(info))
        } else {
            Ok(None)
        }
    }

    pub(crate) async fn dismiss_app_update_impl(&self, version: String) -> Result<(), CoreError> {
        let clean = normalize_update_version_key(&version);
        if clean.is_empty() {
            return Err(CoreError::InvalidInput {
                detail: "版本号不能为空".to_string(),
            });
        }
        let now = now_epoch_secs();
        self.store
            .run(move |db| db.set_setting(SETTING_DISMISSED_UPDATE_VERSION, &clean, now))
            .await?;
        Ok(())
    }

    pub(crate) async fn check_app_update_from_url(
        &self,
        current_version: &str,
        preferred_abi: &str,
        release_api_url: &Url,
        mirror_prefix: Option<&str>,
        source_label: &str,
    ) -> Result<AppUpdateInfo, CoreError> {
        let release = self
            .api
            .fetch_latest_github_release(release_api_url)
            .await?;

        let latest = if !release.tag_name.trim().is_empty() {
            release.tag_name.trim().to_string()
        } else {
            release.version.unwrap_or_default().trim().to_string()
        };
        let has_update = !latest.is_empty() && is_newer_semver(current_version, &latest);

        let raw_notes = release.body.or(release.notes);
        let notes_preview = raw_notes
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(|s| s.chars().take(240).collect::<String>());

        let mut apk_download_url: Option<String> = None;
        let mut apk_sha256: Option<String> =
            release.sha256.as_deref().and_then(normalize_sha256_hex);
        let mut apk_size_bytes: Option<u64> = release.size_bytes.filter(|&sz| sz > 0);

        // Only resolve APK download URLs and fetch SHA256SUMS.txt when an update is actually available.
        // Avoids spurious network errors when users already on the latest version check for updates.
        if has_update {
            // Path A: Direct LAN / custom OTA manifest with explicit `apk_url`.
            if let Some(raw_apk) = release
                .apk_url
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
            {
                let resolved = Url::parse(raw_apk)
                    .or_else(|_| release_api_url.join(raw_apk))
                    .map(|u| u.to_string())
                    .unwrap_or_else(|_| raw_apk.to_string());
                apk_download_url = Some(match mirror_prefix {
                    Some(prefix) => apply_github_mirror(prefix, &resolved),
                    None => resolved,
                });
            } else if let Some(asset) = select_apk_asset(&release.assets, preferred_abi) {
                // Path B: GitHub Releases API assets list (ABI-matched APK + SHA256SUMS.txt).
                let raw_dl = asset.browser_download_url.trim().to_string();
                apk_download_url = Some(match mirror_prefix {
                    Some(prefix) => apply_github_mirror(prefix, &raw_dl),
                    None => raw_dl,
                });
                if asset.size > 0 {
                    apk_size_bytes = Some(asset.size);
                }
                if apk_sha256.is_none() {
                    apk_sha256 = asset.sha256.as_deref().and_then(normalize_sha256_hex);
                }
                if apk_sha256.is_none() {
                    if let Some(sums_asset) = release.assets.iter().find(|a| {
                        let lower = a.name.to_ascii_lowercase();
                        lower == "sha256sums.txt" || lower.ends_with(".sha256")
                    }) {
                        let sums_raw = match mirror_prefix {
                            Some(prefix) => {
                                apply_github_mirror(prefix, sums_asset.browser_download_url.trim())
                            }
                            None => sums_asset.browser_download_url.trim().to_string(),
                        };
                        let sums_url = Url::parse(&sums_raw).map_err(|e| CoreError::Network {
                            detail: format!("SHA256SUMS 地址无效：{e}"),
                        })?;
                        let sums_text =
                            self.api.fetch_text_resource(&sums_url).await.map_err(|e| {
                                CoreError::Network {
                                    detail: format!(
                                        "无法拉取 SHA256SUMS 校验清单，已中止升级检查：{e}"
                                    ),
                                }
                            })?;
                        apk_sha256 = parse_sha256_for_asset(&sums_text, &asset.name);
                    }
                }
            }
        }

        let release_url = if !release.html_url.trim().is_empty() {
            release.html_url.trim().to_string()
        } else {
            release_api_url.to_string()
        };

        let dismissed_version = self
            .store
            .run(|db| db.get_setting(SETTING_DISMISSED_UPDATE_VERSION))
            .await
            .ok()
            .flatten();
        let is_dismissed = has_update
            && dismissed_version
                .as_deref()
                .map(|d| {
                    let norm_d = normalize_update_version_key(d);
                    !norm_d.is_empty() && norm_d == normalize_update_version_key(&latest)
                })
                .unwrap_or(false);

        Ok(AppUpdateInfo {
            current_version: current_version.trim().to_string(),
            latest_version: latest,
            has_update,
            release_url,
            apk_download_url,
            apk_sha256,
            apk_size_bytes,
            notes_preview,
            source_label: source_label.to_string(),
            is_dismissed,
        })
    }

    pub(crate) async fn start_lan_pairing_impl(
        &self,
        lan_ip: String,
    ) -> Result<PairingSessionInfo, CoreError> {
        let handle = lan_pairing::start_lan_pairing(&lan_ip).await?;
        let info = PairingSessionInfo {
            pair_url: handle.info.pair_url.clone(),
            token: handle.info.token.clone(),
            port: handle.info.port,
            expires_in_secs: handle.info.expires_in_secs,
        };
        let mut slot = self.pairing.lock().map_err(|_| CoreError::Pairing {
            detail: "pairing state lock poisoned".to_string(),
        })?;
        if let Some(mut old) = slot.replace(handle) {
            old.stop();
        }
        Ok(info)
    }

    pub(crate) async fn poll_lan_pairing_result_impl(
        &self,
        token: String,
    ) -> Result<Option<ServerLoginInput>, CoreError> {
        let slot = self.pairing.lock().map_err(|_| CoreError::Pairing {
            detail: "pairing state lock poisoned".to_string(),
        })?;
        let Some(handle) = slot.as_ref() else {
            return Ok(None);
        };
        Ok(handle.poll_result(&token).map(|s| ServerLoginInput {
            server_kind: ServerKind::from_storage_key(&s.server_kind),
            server_url: s.server_url,
            username: s.username,
            password: s.password,
            display_name: s.display_name,
            proxy_url: s.proxy_url,
        }))
    }

    pub(crate) async fn stop_lan_pairing_impl(&self) -> Result<(), CoreError> {
        let mut slot = self.pairing.lock().map_err(|_| CoreError::Pairing {
            detail: "pairing state lock poisoned".to_string(),
        })?;
        if let Some(mut old) = slot.take() {
            old.stop();
        }
        Ok(())
    }
}

pub(crate) fn is_loopback_url(url: &Url) -> bool {
    matches!(
        url.host_str().map(|h| h.to_ascii_lowercase()).as_deref(),
        Some("127.0.0.1" | "localhost" | "::1" | "[::1]")
    )
}

pub(crate) fn expected_remote_server_id(server_id: &str, kind: ServerKind) -> String {
    let raw = if let Some(rest) = server_id.strip_prefix("p:") {
        rest.split_once(':')
            .map(|(_, tail)| tail)
            .unwrap_or(server_id)
    } else {
        server_id
    };
    match kind {
        ServerKind::Emby | ServerKind::Jellyfin => raw.split(':').next().unwrap_or("").to_string(),
        ServerKind::Plex | ServerKind::FnOs => raw.split(':').nth(1).unwrap_or("").to_string(),
    }
}

pub(crate) fn server_identity_matches(
    kind: ServerKind,
    expected_server_id: &str,
    probed_id: &str,
) -> bool {
    let expected = expected_server_id.trim();
    let probed = probed_id.trim();
    if expected.is_empty() {
        return !probed.is_empty();
    }
    if probed.is_empty() {
        return false;
    }
    // fnOS servers without machine_id/guid fall back to host-derived `fnos-<host>` IDs;
    // when both sides have real IDs, require exact match.
    if kind == ServerKind::FnOs && expected.starts_with("fnos-") && probed.starts_with("fnos-") {
        return true;
    }
    probed == expected
}

pub(crate) fn normalize_update_version_key(raw: &str) -> String {
    raw.trim()
        .trim_start_matches(['v', 'V'])
        .trim()
        .to_ascii_lowercase()
}

pub(crate) fn normalize_update_source_url(raw: &str) -> Result<Option<String>, CoreError> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Ok(None);
    }
    let parsed = Url::parse(trimmed).map_err(|e| CoreError::InvalidInput {
        detail: format!("更新源地址无效：{e}"),
    })?;
    if parsed.scheme() != "http" && parsed.scheme() != "https" {
        return Err(CoreError::InvalidInput {
            detail: "更新源地址仅支持 http:// 或 https://".to_string(),
        });
    }
    Ok(Some(parsed.to_string()))
}

/// Resolve effective update source distinguishing explicit official override (`Some("")`) from
/// unset (`None`, which falls back to persisted SQLite setting).
pub(crate) fn resolve_effective_update_source(
    custom_source_url: Option<&str>,
    persisted_source_url: Option<&str>,
) -> Result<Option<String>, CoreError> {
    match custom_source_url {
        Some(raw) if raw.trim().is_empty() => Ok(None),
        Some(raw) => normalize_update_source_url(raw),
        None => {
            Ok(persisted_source_url.and_then(|s| normalize_update_source_url(s).ok().flatten()))
        }
    }
}

pub(crate) fn resolve_update_route(
    configured: Option<&str>,
) -> Result<(Url, Option<String>, &'static str), CoreError> {
    let Some(raw) = configured.map(str::trim).filter(|s| !s.is_empty()) else {
        let official =
            Url::parse(GITHUB_LATEST_RELEASE_URL).map_err(|e| CoreError::InvalidInput {
                detail: e.to_string(),
            })?;
        return Ok((official, None, "GitHub Releases"));
    };

    let parsed = Url::parse(raw).map_err(|e| CoreError::InvalidInput {
        detail: format!("更新源地址无效：{e}"),
    })?;
    let path_lower = parsed.path().to_ascii_lowercase();
    let is_direct_manifest = path_lower.ends_with(".json")
        || path_lower.contains("/releases/latest")
        || path_lower.contains("/update");

    if is_direct_manifest {
        Ok((parsed, None, "局域网 / 自定义源"))
    } else {
        let prefix = raw.trim_end_matches('/').to_string();
        // Query official GitHub Releases metadata directly and apply the mirror prefix
        // only to release binary & SHA256SUMS downloads.
        let official =
            Url::parse(GITHUB_LATEST_RELEASE_URL).map_err(|e| CoreError::InvalidInput {
                detail: e.to_string(),
            })?;
        Ok((official, Some(prefix), "GitHub 镜像加速"))
    }
}

pub(crate) fn parse_bool_setting(raw: Option<&str>, default_val: bool) -> bool {
    match raw.map(|s| s.trim().to_ascii_lowercase()) {
        Some(v) if matches!(v.as_str(), "true" | "1" | "yes") => true,
        Some(v) if matches!(v.as_str(), "false" | "0" | "no") => false,
        _ => default_val,
    }
}

pub(crate) fn normalize_subtitle_style(raw: Option<&str>) -> &'static str {
    match raw.map(str::trim).unwrap_or("outline") {
        "shadow_box" => "shadow_box",
        "yellow_outline" => "yellow_outline",
        _ => "outline",
    }
}

pub(crate) fn normalize_buffer_preset(raw: Option<&str>) -> &'static str {
    match raw.map(str::trim).unwrap_or("standard") {
        "high_bitrate" => "high_bitrate",
        "fast_start" => "fast_start",
        _ => "standard",
    }
}
