use std::time::{Duration, Instant};

use emby_api::{
    client::normalize_base_url, is_disc_image_media_source, ms_to_ticks, ticks_to_ms, MediaItemDto,
};
use emby_store::PlaybackTrackMemoryPatch;

use crate::backends;
use crate::mappers::{
    build_remembered_track_selection, build_video_badge, can_direct_play, can_play_source,
    item_memory_scope_key, map_episode, map_media_source_summary, map_stream_track,
    normalize_opt_string, now_epoch_secs, pick_next_season_id, pick_remembered_media_source_dto,
    series_memory_scope_key,
};
use crate::playback_extras::PlaybackResolutionGuard;
#[cfg(test)]
pub(crate) use crate::playback_sync::should_skip_stale_offline_event;
use crate::session::{
    extract_skip_markers, pick_preferred_audio_language, pick_preferred_subtitle_language,
    resolve_effective_skip_markers,
};
use crate::types::{
    CoreError, EpisodeItem, EpisodePlaybackContext, MediaSourceSummary, PlaybackPlan,
    PlaybackSelectionMemoryInput, ServerKind, StreamTrackMetadata,
};
use crate::EmbyCore;

pub(crate) const RECENT_DETAIL_CACHE_TTL_SECS: u64 = 30;
pub(crate) const PLAYBACK_DETAIL_CACHE_TTL_SECS: u64 = 15;
pub(crate) const RECENT_DETAIL_CACHE_MAX_ENTRIES: usize = 4;

impl EmbyCore {
    pub(crate) fn remember_item_duration(
        &self,
        server_id: &str,
        item_id: &str,
        duration_ticks: u64,
    ) {
        if duration_ticks == 0 {
            return;
        }
        if let Ok(mut cache) = self.duration_cache.lock() {
            if cache.len() > 256 {
                cache.clear();
            }
            cache.insert((server_id.to_string(), item_id.to_string()), duration_ticks);
        }
    }

    pub(crate) fn cached_item_duration_ticks(&self, server_id: &str, item_id: &str) -> Option<u64> {
        self.duration_cache.lock().ok().and_then(|cache| {
            cache
                .get(&(server_id.to_string(), item_id.to_string()))
                .copied()
        })
    }

    pub(crate) fn cache_recent_item_detail(
        &self,
        server_id: &str,
        item_id: &str,
        detail: &MediaItemDto,
    ) {
        if let Ok(mut cache) = self.recent_item_details.lock() {
            let now = Instant::now();
            cache.retain(|_, (ts, _)| {
                now.duration_since(*ts) < Duration::from_secs(RECENT_DETAIL_CACHE_TTL_SECS)
            });
            if cache.len() >= RECENT_DETAIL_CACHE_MAX_ENTRIES {
                if let Some(oldest_key) = cache
                    .iter()
                    .min_by_key(|(_, (ts, _))| *ts)
                    .map(|(k, _)| k.clone())
                {
                    cache.remove(&oldest_key);
                }
            }
            cache.insert(
                (server_id.to_string(), item_id.to_string()),
                (now, detail.clone()),
            );
        }
    }

    pub(crate) fn take_cached_item_detail(
        &self,
        server_id: &str,
        item_id: &str,
    ) -> Option<MediaItemDto> {
        self.take_cached_item_detail_within(
            server_id,
            item_id,
            Duration::from_secs(RECENT_DETAIL_CACHE_TTL_SECS),
        )
    }

    pub(crate) fn take_cached_item_detail_within(
        &self,
        server_id: &str,
        item_id: &str,
        max_age: Duration,
    ) -> Option<MediaItemDto> {
        let mut cache = self.recent_item_details.lock().ok()?;
        let key = (server_id.to_string(), item_id.to_string());
        let (ts, dto) = cache.get(&key)?;
        if ts.elapsed() < max_age {
            Some(dto.clone())
        } else {
            if ts.elapsed() >= Duration::from_secs(RECENT_DETAIL_CACHE_TTL_SECS) {
                cache.remove(&key);
            }
            None
        }
    }

