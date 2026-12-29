use std::time::{Duration, Instant};

use emby_api::{client::normalize_base_url, redact_sensitive_text};
use emby_store::ServerRecord;
use rand::rngs::OsRng;
use rand::RngCore;
use url::Url;

use crate::backends;
use crate::mappers::now_epoch_secs;
pub(crate) use crate::preferences::*;
use crate::types::{
    CoreError, EndpointProbeResult, PairingSessionInfo, ServerEndpoint, ServerKind,
    ServerLoginInput, ServerProfile, UserProfile,
};
use crate::EmbyCore;

pub(crate) const LOCAL_PROGRESS_FRESH_WINDOW_SECS: i64 = 600;
pub(crate) const LOCAL_PROGRESS_SYNC_TOLERANCE_MS: u64 = 2_000;
pub(crate) const COMPLETED_PROGRESS_THRESHOLD_PERCENT: f64 = 95.0;
pub(crate) const ENDPOINT_PROBE_COOLDOWN_SECS: u64 = 60;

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
        self.ensure_not_kids_readonly_borrow()?;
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
        let _guard = self.profile_switch_lock.lock().await;
        self.ensure_not_kids_readonly_borrow()?;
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

    pub(crate) async fn enter_kids_readonly_borrow_impl(
        &self,
        personal_profile_id: String,
        authorized_server_id: String,
        fallback_kids_profile_id: String,
    ) -> Result<Vec<ServerProfile>, CoreError> {
        let _guard = self.profile_switch_lock.lock().await;
        let clean_personal = personal_profile_id.trim().to_string();
        let clean_server = authorized_server_id.trim().to_string();
        let clean_kids = fallback_kids_profile_id.trim().to_string();
        if clean_personal.is_empty() || clean_server.is_empty() || clean_kids.is_empty() {
            return Err(CoreError::InvalidInput {
                detail: "儿童只读借用参数不能为空".to_string(),
            });
        }
        // Arm read-only borrow guard BEFORE touching active profile/server so concurrent coroutines
        // can NEVER slip a mutation onto Personal Space during the switch. Record prior state so a
        // failed re-entrant/concurrent call NEVER clears an already-active borrow lock.
        let prev_borrow = self
            .kids_readonly_borrow
            .swap(true, std::sync::atomic::Ordering::SeqCst);
        let now = now_epoch_secs();
        let result = self
            .store
            .run(move |db| {
                db.switch_active_profile_and_server(&clean_personal, &clean_server, now)
            })
            .await;

        match result {
            Ok(rows) => {
                self.media_relay.revoke_all();
                Ok(rows.into_iter().map(ServerProfile::from).collect())
            }
            Err(err) => {
                self.kids_readonly_borrow
                    .store(prev_borrow, std::sync::atomic::Ordering::SeqCst);
                self.media_relay.revoke_all();
                Err(CoreError::from(err))
            }
        }
    }

    pub(crate) async fn exit_kids_readonly_borrow_impl(
        &self,
        target_profile_id: String,
    ) -> Result<UserProfile, CoreError> {
        let _guard = self.profile_switch_lock.lock().await;
        let clean = target_profile_id.trim().to_string();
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
        self.kids_readonly_borrow
            .store(false, std::sync::atomic::Ordering::SeqCst);
        self.media_relay.revoke_all();
        Ok(UserProfile::from(switched))
    }

    pub(crate) async fn delete_profile_impl(&self, profile_id: String) -> Result<(), CoreError> {
        self.ensure_not_kids_readonly_borrow()?;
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
        self.ensure_not_kids_readonly_borrow()?;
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
        self.ensure_not_kids_readonly_borrow()?;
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

    pub(crate) async fn probe_server_endpoints_impl(
        &self,
        server_id: String,
    ) -> Result<Vec<EndpointProbeResult>, CoreError> {
        self.ensure_not_kids_readonly_borrow()?;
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
        self.ensure_not_kids_readonly_borrow()?;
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
            let probe_api = self.api_for_server(&existing)?;
            let (info, rtt_ms) =
                backends::probe_unauthenticated_endpoint(&probe_api, kind, &normalized)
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

    pub(crate) async fn start_lan_pairing_impl(
        &self,
        lan_ip: String,
    ) -> Result<PairingSessionInfo, CoreError> {
        self.ensure_not_kids_readonly_borrow()?;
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
    if kind == ServerKind::FnOs && expected.starts_with("fnos-") && probed.starts_with("fnos-") {
        return true;
    }
    probed == expected
}
