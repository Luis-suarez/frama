use emby_api::client::normalize_base_url;
use emby_api::is_hls_stream_url;
use emby_store::SeriesSkipPreferenceRecord;
use frama_proxy::{
    validate_target_url_policy, RelayAuthSnapshot, RelayError, RelayGrantSpec,
    RelaySessionGrantBatch,
};

use crate::capabilities::capabilities_for_server_kind;
use crate::mappers::now_epoch_secs;
use crate::routing::SETTING_ENABLE_LOCAL_MEDIA_RELAY;
use crate::session::{MAX_CUSTOM_SKIP_MS, MIN_CUSTOM_SKIP_MS};
use crate::types::{
    CoreError, ExternalSubtitleTrack, RemoteSubtitleCandidate, ServerAuthContext, ServerKind,
};
use crate::EmbyCore;

pub(crate) struct PlaybackResolutionGuard {
    pub profile_id: String,
    pub server_id: String,
    pub base_url: String,
    pub access_token: String,
    pub proxy_url: Option<String>,
    pub relay_generation: u64,
    pub resolve_seq: u64,
}

impl EmbyCore {
    /// Persist (or clear when both values are None) custom per-series/item intro & outro skip durations
    /// strictly inside the currently active profile and server.
    pub(crate) async fn save_series_skip_preference_impl(
        &self,
        series_id: String,
        intro_end_ms: Option<u64>,
        outro_duration_ms: Option<u64>,
    ) -> Result<(), CoreError> {
        if self.is_kids_readonly_borrow() {
            return Ok(());
        }
        let clean_scope = series_id.trim();
        if clean_scope.is_empty() {
            return Err(CoreError::InvalidInput {
                detail: "series_id 不能为空".to_string(),
            });
        }
        let normalized_intro = match intro_end_ms {
            Some(0) | None => None,
            Some(ms) => Some(ms.clamp(MIN_CUSTOM_SKIP_MS, MAX_CUSTOM_SKIP_MS)),
        };
        let normalized_outro = match outro_duration_ms {
            Some(0) | None => None,
            Some(ms) => Some(ms.clamp(MIN_CUSTOM_SKIP_MS, MAX_CUSTOM_SKIP_MS)),
        };

        let clean_scope = clean_scope.to_string();
        let now = now_epoch_secs();
        let saved = self
            .store
            .run(move |db| {
                let Some((profile_id, active)) = db.get_active_server_with_profile()? else {
                    return Ok(false);
                };
                db.upsert_series_skip_preference_in_profile(
                    &profile_id,
                    &SeriesSkipPreferenceRecord {
                        server_id: active.id,
                        series_id: clean_scope,
                        intro_end_ms: normalized_intro,
                        outro_duration_ms: normalized_outro,
                        updated_at: now,
                    },
                )?;
                Ok(true)
            })
            .await?;
        if !saved {
            return Err(CoreError::NoActiveServer);
        }
        Ok(())
    }

    /// Query server-configured remote subtitle providers (Emby / Jellyfin only, gated by BackendCapabilities).
    pub(crate) async fn search_remote_subtitles_impl(
        &self,
        item_id: String,
        language: String,
    ) -> Result<Vec<RemoteSubtitleCandidate>, CoreError> {
        let active = self.require_active_server().await?;
        let kind = ServerKind::from_storage_key(&active.server_type);
        if !capabilities_for_server_kind(kind).supports_remote_subtitle_search {
            return Err(CoreError::InvalidInput {
                detail: "当前媒体服务器不支持在线字幕搜索".to_string(),
            });
        }
        let clean_item = item_id.trim();
        if clean_item.is_empty() {
            return Err(CoreError::InvalidInput {
                detail: "item_id 不能为空".to_string(),
            });
        }
        let clean_lang = language.trim();
        let target_lang = if clean_lang.is_empty() {
            "chi"
        } else {
            clean_lang
        };
        let api = self.api_for_server(&active)?;
        let base_url = normalize_base_url(&active.base_url)?;
        let rows = api
            .search_remote_subtitles(&base_url, &active.access_token, clean_item, target_lang)
            .await?;

        Ok(rows
            .into_iter()
            .map(|dto| RemoteSubtitleCandidate {
                id: dto.id,
                name: if dto.name.trim().is_empty() {
                    "远程字幕".to_string()
                } else {
                    dto.name
                },
                provider_name: dto.provider_name,
                format: dto.format,
                language: dto.three_letter_iso_language_name,
                download_count: dto.download_count,
                community_rating: dto.community_rating,
                is_hash_match: dto.is_hash_match,
            })
            .collect())
    }

