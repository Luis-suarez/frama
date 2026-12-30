use std::time::Duration;

use emby_api::client::normalize_base_url;
use emby_api::{
    build_transcoding_stream_url, fnos_build_image_url, is_disc_image_media_source,
    is_hls_stream_url, ms_to_ticks, plex_build_hls_transcode_url_for_source, plex_build_image_url,
    strip_same_origin_url_credentials, ticks_to_ms, MediaSourceDto,
};
use emby_store::PlaybackTrackMemoryPatch;

use crate::backends;
use crate::mappers::{
    build_remembered_track_selection, build_video_badge, can_direct_play, can_play_source,
    has_transcode_stream, is_avplayer_native_container, item_memory_scope_key,
    map_media_source_summary, map_stream_track, normalize_opt_string, now_epoch_secs,
    pick_remembered_media_source_dto, series_memory_scope_key,
};
use crate::playback::PLAYBACK_DETAIL_CACHE_TTL_SECS;
use crate::playback_extras::PlaybackResolutionGuard;
use crate::session::{
    extract_skip_markers, pick_preferred_audio_language, pick_preferred_subtitle_language,
    resolve_effective_skip_markers,
};
use crate::types::{CoreError, MediaSourceSummary, PlaybackPlan, ServerKind, StreamTrackMetadata};
use crate::EmbyCore;