    pub(crate) fn invalidate_recent_item_detail(&self, server_id: &str, item_id: &str) {
        if let Ok(mut cache) = self.recent_item_details.lock() {
            cache.remove(&(server_id.to_string(), item_id.to_string()));
        }
    }

    /// Resolve the current season's episode list and deterministic next episode (cross-season aware)
    /// so playback drawer episode switching and auto-next business rules live strictly in Rust Core.
    pub(crate) async fn get_episode_playback_context_impl(
        &self,
        item_id: String,
    ) -> Result<EpisodePlaybackContext, CoreError> {
        let active = self.require_active_server().await?;
        let api = self.api_for_server(&active)?;
        let server_kind = ServerKind::from_storage_key(&active.server_type);
        let base_url = normalize_base_url(&active.base_url)?;
        let detail = if let Some(cached) = self.take_cached_item_detail(&active.id, &item_id) {
            cached
        } else {
            backends::get_item_detail_dto(&api, &active, &base_url, &item_id).await?
        };

        let explicit_season_id = detail
            .season_id
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string);
        let mut effective_series_id = detail
            .series_id
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string);

        let is_episode_like = detail.item_type.eq_ignore_ascii_case("Episode")
            || (explicit_season_id.is_some()
                && !detail.item_type.eq_ignore_ascii_case("Movie")
                && !detail.item_type.eq_ignore_ascii_case("Series"));
        if !is_episode_like {
            return Ok(EpisodePlaybackContext {
                series_id: None,
                season_id: None,
                season_episodes: Vec::new(),
                next_episode: None,
            });
        }

        // Tolerate `get_seasons` failures (e.g. fnOS Episode `ancestor_guid` pointing to library GUID
        // or single-season servers) so episode switching in PlayerScreen NEVER disappears.
        let mut seasons = if let Some(sid) = effective_series_id.as_deref() {
            backends::get_seasons(&api, &active, &base_url, sid)
                .await
                .unwrap_or_default()
        } else {
            Vec::new()
        };

        // On fnOS, if `get_seasons` failed, returned empty, or did not include this episode's
        // season, inspect the Season item once to discover the true parent TV GUID.
        let season_missing_in_list = explicit_season_id
            .as_deref()
            .is_some_and(|sea| !seasons.iter().any(|s| s.id == sea));
        if (seasons.is_empty() || season_missing_in_list) && server_kind == ServerKind::FnOs {
            if let Some(sea_id) = explicit_season_id.as_deref() {
                if let Ok(season_dto) =
                    backends::get_item_detail_dto(&api, &active, &base_url, sea_id).await
                {
                    if let Some(real_tv_id) = season_dto
                        .series_id
                        .as_deref()
                        .map(str::trim)
                        .filter(|s| !s.is_empty() && Some(*s) != effective_series_id.as_deref())
                    {
                        effective_series_id = Some(real_tv_id.to_string());
                        seasons = backends::get_seasons(&api, &active, &base_url, real_tv_id)
                            .await
                            .unwrap_or_default();
                    }
                }
            }
        }

        let current_season_id = explicit_season_id
            .or_else(|| {
                detail.parent_index_number.and_then(|s_num| {
                    seasons
                        .iter()
                        .find(|s| s.index_number == Some(s_num))
                        .map(|s| s.id.clone())
                })
            })
            .or_else(|| seasons.first().map(|s| s.id.clone()));

        let series_id_for_query = effective_series_id.as_deref().unwrap_or("");
        let current_season_dtos = match current_season_id.as_deref() {
            Some(sea_id) => {
                backends::get_episodes(&api, &active, &base_url, series_id_for_query, sea_id)
                    .await
                    .unwrap_or_default()
            }
            None if !series_id_for_query.is_empty()
                && matches!(server_kind, ServerKind::Emby | ServerKind::Jellyfin) =>
            {
                // Emby/Jellyfin fallback: fetch all series episodes when SeasonId is missing.
                backends::get_episodes(&api, &active, &base_url, series_id_for_query, "")
                    .await
                    .unwrap_or_default()
            }
            None => Vec::new(),
        };

        let mut season_episodes: Vec<EpisodeItem> = current_season_dtos
            .into_iter()
            .map(|dto| map_episode(server_kind, &base_url, dto))
            .collect();
        self.reconcile_episodes_with_local_progress(&active.id, &mut season_episodes)
            .await;

        let next_in_season = season_episodes
            .iter()
            .position(|ep| ep.id == item_id)
            .and_then(|idx| season_episodes.get(idx + 1))
            .cloned();

        let next_episode = if next_in_season.is_some() {
            next_in_season
        } else if let (Some(sid), Some(sea_id)) =
            (effective_series_id.as_deref(), current_season_id.as_deref())
        {
            if let Some(next_season_id) = pick_next_season_id(&seasons, sea_id) {
                let next_season_dtos =
                    backends::get_episodes(&api, &active, &base_url, sid, &next_season_id)
                        .await
                        .unwrap_or_default();
                next_season_dtos
                    .into_iter()
                    .next()
                    .map(|dto| map_episode(server_kind, &base_url, dto))
            } else {
                None
            }
        } else {
            None
        };

        Ok(EpisodePlaybackContext {
            series_id: effective_series_id,
            season_id: current_season_id,
            season_episodes,
            next_episode,
        })
    }

    pub(crate) async fn save_playback_selection_impl(
        &self,
        input: PlaybackSelectionMemoryInput,
    ) -> Result<(), CoreError> {
        if self.is_kids_readonly_borrow() {
            return Ok(());
        }
        let active = self.require_active_server().await?;
        let clean_item_id = input.item_id.trim();
        if clean_item_id.is_empty() {
            return Err(CoreError::InvalidInput {
                detail: "item_id is empty".to_string(),
            });
        }
        let clean_series_id = normalize_opt_string(input.series_id.as_deref());
        let clean_sub_mode = input.subtitle_mode.as_deref().and_then(|raw| {
            match raw.trim().to_ascii_lowercase().as_str() {
                "off" => Some("off".to_string()),
                "track" => Some("track".to_string()),
                _ => None,
            }
        });
        let now = now_epoch_secs();

        let item_patch = PlaybackTrackMemoryPatch {
            update_media_source: input.update_media_source,
            media_source_id: normalize_opt_string(input.media_source_id.as_deref()),
            media_source_name: normalize_opt_string(input.media_source_name.as_deref()),
            media_source_badge: normalize_opt_string(input.media_source_badge.as_deref()),
            clear_track_indices_on_source_change: true,
            update_audio: input.update_audio,
            audio_language: normalize_opt_string(input.audio_language.as_deref()),
            audio_label: normalize_opt_string(input.audio_label.as_deref()),
            audio_codec: normalize_opt_string(input.audio_codec.as_deref()),
            audio_track_index: input.audio_track_index,
            update_subtitle: input.update_subtitle,
            subtitle_mode: clean_sub_mode.clone(),
            subtitle_language: if clean_sub_mode.as_deref() == Some("off") {
                None
            } else {
                normalize_opt_string(input.subtitle_language.as_deref())
            },
            subtitle_label: if clean_sub_mode.as_deref() == Some("off") {
                None
            } else {
                normalize_opt_string(input.subtitle_label.as_deref())
            },
            subtitle_codec: if clean_sub_mode.as_deref() == Some("off") {
                None
            } else {
                normalize_opt_string(input.subtitle_codec.as_deref())
            },
            subtitle_track_index: if clean_sub_mode.as_deref() == Some("off") {
                None
            } else {
                input.subtitle_track_index
            },
            subtitle_external_id: if clean_sub_mode.as_deref() == Some("off") {
                None
            } else {
                normalize_opt_string(input.subtitle_external_id.as_deref())
            },
        };

        let srv_id = active.id.clone();
        let item_scope = item_memory_scope_key(clean_item_id);
        let series_scope = clean_series_id.as_deref().map(series_memory_scope_key);
        let series_patch_opt = series_scope.map(|scope| {
            let patch = PlaybackTrackMemoryPatch {
                update_media_source: input.update_media_source,
                // Per-episode media_source_id and per-file stream indices do not carry across episodes;
                // store portable name/badge/language/label hints for cross-episode inheritance.
                media_source_id: None,
                media_source_name: item_patch.media_source_name.clone(),
                media_source_badge: item_patch.media_source_badge.clone(),
                clear_track_indices_on_source_change: false,
                update_audio: input.update_audio,
                audio_language: item_patch.audio_language.clone(),
                audio_label: item_patch.audio_label.clone(),
                audio_codec: item_patch.audio_codec.clone(),
                audio_track_index: None,
                update_subtitle: input.update_subtitle,
                subtitle_mode: item_patch.subtitle_mode.clone(),
                subtitle_language: item_patch.subtitle_language.clone(),
                subtitle_label: item_patch.subtitle_label.clone(),
                subtitle_codec: item_patch.subtitle_codec.clone(),
                subtitle_track_index: None,
                subtitle_external_id: None,
            };
            (scope, patch)
        });
        self.store
            .run(move |db| {
                db.upsert_playback_track_memory(&srv_id, &item_scope, &item_patch, now)?;
                if let Some((scope, series_patch)) = series_patch_opt {
                    db.upsert_playback_track_memory(&srv_id, &scope, &series_patch, now)?;
                }
                Ok(())
            })
            .await?;

        Ok(())
    }

    pub(crate) async fn resolve_playback_impl(
        &self,
        item_id: String,
        media_source_id: Option<String>,
    ) -> Result<PlaybackPlan, CoreError> {
        let (profile_id, active) = self
            .store
            .run(|db| db.get_active_server_with_profile())
            .await?
            .ok_or(CoreError::NoActiveServer)?;
        if active.access_token.trim().is_empty() {
            return Err(CoreError::AuthFailed {
                detail: "本地凭据密钥已重置，请重新扫码或登录该服务器".to_string(),
            });
        }
        let resolution_guard = PlaybackResolutionGuard {
            profile_id: profile_id.clone(),
            server_id: active.id.clone(),
            base_url: active.base_url.clone(),
            access_token: active.access_token.clone(),
            proxy_url: active.proxy_url.clone(),
            relay_generation: self.media_relay.current_generation().map_err(|e| {
                CoreError::Storage {
                    detail: e.to_string(),
                }
            })?,
            resolve_seq: self.media_relay.begin_resolve_request().map_err(|e| {
                CoreError::Storage {
                    detail: e.to_string(),
                }
            })?,
        };
        let api = self.api_for_server(&active)?;
        let base_url = normalize_base_url(&active.base_url)?;
        let auth_context = backends::build_auth_context(&api, &active, &base_url)?;
        let cached_detail = self.take_cached_item_detail_within(
            &active.id,
            &item_id,
            Duration::from_secs(PLAYBACK_DETAIL_CACHE_TTL_SECS),
        );
        let reused_cached_detail = cached_detail.is_some();
        let (detail, pb) = backends::resolve_playback_raw(
            &api,
            &active,
            &base_url,
            &item_id,
            media_source_id.as_deref(),
            cached_detail,
        )
        .await?;
        self.ensure_playback_resolution_current(&resolution_guard)
            .await?;

        // Do not extend cache TTL when reusing an existing cached detail snapshot.
        if !reused_cached_detail {
            self.cache_recent_item_detail(&active.id, &item_id, &detail);
        }

        if pb.media_sources.is_empty() {
            return Err(CoreError::UnsupportedMedia {
                detail: "影视服务器未返回可播放的媒体源".to_string(),
            });
        }

        let clean_series_id = normalize_opt_string(detail.series_id.as_deref());
        let srv_for_mem = active.id.clone();
        let item_scope = item_memory_scope_key(&item_id);
        let series_scope = clean_series_id.as_deref().map(series_memory_scope_key);
        let (mut item_mem, mut series_mem) = self
            .store
            .run(move |db| {
                let im = db
                    .get_playback_track_memory(&srv_for_mem, &item_scope)
                    .ok()
                    .flatten();
                let sm = series_scope.as_deref().and_then(|scope| {
                    db.get_playback_track_memory(&srv_for_mem, scope)
                        .ok()
                        .flatten()
                });
                Ok((im, sm))
            })
            .await?;

        let requested_id = media_source_id
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty());

        let selected = if let Some(req_id) = requested_id {
            pb.media_sources
                .iter()
                .find(|s| s.id == req_id)
                .ok_or_else(|| CoreError::UnsupportedMedia {
                    detail: format!("requested media source '{req_id}' not found"),
                })?
        } else if let Some(remembered) = pick_remembered_media_source_dto(
            &pb.media_sources,
            item_mem.as_ref(),
            series_mem.as_ref(),
        ) {
            remembered
        } else {
            pb.media_sources
                .iter()
                .find(|s| can_direct_play(s))
                .or_else(|| pb.media_sources.iter().find(|s| can_play_source(s)))
                .unwrap_or(&pb.media_sources[0])
        };

        if !can_play_source(selected) {
            if is_disc_image_media_source(selected) {
                return Err(CoreError::UnsupportedMedia {
                    detail: format!(
                        "「{}」为 ISO 光盘镜像，当前播放器不支持直接解包原始 ISO，且服务器未返回可用的 HLS 转封装/转码流；请在服务端开启转码或转换为 MKV/MP4",
                        selected.name.as_deref().unwrap_or(&selected.id)
                    ),
                });
            }
            return Err(CoreError::UnsupportedMedia {
                detail: format!(
                    "media source '{}' does not support Direct Play or HLS streaming (switch version or enable streaming on server)",
                    selected.name.as_deref().unwrap_or(&selected.id)
                ),
            });
        }

        // Persist explicit media source choice immediately so returning to Detail or replaying remembers it.
        if requested_id.is_some() && !self.is_kids_readonly_borrow() {
            let now = now_epoch_secs();
            let source_name = normalize_opt_string(selected.name.as_deref());
            let source_badge = build_video_badge(selected);
            let srv_id = active.id.clone();
            let item_scope = item_memory_scope_key(&item_id);
            let sel_id = selected.id.clone();
            let series_scope = clean_series_id.as_deref().map(series_memory_scope_key);
            if let Ok((up_item, up_series)) = self
                .store
                .run(move |db| {
                    let ui = db
                        .upsert_playback_track_memory(
                            &srv_id,
                            &item_scope,
                            &PlaybackTrackMemoryPatch {
                                update_media_source: true,
                                media_source_id: Some(sel_id),
                                media_source_name: source_name.clone(),
                                media_source_badge: source_badge.clone(),
                                clear_track_indices_on_source_change: true,
                                ..Default::default()
                            },
                            now,
                        )
                        .ok();
                    let us = series_scope.as_deref().and_then(|scope| {
                        db.upsert_playback_track_memory(
                            &srv_id,
                            scope,
                            &PlaybackTrackMemoryPatch {
                                update_media_source: true,
                                media_source_id: None,
                                media_source_name: source_name,
                                media_source_badge: source_badge,
                                clear_track_indices_on_source_change: false,
                                ..Default::default()
                            },
                            now,
                        )
                        .ok()
                    });
                    Ok((ui, us))
                })
                .await
            {
                if let Some(updated) = up_item {
                    item_mem = Some(updated);
                }
                if let Some(updated) = up_series {
                    series_mem = Some(updated);
                }
            }
        }

        let remembered_selection =
            build_remembered_track_selection(&selected.id, item_mem.as_ref(), series_mem.as_ref());

        let play_session_id = if pb.play_session_id.trim().is_empty() {
            format!("frama-{}-{}", item_id, now_epoch_secs())
        } else {
            pb.play_session_id.clone()
        };
        // Issue a unique local session instance bound to (profile_id, server_id, item_id, media_source_id, play_session_id)
        // so playback events cannot spoof cross-profile servers and reused remote PlaySessionIds never cross-terminate.
        let client_session_id = self.sessions.register_session(
            &profile_id,
            &active.id,
            &item_id,
            &selected.id,
            &play_session_id,
        );

        let stream_url =
            backends::build_stream_url(&active, &base_url, &item_id, selected, &play_session_id)
                .ok_or_else(|| CoreError::InvalidInput {
                    detail: "failed to construct direct stream URL".to_string(),
                })?;

        let audio_tracks: Vec<StreamTrackMetadata> = selected
            .media_streams
            .iter()
            .filter(|s| s.stream_type.eq_ignore_ascii_case("Audio"))
            .map(map_stream_track)
            .collect();

        let subtitle_tracks: Vec<StreamTrackMetadata> = selected
            .media_streams
            .iter()
            .filter(|s| s.stream_type.eq_ignore_ascii_case("Subtitle"))
            .map(map_stream_track)
            .collect();

        let mut external_subtitles =
            backends::build_external_subtitles(&active, &base_url, &item_id, selected);

        let relay_stream_url = self
            .attach_media_relay_grants(
                &resolution_guard,
                &client_session_id,
                &stream_url,
                &auth_context,
                &mut external_subtitles,
            )
            .await?;

        let duration_ms = selected
            .run_time_ticks
            .or(detail.run_time_ticks)
            .filter(|&t| t > 0)
            .map(ticks_to_ms);
        if let Some(dur_ms) = duration_ms.filter(|&d| d > 0) {
            self.remember_item_duration(&active.id, &item_id, ms_to_ticks(dur_ms));
        }
        let server_resume_ms = detail
            .user_data
            .as_ref()
            .map(|u| ticks_to_ms(u.playback_position_ticks))
            .unwrap_or(0);
        let server_played = detail.user_data.as_ref().map(|u| u.played).unwrap_or(false);
        let resume_position_ms = self
            .resolve_effective_resume_ms(
                &active.id,
                &item_id,
                server_resume_ms,
                duration_ms,
                server_played,
            )
            .await;
        let skip_scope_id = clean_series_id
            .as_deref()
            .unwrap_or(item_id.as_str())
            .to_string();
        let srv_for_skip = active.id.clone();
        let custom_skip = self
            .store
            .run(move |db| db.get_series_skip_preference(&srv_for_skip, &skip_scope_id))
            .await
            .ok()
            .flatten();
        let custom_intro_end_ms = custom_skip.as_ref().and_then(|p| p.intro_end_ms);
        let custom_outro_duration_ms = custom_skip.as_ref().and_then(|p| p.outro_duration_ms);
        let chapter_markers = extract_skip_markers(&detail.chapters, duration_ms);
        let skip_markers = resolve_effective_skip_markers(
            &detail.chapters,
            duration_ms,
            custom_intro_end_ms,
            custom_outro_duration_ms,
        );

        let all_sources: Vec<MediaSourceSummary> = pb
            .media_sources
            .iter()
            .map(map_media_source_summary)
            .collect();

        let title = match (
            &detail.series_name,
            detail.parent_index_number,
            detail.index_number,
        ) {
            (Some(series), Some(s), Some(e)) => {
                format!("{series} · S{s:02}E{e:02} {}", detail.name)
            }
            (Some(series), _, _) => format!("{series} · {}", detail.name),
            _ => detail.name.clone(),
        };

        if let Err(stale_err) = self
            .ensure_playback_resolution_current(&resolution_guard)
            .await
        {
            self.media_relay.revoke_session(&client_session_id);
            return Err(stale_err);
        }

        Ok(PlaybackPlan {
            client_session_id,
            server_id: active.id.clone(),
            auth_context,
            item_id,
            series_id: clean_series_id,
            title,
            stream_url,
            relay_stream_url,
            play_session_id,
            media_source_id: selected.id.clone(),
            resume_position_ms,
            duration_ms,
            video_badge: build_video_badge(selected),
            audio_tracks,
            subtitle_tracks,
            external_subtitles,
            preferred_audio_language: pick_preferred_audio_language(&selected.media_streams),
            preferred_subtitle_language: pick_preferred_subtitle_language(&selected.media_streams),
            remembered_selection,
            media_sources: all_sources,
            intro_start_ms: skip_markers.intro_start_ms,
            intro_end_ms: skip_markers.intro_end_ms,
            outro_start_ms: skip_markers.outro_start_ms,
            chapter_intro_start_ms: chapter_markers.intro_start_ms,
            chapter_intro_end_ms: chapter_markers.intro_end_ms,
            chapter_outro_start_ms: chapter_markers.outro_start_ms,
            custom_intro_end_ms,
            custom_outro_duration_ms,
        })
    }
}