    /// Instruct Emby / Jellyfin server to download a selected remote subtitle into its library,
    /// then invalidate recent item detail cache so an immediate playback refresh mounts the new track.
    pub(crate) async fn download_remote_subtitle_impl(
        &self,
        item_id: String,
        subtitle_id: String,
    ) -> Result<(), CoreError> {
        if self.is_kids_readonly_borrow() {
            return Err(CoreError::InvalidInput {
                detail: "儿童模式下不可修改家长媒体库字幕".to_string(),
            });
        }
        let active = self.require_active_server().await?;
        let kind = ServerKind::from_storage_key(&active.server_type);
        if !capabilities_for_server_kind(kind).supports_remote_subtitle_search {
            return Err(CoreError::InvalidInput {
                detail: "当前媒体服务器不支持在线字幕下载".to_string(),
            });
        }
        let clean_item = item_id.trim();
        let clean_sub = subtitle_id.trim();
        if clean_item.is_empty() || clean_sub.is_empty() {
            return Err(CoreError::InvalidInput {
                detail: "item_id 或 subtitle_id 不能为空".to_string(),
            });
        }
        let api = self.api_for_server(&active)?;
        let base_url = normalize_base_url(&active.base_url)?;
        api.download_remote_subtitle(&base_url, &active.access_token, clean_item, clean_sub)
            .await?;

        if let Ok(mut cache) = self.recent_item_details.lock() {
            cache.remove(&(active.id, clean_item.to_string()));
        }
        Ok(())
    }

    /// Verify that the profile, active server, active route URL, auth token, and media-relay
    /// authorization generation have not changed since `resolve_playback` started (P1-01 & P1-02).
    pub(crate) async fn ensure_playback_resolution_current(
        &self,
        guard: &PlaybackResolutionGuard,
    ) -> Result<(), CoreError> {
        self.ensure_playback_resolution_current_with_mode(guard, true)
            .await
    }

    pub(crate) async fn ensure_playback_resolution_current_with_mode(
        &self,
        guard: &PlaybackResolutionGuard,
        enforce_exclusive_resolve_seq: bool,
    ) -> Result<(), CoreError> {
        let expected_prof = guard.profile_id.clone();
        let expected_srv = guard.server_id.clone();
        let expected_url = guard.base_url.clone();
        let expected_tok = guard.access_token.clone();
        let expected_proxy = guard.proxy_url.clone();
        let same_owner = self
            .store
            .run(move |db| {
                Ok(db
                    .get_active_server_with_profile()?
                    .is_some_and(|(cur_prof, cur_srv)| {
                        cur_prof == expected_prof
                            && cur_srv.id == expected_srv
                            && cur_srv.base_url == expected_url
                            && cur_srv.access_token == expected_tok
                            && cur_srv.proxy_url == expected_proxy
                    }))
            })
            .await?;
        let current_gen =
            self.media_relay
                .current_generation()
                .map_err(|e| CoreError::Storage {
                    detail: e.to_string(),
                })?;
        let seq_current = if enforce_exclusive_resolve_seq {
            self.media_relay
                .is_resolve_seq_current(guard.resolve_seq)
                .map_err(|e| CoreError::Storage {
                    detail: e.to_string(),
                })?
        } else {
            true
        };
        if !same_owner || current_gen != guard.relay_generation || !seq_current {
            return Err(CoreError::InvalidInput {
                detail: "播放解析期间成员空间、服务器或中继状态已变更，请重试".to_string(),
            });
        }
        Ok(())
    }

    pub(crate) async fn attach_media_relay_grants(
        &self,
        guard: &PlaybackResolutionGuard,
        client_session_id: &str,
        stream_url: &str,
        auth_context: &ServerAuthContext,
        external_subtitles: &mut Vec<ExternalSubtitleTrack>,
    ) -> Result<Option<String>, CoreError> {
        self.attach_media_relay_grants_with_policy(
            guard,
            client_session_id,
            stream_url,
            auth_context,
            external_subtitles,
            false,
            false,
        )
        .await
    }

    #[allow(clippy::too_many_arguments)]
    pub(crate) async fn attach_media_relay_grants_with_policy(
        &self,
        guard: &PlaybackResolutionGuard,
        client_session_id: &str,
        stream_url: &str,
        auth_context: &ServerAuthContext,
        external_subtitles: &mut Vec<ExternalSubtitleTrack>,
        relay_hls_playlists: bool,
        require_relay_fail_closed: bool,
    ) -> Result<Option<String>, CoreError> {
        self.attach_media_relay_grants_full(
            guard,
            client_session_id,
            stream_url,
            auth_context,
            external_subtitles,
            relay_hls_playlists,
            require_relay_fail_closed,
            true,
        )
        .await
    }