impl EmbyCore {
    /// Resolve playback for Apple native clients (`macOS` `FramaMpvDynamic` and `iOS/iPadOS` `AVFoundation`):
    /// - Enforces loopback `frama-proxy` relay (including `.m3u8` HLS playlist rewriting) with strict Fail-Closed
    ///   policy so Swift never attaches origin credentials to `libmpv` or `AVURLAsset` HTTP headers.
    /// - Supports cellular bitrate ceiling (`max_bitrate_bps`) and iOS `AVPlayer` container compatibility
    ///   (`require_avplayer_compatible`), automatically negotiating server HLS remux/transcoding for `.mkv`/`.iso`
    ///   or returning an actionable `CoreError::UnsupportedMedia` when server transcoding is disabled.
    pub(crate) async fn resolve_apple_playback_impl(
        &self,
        item_id: String,
        media_source_id: Option<String>,
        max_bitrate_bps: Option<u64>,
        require_avplayer_compatible: bool,
    ) -> Result<PlaybackPlan, CoreError> {
        let (profile_id, active) = self
            .store
            .run(|db| db.get_active_server_with_profile())
            .await?
            .ok_or(CoreError::NoActiveServer)?;
        if active.access_token.trim().is_empty() {
            return Err(CoreError::AuthFailed {
                detail: "本地凭据密钥已重置，请重新登录该服务器".to_string(),
            });
        }
        let server_kind = ServerKind::from_storage_key(&active.server_type);
        let effective_bitrate_cap = max_bitrate_bps.filter(|&b| b > 0);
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

        let (detail, pb) = if matches!(server_kind, ServerKind::Emby | ServerKind::Jellyfin)
            && (require_avplayer_compatible || effective_bitrate_cap.is_some())
        {
            if let Some(det) = cached_detail {
                let pb = api
                    .get_playback_info_with_options(
                        &base_url,
                        &active.user_id,
                        &active.access_token,
                        &item_id,
                        media_source_id.as_deref(),
                        effective_bitrate_cap,
                        require_avplayer_compatible,
                    )
                    .await?;
                (det, pb)
            } else {
                let (det_res, pb_res) = tokio::join!(
                    api.get_item_detail(&base_url, &active.user_id, &active.access_token, &item_id),
                    api.get_playback_info_with_options(
                        &base_url,
                        &active.user_id,
                        &active.access_token,
                        &item_id,
                        media_source_id.as_deref(),
                        effective_bitrate_cap,
                        require_avplayer_compatible,
                    ),
                );
                (det_res?, pb_res?)
            }
        } else {
            backends::resolve_playback_raw(
                &api,
                &active,
                &base_url,
                &item_id,
                media_source_id.as_deref(),
                cached_detail,
            )
            .await?
        };
        self.ensure_playback_resolution_current(&resolution_guard)
            .await?;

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

        let selected: &MediaSourceDto = if let Some(req_id) = requested_id {
            pb.media_sources
                .iter()
                .find(|s| s.id == req_id)
                .ok_or_else(|| CoreError::UnsupportedMedia {
                    detail: format!("未找到指定的媒体版本源 '{req_id}'"),
                })?
        } else if effective_bitrate_cap.is_some() || require_avplayer_compatible {
            // Honor a remembered edition when it already fits within the active cellular cap
            // (and AVPlayer compatibility constraint if required), so switching between multiple
            // cap-compliant editions (e.g. 1080p Mandarin 5 Mbps vs 1080p Original 6.5 Mbps)
            // never gets overridden by raw bitrate rank.
            let remembered_within_cap = pick_remembered_media_source_dto(
                &pb.media_sources,
                item_mem.as_ref(),
                series_mem.as_ref(),
            )
            .filter(|s| {
                let playable = can_play_source(s) || server_kind == ServerKind::Plex;
                let fits_cap = match (effective_bitrate_cap, s.bitrate) {
                    (Some(cap), Some(br)) => br <= cap,
                    (Some(_), None) => false,
                    (None, _) => true,
                };
                let av_ok = !require_avplayer_compatible
                    || is_avplayer_native_container(s)
                    || has_transcode_stream(s);
                playable && fits_cap && av_ok
            });
            remembered_within_cap.unwrap_or_else(|| {
                pb.media_sources
                    .iter()
                    .filter(|s| can_play_source(s) || server_kind == ServerKind::Plex)
                    .max_by_key(|s| {
                        let fits_cap = match (effective_bitrate_cap, s.bitrate) {
                            (Some(cap), Some(br)) => br <= cap,
                            (Some(_), None) => false,
                            (None, _) => true,
                        };
                        let av_native =
                            !require_avplayer_compatible || is_avplayer_native_container(s);
                        let has_hls = has_transcode_stream(s);
                        let br_rank = if fits_cap {
                            s.bitrate.unwrap_or(0)
                        } else {
                            u64::MAX.saturating_sub(s.bitrate.unwrap_or(0))
                        };
                        (fits_cap, av_native || has_hls, av_native, br_rank)
                    })
                    .unwrap_or(&pb.media_sources[0])
            })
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

        let is_iso = is_disc_image_media_source(selected);
        let av_incompatible =
            require_avplayer_compatible && !is_avplayer_native_container(selected);
        let exceeds_cellular_cap =
            effective_bitrate_cap.is_some_and(|cap| selected.bitrate.is_none_or(|br| br > cap));
        let wants_hls = is_iso || av_incompatible || exceeds_cellular_cap;

        let mut negotiated_hls: Option<String> = None;
        if wants_hls {
            negotiated_hls =
                build_transcoding_stream_url(&base_url, selected.transcoding_url.as_deref())
                    .or_else(|| {
                        // Never treat an uncapped original `.m3u8` `direct_stream_url` as bitrate-capped!
                        if exceeds_cellular_cap {
                            None
                        } else {
                            selected
                                .direct_stream_url
                                .as_deref()
                                .filter(|u| is_hls_stream_url(u))
                                .and_then(|u| build_transcoding_stream_url(&base_url, Some(u)))
                        }
                    });
            // `fnos_negotiate_hls_stream` does not accept a client `max_bitrate_bps` cap; never silently
            // pass uncapped/unknown-bitrate streams through when cellular bitrate protection is active (`[C8-P1-06]`).
            if negotiated_hls.is_none() && server_kind == ServerKind::FnOs && !exceeds_cellular_cap
            {
                let signing_secret = if active.auth_extra.trim().is_empty() {
                    "trimemedia-web"
                } else {
                    active.auth_extra.as_str()
                };
                negotiated_hls = api
                    .fnos_negotiate_hls_stream(
                        &base_url,
                        &active.access_token,
                        signing_secret,
                        &item_id,
                        &selected.id,
                    )
                    .await;
            } else if negotiated_hls.is_none() && server_kind == ServerKind::Plex {
                negotiated_hls = plex_build_hls_transcode_url_for_source(
                    &base_url,
                    &item_id,
                    Some(&selected.id),
                    effective_bitrate_cap,
                );
            }
        }

        let stream_url = if let Some(hls_url) = negotiated_hls {
            hls_url
        } else if is_iso {
            return Err(CoreError::UnsupportedMedia {
                detail: format!(
                    "「{}」为 ISO 光盘镜像，服务器未返回可用的 HLS 转封装流；请在服务器端开启转码或转换为 MKV/MP4",
                    selected.name.as_deref().unwrap_or(&selected.id)
                ),
            });
        } else if av_incompatible {
            let container_label = selected
                .container
                .as_deref()
                .unwrap_or("MKV")
                .to_ascii_uppercase();
            return Err(CoreError::UnsupportedMedia {
                detail: format!(
                    "「{}」为 {container_label} 封装，iOS / iPadOS 原生播放器需通过服务端 HLS 转封装播放，但当前服务器未返回 HLS 流；请在服务器端开启转码/转封装，或在 Mac 端直接原画硬解播放",
                    selected.name.as_deref().unwrap_or(&selected.id)
                ),
            });
        } else if exceeds_cellular_cap {
            let cap_mbps = effective_bitrate_cap.unwrap_or(0) as f64 / 1_000_000.0;
            if let Some(br) = selected.bitrate {
                let src_mbps = br as f64 / 1_000_000.0;
                return Err(CoreError::UnsupportedMedia {
                    detail: format!(
                        "当前片源码率（{src_mbps:.1} Mbps）超出蜂窝省流上限（{cap_mbps:.0} Mbps），且服务器未开启实时转码；请切换至 Wi-Fi 或在设置中调整蜂窝播放画质策略"
                    ),
                });
            } else {
                return Err(CoreError::UnsupportedMedia {
                    detail: format!(
                        "当前片源未标注码率且服务器未开启实时转码，无法保证低于蜂窝省流上限（{cap_mbps:.0} Mbps）；请确认后继续原画播放或切换至 Wi-Fi"
                    ),
                });
            }
        } else {
            backends::build_stream_url(&active, &base_url, &item_id, selected, &play_session_id)
                .ok_or_else(|| CoreError::UnsupportedMedia {
                    detail: format!(
                        "媒体源「{}」不支持直连播放或 HLS 串流，请切换其他版本或在服务器端开启串流",
                        selected.name.as_deref().unwrap_or(&selected.id)
                    ),
                })?
        };

        let client_session_id = self.sessions.register_session(
            &profile_id,
            &active.id,
            &item_id,
            &selected.id,
            &play_session_id,
        );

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
            .attach_media_relay_grants_with_policy(
                &resolution_guard,
                &client_session_id,
                &stream_url,
                &auth_context,
                &mut external_subtitles,
                true,
                require_avplayer_compatible,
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

    /// Resolve a single-file direct-stream loopback relay for background offline caching WITHOUT
    /// invalidating concurrent downloads or active foreground playback (`enforce_exclusive_resolve_seq = false`).
    pub(crate) async fn resolve_apple_offline_download_impl(
        &self,
        item_id: String,
        media_source_id: Option<String>,
        require_avplayer_compatible: bool,
        expected_server_id: Option<String>,
    ) -> Result<PlaybackPlan, CoreError> {
        let wanted_srv = expected_server_id
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string);
        let (profile_id, active) = self
            .store
            .run(move |db| {
                if let Some(sid) = wanted_srv {
                    let profile = db.get_active_profile()?;
                    let srv = db.get_server_by_id_in_profile(&profile.id, &sid)?;
                    Ok(srv.map(|s| (profile.id, s)))
                } else {
                    db.get_active_server_with_profile()
                }
            })
            .await?
            .ok_or_else(|| {
                if expected_server_id.is_some() {
                    CoreError::InvalidInput {
                        detail: "该离线缓存任务所属的媒体服务器在当前空间中不存在".to_string(),
                    }
                } else {
                    CoreError::NoActiveServer
                }
            })?;
        if active.access_token.trim().is_empty() {
            return Err(CoreError::AuthFailed {
                detail: "本地凭据密钥已重置，请重新登录该服务器".to_string(),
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
            resolve_seq: 0,
        };

        let api = self.api_for_server(&active)?;
        let base_url = normalize_base_url(&active.base_url)?;
        let auth_context = backends::build_auth_context(&api, &active, &base_url)?;
        let (detail, pb) = backends::resolve_playback_raw(
            &api,
            &active,
            &base_url,
            &item_id,
            media_source_id.as_deref(),
            None,
        )
        .await?;
        if detail.item_type.eq_ignore_ascii_case("Series")
            || detail.item_type.eq_ignore_ascii_case("Season")
        {
            return Err(CoreError::InvalidInput {
                detail: "请选择具体剧集分集进行离线缓存".to_string(),
            });
        }
        if pb.media_sources.is_empty() {
            return Err(CoreError::UnsupportedMedia {
                detail: "影视服务器未返回可离线缓存的媒体文件源".to_string(),
            });
        }

        let clean_series_id = normalize_opt_string(detail.series_id.as_deref());
        let srv_for_mem = active.id.clone();
        let item_scope = item_memory_scope_key(&item_id);
        let series_scope = clean_series_id.as_deref().map(series_memory_scope_key);
        let (item_mem, series_mem) = self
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
        let selected: &MediaSourceDto = pick_offline_media_source_dto(
            &pb.media_sources,
            requested_id,
            item_mem.as_ref(),
            series_mem.as_ref(),
            require_avplayer_compatible,
        )?;

        if is_disc_image_media_source(selected) {
            return Err(CoreError::UnsupportedMedia {
                detail: "ISO 光盘镜像不支持单文件离线缓存，请切换为 MKV 或 MP4 版本".to_string(),
            });
        }
        let server_kind = ServerKind::from_storage_key(&active.server_type);
        let nonce_hex = {
            use rand::RngCore as _;
            let mut b = [0u8; 8];
            rand::rngs::OsRng.fill_bytes(&mut b);
            b.iter().map(|x| format!("{x:02x}")).collect::<String>()
        };
        let play_session_id = if pb.play_session_id.trim().is_empty() {
            format!("frama-dl-{item_id}-{nonce_hex}")
        } else {
            pb.play_session_id.clone()
        };

        let mut remuxed_to_mp4 = false;
        let direct_url = if require_avplayer_compatible && !is_avplayer_native_container(selected) {
            if matches!(server_kind, ServerKind::Emby | ServerKind::Jellyfin)
                && selected.supports_transcoding
            {
                let mut remux_url = base_url
                    .join(&format!("Videos/{item_id}/stream.mp4"))
                    .map_err(|e| CoreError::InvalidInput {
                        detail: emby_api::redact_sensitive_text(&e.to_string()),
                    })?;
                {
                    let mut q = remux_url.query_pairs_mut();
                    q.append_pair("Static", "false");
                    q.append_pair("MediaSourceId", &selected.id);
                    if !play_session_id.is_empty() {
                        q.append_pair("PlaySessionId", &play_session_id);
                    }
                    q.append_pair("VideoCodec", "copy");
                    q.append_pair("AudioCodec", "aac");
                    q.append_pair("Container", "mp4");
                }
                remuxed_to_mp4 = true;
                remux_url.to_string()
            } else {
                let ext = selected
                    .container
                    .as_deref()
                    .unwrap_or("MKV")
                    .to_ascii_uppercase();
                return Err(CoreError::UnsupportedMedia {
                    detail: format!(
                        "当前片源为 {ext} 封装且服务器未开启转封装/转码，iOS / iPadOS 离线缓存需服务端开启转封装或提供 MP4 版本"
                    ),
                });
            }
        } else {
            backends::build_stream_url(&active, &base_url, &item_id, selected, &play_session_id)
                .filter(|u| !is_hls_stream_url(u))
                .ok_or_else(|| CoreError::UnsupportedMedia {
                    detail: "该片源仅提供在线流媒体格式，暂不支持离线缓存".to_string(),
                })?
        };

        let dl_session_id = format!("dl-{item_id}-{nonce_hex}");
        let mut ext_subs =
            backends::build_external_subtitles(&active, &base_url, &item_id, selected);
        let relay_stream_url = self
            .attach_media_relay_grants_full(
                &resolution_guard,
                &dl_session_id,
                &direct_url,
                &auth_context,
                &mut ext_subs,
                false,
                true,
                false,
            )
            .await?;

        let duration_ms = selected
            .run_time_ticks
            .or(detail.run_time_ticks)
            .filter(|&t| t > 0)
            .map(ticks_to_ms);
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
            .map(|s| {
                let mut summary = map_media_source_summary(s);
                if remuxed_to_mp4 && s.id == selected.id {
                    summary.container = Some("mp4".to_string());
                }
                summary
            })
            .collect();

        Ok(PlaybackPlan {
            client_session_id: dl_session_id,
            server_id: active.id.clone(),
            auth_context,
            item_id,
            series_id: clean_series_id,
            title: detail.name.clone(),
            stream_url: direct_url,
            relay_stream_url,
            play_session_id,
            media_source_id: selected.id.clone(),
            resume_position_ms: 0,
            duration_ms,
            video_badge: build_video_badge(selected),
            audio_tracks: Vec::new(),
            subtitle_tracks: Vec::new(),
            external_subtitles: ext_subs,
            preferred_audio_language: pick_preferred_audio_language(&selected.media_streams),
            preferred_subtitle_language: pick_preferred_subtitle_language(&selected.media_streams),
            remembered_selection: build_remembered_track_selection(
                &selected.id,
                item_mem.as_ref(),
                series_mem.as_ref(),
            ),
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

    /// Fetch scaled artwork bytes via `EmbyClient` with per-hop DNS Pinning, IPv4-mapped IPv6
    /// canonicalization, private/loopback SSRF blocking, and protocol-accurate width scaling
    /// (`w=` for fnOS, `width=` for Plex `/photo/:/transcode`, `maxWidth=` for Emby/Jellyfin).
    pub(crate) async fn fetch_artwork_bytes_impl(
        &self,
        raw_url: String,
        max_width: u32,
        expected_server_id: Option<String>,
    ) -> Result<Vec<u8>, CoreError> {
        let trimmed = raw_url.trim();
        if trimmed.is_empty() {
            return Err(CoreError::InvalidInput {
                detail: "图片地址为空".to_string(),
            });
        }
        let clamped = max_width.clamp(120, 1280);
        let wanted_srv = expected_server_id
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string);
        let has_explicit_srv = wanted_srv.is_some();
        let active_opt = self
            .store
            .run(move |db| {
                if let Some(sid) = wanted_srv {
                    let profile = db.get_active_profile()?;
                    let srv = db.get_server_by_id_in_profile(&profile.id, &sid)?;
                    Ok(srv.map(|s| (profile.id, s)))
                } else {
                    db.get_active_server_with_profile()
                }
            })
            .await?;

        if has_explicit_srv && active_opt.is_none() {
            return Err(CoreError::InvalidInput {
                detail: "图片所属媒体服务器已切换或不在当前空间中".to_string(),
            });
        }

        if let Some((_, active)) = active_opt {
            let api = self.api_for_server(&active)?;
            let base_url = normalize_base_url(&active.base_url)?;
            let auth_ctx = backends::build_auth_context(&api, &active, &base_url)?;
            let server_kind = ServerKind::from_storage_key(&active.server_type);

            let normalized_str = match server_kind {
                ServerKind::FnOs => fnos_build_image_url(&base_url, Some(trimmed), clamped)
                    .ok_or_else(|| CoreError::InvalidInput {
                        detail: "无效的飞牛图片地址".to_string(),
                    })?,
                ServerKind::Plex => {
                    plex_build_image_url(&base_url, Some(trimmed), &active.access_token, clamped)
                        .ok_or_else(|| CoreError::InvalidInput {
                            detail: "无效的 Plex 图片地址".to_string(),
                        })?
                }
                ServerKind::Emby | ServerKind::Jellyfin => {
                    let mut parsed =
                        if trimmed.starts_with("http://") || trimmed.starts_with("https://") {
                            url::Url::parse(trimmed).map_err(|_| CoreError::InvalidInput {
                                detail: "无效的图片链接".to_string(),
                            })?
                        } else {
                            base_url
                                .join(trimmed.trim_start_matches('/'))
                                .map_err(|_| CoreError::InvalidInput {
                                    detail: "无效的图片相对路径".to_string(),
                                })?
                        };
                    strip_same_origin_url_credentials(&base_url, &mut parsed);
                    if emby_api::is_same_origin(&base_url, &parsed) {
                        if parsed.path().contains("/sys/img/") {
                            let pairs: Vec<(String, String)> = parsed
                                .query_pairs()
                                .filter(|(k, _)| {
                                    !k.eq_ignore_ascii_case("w")
                                        && !k.eq_ignore_ascii_case("maxwidth")
                                })
                                .map(|(k, v)| (k.into_owned(), v.into_owned()))
                                .collect();
                            parsed
                                .query_pairs_mut()
                                .clear()
                                .extend_pairs(pairs)
                                .append_pair("w", &clamped.to_string());
                        } else {
                            let pairs: Vec<(String, String)> = parsed
                                .query_pairs()
                                .filter(|(k, _)| !k.eq_ignore_ascii_case("maxwidth"))
                                .map(|(k, v)| (k.into_owned(), v.into_owned()))
                                .collect();
                            parsed
                                .query_pairs_mut()
                                .clear()
                                .extend_pairs(pairs)
                                .append_pair("maxWidth", &clamped.to_string());
                        }
                    }
                    parsed.to_string()
                }
            };

            let target = url::Url::parse(&normalized_str).map_err(|_| CoreError::InvalidInput {
                detail: "图片地址解析失败".to_string(),
            })?;
            let sec_pair = auth_ctx
                .secondary_header_name
                .as_deref()
                .zip(auth_ctx.secondary_header_value.as_deref());
            let bytes = api
                .fetch_origin_safe_artwork_bytes(
                    &target,
                    &auth_ctx.origin_scheme,
                    &auth_ctx.origin_host,
                    auth_ctx.origin_port,
                    (&auth_ctx.auth_header_name, &auth_ctx.authorization_header),
                    sec_pair,
                    auth_ctx.fnos_signing_secret.as_deref(),
                )
                .await?;
            return Ok(bytes);
        }

        let parsed = url::Url::parse(trimmed).map_err(|_| CoreError::InvalidInput {
            detail: "无效的图片链接".to_string(),
        })?;
        let bytes = self
            .api
            .fetch_origin_safe_artwork_bytes(
                &parsed,
                "https",
                "__public_only__.invalid",
                443,
                ("", ""),
                None,
                None,
            )
            .await?;
        Ok(bytes)
    }
}

/// Select the media source for offline downloads:
/// 1. Explicit `requested_id` (error if absent);
/// 2. Series/item `playback_track_memory` match (`pick_remembered_media_source_dto`) so "Cache Season"
///    faithfully inherits the user's chosen 1080p/lightweight version instead of silently downloading a 4K REMUX;
/// 3. Fallback to first AVPlayer-compatible (iOS) or direct-playable non-ISO source.
pub(crate) fn pick_offline_media_source_dto<'a>(
    sources: &'a [MediaSourceDto],
    requested_id: Option<&str>,
    item_mem: Option<&emby_store::PlaybackTrackMemoryRecord>,
    series_mem: Option<&emby_store::PlaybackTrackMemoryRecord>,
    require_avplayer_compatible: bool,
) -> Result<&'a MediaSourceDto, CoreError> {
    if let Some(req_id) = requested_id {
        return sources
            .iter()
            .find(|s| s.id == req_id)
            .ok_or_else(|| CoreError::UnsupportedMedia {
                detail: format!("未找到指定的媒体版本源 '{req_id}'"),
            });
    }
    if let Some(remembered) = pick_remembered_media_source_dto(sources, item_mem, series_mem) {
        if !is_disc_image_media_source(remembered)
            && (require_avplayer_compatible || can_direct_play(remembered))
        {
            return Ok(remembered);
        }
    }
    if require_avplayer_compatible {
        Ok(sources
            .iter()
            .find(|s| {
                !is_disc_image_media_source(s)
                    && is_avplayer_native_container(s)
                    && can_direct_play(s)
            })
            .unwrap_or(&sources[0]))
    } else {
        Ok(sources
            .iter()
            .find(|s| !is_disc_image_media_source(s) && can_direct_play(s))
            .unwrap_or(&sources[0]))
    }
}