    #[allow(clippy::too_many_arguments)]
    pub(crate) async fn attach_media_relay_grants_full(
        &self,
        guard: &PlaybackResolutionGuard,
        client_session_id: &str,
        stream_url: &str,
        auth_context: &ServerAuthContext,
        external_subtitles: &mut Vec<ExternalSubtitleTrack>,
        relay_hls_playlists: bool,
        require_relay_fail_closed: bool,
        enforce_exclusive_resolve_seq: bool,
    ) -> Result<Option<String>, CoreError> {
        self.ensure_playback_resolution_current_with_mode(guard, enforce_exclusive_resolve_seq)
            .await?;

        let relay_auth = RelayAuthSnapshot {
            server_id: auth_context.server_id.clone(),
            origin_scheme: auth_context.origin_scheme.clone(),
            origin_host: auth_context.origin_host.clone(),
            origin_port: auth_context.origin_port,
            auth_header_name: auth_context.auth_header_name.clone(),
            authorization_header: auth_context.authorization_header.clone(),
            secondary_header_name: auth_context.secondary_header_name.clone(),
            secondary_header_value: auth_context.secondary_header_value.clone(),
            fnos_signing_secret: auth_context.fnos_signing_secret.clone(),
            proxy_url: auth_context.proxy_url.clone(),
        };

        if let Err(RelayError::InvalidTarget(reason)) =
            validate_target_url_policy(stream_url, &relay_auth)
        {
            return Err(CoreError::InvalidInput {
                detail: format!("拒绝不安全的播放地址：{reason}"),
            });
        }
        external_subtitles.retain(|sub| validate_target_url_policy(&sub.url, &relay_auth).is_ok());

        if is_hls_stream_url(stream_url) && !relay_hls_playlists {
            return Ok(None);
        }

        if !require_relay_fail_closed {
            let prof_id = guard.profile_id.clone();
            let relay_enabled = self
                .store
                .run(move |db| {
                    db.get_profile_setting_for_profile(&prof_id, SETTING_ENABLE_LOCAL_MEDIA_RELAY)
                })
                .await
                .ok()
                .flatten()
                .map(|v| !matches!(v.trim().to_ascii_lowercase().as_str(), "false" | "0" | "no"))
                .unwrap_or(true);
            if !relay_enabled {
                return Ok(None);
            }
        }

        let batch = RelaySessionGrantBatch {
            expected_generation: guard.relay_generation,
            resolve_seq: if enforce_exclusive_resolve_seq {
                Some(guard.resolve_seq)
            } else {
                None
            },
            client_session_id: client_session_id.to_string(),
            auth: relay_auth,
            primary_stream: RelayGrantSpec {
                target_url: stream_url.to_string(),
                allow_cross_protocol_downgrade: true,
            },
            external_subtitles: external_subtitles
                .iter()
                .map(|sub| RelayGrantSpec {
                    target_url: sub.url.clone(),
                    allow_cross_protocol_downgrade: false,
                })
                .collect(),
        };

        match self.media_relay.register_session_grants(batch).await {
            Ok(granted) => {
                if let Err(stale_err) = self
                    .ensure_playback_resolution_current_with_mode(
                        guard,
                        enforce_exclusive_resolve_seq,
                    )
                    .await
                {
                    self.media_relay.revoke_session(client_session_id);
                    return Err(stale_err);
                }
                for (sub, relay_opt) in external_subtitles.iter_mut().zip(granted.subtitle_urls) {
                    sub.relay_url = relay_opt;
                }
                Ok(Some(granted.primary_url))
            }
            Err(RelayError::StaleGeneration) => {
                self.media_relay.revoke_session(client_session_id);
                Err(CoreError::InvalidInput {
                    detail: "播放解析期间成员空间、服务器或中继状态已变更，请重试".to_string(),
                })
            }
            Err(RelayError::InvalidTarget(reason)) => {
                self.media_relay.revoke_session(client_session_id);
                Err(CoreError::InvalidInput {
                    detail: format!("拒绝不安全的播放地址：{reason}"),
                })
            }
            Err(RelayError::InternalStatePoisoned(msg)) => {
                self.media_relay.revoke_session(client_session_id);
                Err(CoreError::Storage {
                    detail: format!("本地媒体中继内部状态异常，已中止播放：{msg}"),
                })
            }
            Err(RelayError::BindFailed(reason)) => {
                if require_relay_fail_closed {
                    self.media_relay.revoke_session(client_session_id);
                    return Err(CoreError::Network {
                        detail: format!("本地安全媒体中继绑定失败，已阻止无隔离直连：{reason}"),
                    });
                }
                self.ensure_playback_resolution_current_with_mode(
                    guard,
                    enforce_exclusive_resolve_seq,
                )
                .await?;
                Ok(None)
            }
        }
    }
}
