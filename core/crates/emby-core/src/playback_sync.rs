use std::collections::HashMap;

use emby_api::{client::normalize_base_url, ms_to_ticks, ticks_to_ms, ApiError};
use emby_store::{LocalPlaybackProgressRecord, OfflinePlaybackEventRecord};

use crate::backends::{self, PlaybackReportRequest, RemoteProgressSnapshot, RemoteProgressState};
use crate::mappers::now_epoch_secs;
use crate::routing::COMPLETED_PROGRESS_THRESHOLD_PERCENT;
use crate::session::SessionReportDecision;
use crate::types::{
    CoreError, FlushOfflineResult, PlaybackEventInput, PlaybackEventKind, PlaybackReportResult,
};
use crate::EmbyCore;

pub(crate) const OFFLINE_REMOTE_LEAD_GUARD_MS: u64 = 15_000;

/// Compare-And-Guard check before replaying a queued offline playback event.
/// Returns `true` when remote state is demonstrably ahead (marked played while local is not
/// near-complete, or remote resume position leads local by > 15s) so stale offline events
/// never overwrite newer watch progress recorded on another device.
pub(crate) fn should_skip_stale_offline_event(
    local_position_ms: u64,
    local_duration_ms: Option<u64>,
    remote: &RemoteProgressSnapshot,
) -> bool {
    let effective_dur = remote.duration_ms.or(local_duration_ms).filter(|&d| d > 0);
    let local_near_complete = effective_dur.is_some_and(|dur| {
        (local_position_ms as f64 / dur as f64 * 100.0) >= COMPLETED_PROGRESS_THRESHOLD_PERCENT
    });
    if remote.played && !local_near_complete {
        return true;
    }
    remote.position_ms > local_position_ms.saturating_add(OFFLINE_REMOTE_LEAD_GUARD_MS)
}

impl EmbyCore {
    pub(crate) async fn report_playback_event_impl(
        &self,
        event: PlaybackEventInput,
    ) -> Result<PlaybackReportResult, CoreError> {
        if self.is_kids_readonly_borrow() {
            return Ok(PlaybackReportResult::IgnoredDuplicate);
        }
        let Some(client_session_id) = event
            .client_session_id
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
        else {
            // Never fall back to live active server when session binding is missing (P0-02).
            return Ok(PlaybackReportResult::IgnoredDuplicate);
        };
        let Some(bound_server_id) = event
            .server_id
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
        else {
            return Ok(PlaybackReportResult::IgnoredDuplicate);
        };

        let is_stopped = matches!(event.kind, PlaybackEventKind::Stopped);
        let force = !matches!(event.kind, PlaybackEventKind::Progress);

        let (seq, session_profile_id, session_server_id) =
            match self.sessions.evaluate_registered_event(
                client_session_id,
                bound_server_id,
                &event.item_id,
                &event.media_source_id,
                &event.play_session_id,
                is_stopped,
                force,
            ) {
                SessionReportDecision::Send {
                    seq,
                    profile_id,
                    server_id,
                } => (seq, profile_id, server_id),
                SessionReportDecision::Throttled => return Ok(PlaybackReportResult::Throttled),
                SessionReportDecision::IgnoredDuplicate => {
                    return Ok(PlaybackReportResult::IgnoredDuplicate)
                }
            };

        let Some(target_server) = self
            .store
            .run(move |db| db.get_server_by_id_in_profile(&session_profile_id, &session_server_id))
            .await?
        else {
            // Bound server or profile was removed while event was in flight: drop safely.
            return Ok(PlaybackReportResult::IgnoredDuplicate);
        };
        if target_server.access_token.trim().is_empty() {
            return Err(CoreError::AuthFailed {
                detail: "本地凭据密钥已重置，请重新扫码或登录该服务器".to_string(),
            });
        }
        let base_url = normalize_base_url(&target_server.base_url)?;

        let position_ticks = ms_to_ticks(event.position_ms);
        let cached_dur = self.cached_item_duration_ticks(&target_server.id, &event.item_id);
        let srv_for_prog = target_server.id.clone();
        let item_for_prog = event.item_id.clone();
        let should_upsert_local = !matches!(event.kind, PlaybackEventKind::Start);
        if should_upsert_local {
            self.invalidate_recent_item_detail(&target_server.id, &event.item_id);
        }
        let now_prog = now_epoch_secs();
        let pre_enqueue_stopped = is_stopped;
        let ms_for_prog = event.media_source_id.clone();
        let ps_for_prog = event.play_session_id.clone();
        let cs_for_prog = client_session_id.to_string();
        let paused_for_prog = event.is_paused;
        let existing_dur_ticks = self
            .store
            .run(move |db| {
                let dur = cached_dur.or_else(|| {
                    db.get_local_playback_progress(&srv_for_prog, &item_for_prog)
                        .ok()
                        .flatten()
                        .and_then(|r| r.duration_ticks)
                });
                if should_upsert_local {
                    let completed = dur.is_some_and(|d| {
                        d > 0
                            && (position_ticks as f64 / d as f64 * 100.0)
                                >= COMPLETED_PROGRESS_THRESHOLD_PERCENT
                    });
                    let _ = db.upsert_local_playback_progress(&LocalPlaybackProgressRecord {
                        server_id: srv_for_prog.clone(),
                        item_id: item_for_prog.clone(),
                        position_ticks,
                        duration_ticks: dur,
                        completed,
                        updated_at: now_prog,
                        last_seq: seq,
                    });
                }
                if pre_enqueue_stopped {
                    // Journal `Stopped` to SQLite BEFORE any network call so app-quit timeouts
                    // (e.g. macOS ⌘Q 1.4s termination budget on slow links) never lose final watch position.
                    let _ = db.enqueue_offline_playback_event(&OfflinePlaybackEventRecord {
                        id: 0,
                        server_id: srv_for_prog,
                        item_id: item_for_prog,
                        media_source_id: ms_for_prog,
                        play_session_id: ps_for_prog,
                        client_session_id: cs_for_prog,
                        event_kind: "stopped".to_string(),
                        position_ticks,
                        is_paused: paused_for_prog,
                        seq,
                        recorded_at: now_prog,
                    });
                }
                Ok(dur)
            })
            .await?;

        let report = PlaybackReportRequest {
            item_id: &event.item_id,
            media_source_id: &event.media_source_id,
            play_session_id: &event.play_session_id,
            kind: event.kind,
            position_ms: event.position_ms,
            is_paused: event.is_paused,
            duration_ms: existing_dur_ticks.map(ticks_to_ms),
        };
        let api = self.api_for_server(&target_server)?;
        let api_res =
            backends::send_playback_report(&api, &target_server, &base_url, &report).await;

        match api_res {
            Ok(()) => {
                let srv_id = target_server.id.clone();
                let item_id = event.item_id.clone();
                let ms_id = event.media_source_id.clone();
                let cs_id = client_session_id.to_string();
                let _ = self
                    .store
                    .run(move |db| {
                        db.prune_superseded_offline_events(&srv_id, &item_id, &ms_id, &cs_id, seq)
                    })
                    .await;
                Ok(PlaybackReportResult::Sent)
            }
            Err(ApiError::AuthFailed { message, .. }) => {
                Err(CoreError::AuthFailed { detail: message })
            }
            Err(_) => {
                if !pre_enqueue_stopped {
                    let store_kind = match event.kind {
                        PlaybackEventKind::Start => "start",
                        PlaybackEventKind::Stopped => "stopped",
                        _ => "progress",
                    };
                    let rec = OfflinePlaybackEventRecord {
                        id: 0,
                        server_id: target_server.id,
                        item_id: event.item_id,
                        media_source_id: event.media_source_id,
                        play_session_id: event.play_session_id,
                        client_session_id: client_session_id.to_string(),
                        event_kind: store_kind.to_string(),
                        position_ticks,
                        is_paused: event.is_paused,
                        seq,
                        recorded_at: now_epoch_secs(),
                    };
                    self.store
                        .run(move |db| db.enqueue_offline_playback_event(&rec))
                        .await?;
                }
                Ok(PlaybackReportResult::QueuedOffline)
            }
        }
    }

    /// Immediate SQLite-only journal write bypassing any slow/stalled HTTP calls:
    /// - When `event.kind == PlaybackEventKind::Stopped` (app termination `⌘Q`, window close, or
    ///   profile switch), terminates the active session and records a `"stopped"` event in <1 ms.
    /// - When `event.kind != PlaybackEventKind::Stopped` (iOS background snapshot during PiP or
    ///   background audio), flushes local progress & queues a non-terminal `"progress"` snapshot
    ///   WITHOUT terminating `client_session_id`, so returning to foreground / finishing playback
    ///   continues reporting smoothly (`[R11-CD-P1-01]`).
    pub(crate) async fn persist_stopped_playback_immediately_impl(
        &self,
        event: PlaybackEventInput,
    ) -> Result<bool, CoreError> {
        if self.is_kids_readonly_borrow() {
            return Ok(false);
        }
        let Some(client_session_id) = event
            .client_session_id
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
        else {
            return Ok(false);
        };
        let Some(bound_server_id) = event
            .server_id
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
        else {
            return Ok(false);
        };

        let is_stopped = matches!(event.kind, PlaybackEventKind::Stopped);
        let event_kind_str = match event.kind {
            PlaybackEventKind::Start => "start",
            PlaybackEventKind::Progress => "progress",
            PlaybackEventKind::Paused => "paused",
            PlaybackEventKind::Seeked => "seeked",
            PlaybackEventKind::Stopped => "stopped",
        };
        let persisted_is_paused = if is_stopped { true } else { event.is_paused };

        let (seq, session_profile_id, session_server_id) =
            match self.sessions.evaluate_registered_event(
                client_session_id,
                bound_server_id,
                &event.item_id,
                &event.media_source_id,
                &event.play_session_id,
                is_stopped,
                true,
            ) {
                SessionReportDecision::Send {
                    seq,
                    profile_id,
                    server_id,
                } => (seq, profile_id, server_id),
                SessionReportDecision::Throttled | SessionReportDecision::IgnoredDuplicate => {
                    return Ok(false);
                }
            };

        let position_ticks = ms_to_ticks(event.position_ms);
        let cached_dur = self.cached_item_duration_ticks(&session_server_id, &event.item_id);
        self.invalidate_recent_item_detail(&session_server_id, &event.item_id);
        let item_id = event.item_id;
        let media_source_id = event.media_source_id;
        let play_session_id = event.play_session_id;
        let cs_id = client_session_id.to_string();
        let event_kind_owned = event_kind_str.to_string();
        let now = now_epoch_secs();

        self.store
            .run(move |db| {
                if db
                    .get_server_by_id_in_profile(&session_profile_id, &session_server_id)?
                    .is_none()
                {
                    return Ok(false);
                }
                let dur = cached_dur.or_else(|| {
                    db.get_local_playback_progress(&session_server_id, &item_id)
                        .ok()
                        .flatten()
                        .and_then(|r| r.duration_ticks)
                });
                let completed = dur.is_some_and(|d| {
                    d > 0
                        && (position_ticks as f64 / d as f64 * 100.0)
                            >= COMPLETED_PROGRESS_THRESHOLD_PERCENT
                });
                db.upsert_local_playback_progress(&LocalPlaybackProgressRecord {
                    server_id: session_server_id.clone(),
                    item_id: item_id.clone(),
                    position_ticks,
                    duration_ticks: dur,
                    completed,
                    updated_at: now,
                    last_seq: seq,
                })?;
                db.enqueue_offline_playback_event(&OfflinePlaybackEventRecord {
                    id: 0,
                    server_id: session_server_id,
                    item_id,
                    media_source_id,
                    play_session_id,
                    client_session_id: cs_id,
                    event_kind: event_kind_owned,
                    position_ticks,
                    is_paused: persisted_is_paused,
                    seq,
                    recorded_at: now,
                })?;
                Ok(true)
            })
            .await
            .map_err(CoreError::from)
    }

    /// Persist local watch progress & offline replay queue entry for a locally cached file
    /// belonging to `server_id` in the active profile, so offline flight/train viewing seamlessly
    /// syncs back to the media server with Compare-And-Guard once connectivity returns.
    #[allow(clippy::too_many_arguments)]
    pub(crate) async fn record_offline_cached_playback_progress_impl(
        &self,
        server_id: String,
        item_id: String,
        media_source_id: String,
        position_ms: u64,
        duration_ms: Option<u64>,
        is_stopped: bool,
        client_seq: Option<u64>,
    ) -> Result<bool, CoreError> {
        if self.is_kids_readonly_borrow() {
            return Ok(false);
        }
        let clean_srv = server_id.trim().to_string();
        let clean_item = item_id.trim().to_string();
        if clean_srv.is_empty() || clean_item.is_empty() {
            return Ok(false);
        }
        let clean_ms = if media_source_id.trim().is_empty() {
            clean_item.clone()
        } else {
            media_source_id.trim().to_string()
        };
        let position_ticks = ms_to_ticks(position_ms);
        let explicit_dur_ticks = duration_ms.filter(|&d| d > 0).map(ms_to_ticks);
        if let Some(dt) = explicit_dur_ticks {
            self.remember_item_duration(&clean_srv, &clean_item, dt);
        }
        self.invalidate_recent_item_detail(&clean_srv, &clean_item);
        let event_seq = client_seq
            .filter(|&s| s > 0)
            .unwrap_or_else(|| self.sessions.allocate_monotonic_seq());
        self.sessions
            .ensure_min_next_seq(event_seq.saturating_add(1));
        let now = now_epoch_secs();
        let queued = self
            .store
            .run(move |db| {
                let profile = db.get_active_profile()?;
                let Some(srv) = db.get_server_by_id_in_profile(&profile.id, &clean_srv)? else {
                    return Ok(false);
                };
                let existing = db
                    .get_local_playback_progress(&srv.id, &clean_item)
                    .ok()
                    .flatten();
                // Reject out-of-order stale events whose generation-time `event_seq` is older than
                // an already-committed stop/progress event (`[C7-P1-05]`: NEVER inflate with `existing.last_seq + 1`!).
                if existing.as_ref().is_some_and(|r| r.last_seq > event_seq) {
                    return Ok(false);
                }
                let dur_ticks =
                    explicit_dur_ticks.or_else(|| existing.as_ref().and_then(|r| r.duration_ticks));
                let completed = dur_ticks.is_some_and(|d| {
                    d > 0
                        && (position_ticks as f64 / d as f64 * 100.0)
                            >= COMPLETED_PROGRESS_THRESHOLD_PERCENT
                });
                db.upsert_local_playback_progress(&LocalPlaybackProgressRecord {
                    server_id: srv.id.clone(),
                    item_id: clean_item.clone(),
                    position_ticks,
                    duration_ticks: dur_ticks,
                    completed,
                    updated_at: now,
                    last_seq: event_seq,
                })?;
                if is_stopped {
                    let cs_id = format!("offline-cache-{clean_item}");
                    db.enqueue_offline_playback_event(&OfflinePlaybackEventRecord {
                        id: 0,
                        server_id: srv.id.clone(),
                        item_id: clean_item.clone(),
                        media_source_id: clean_ms.clone(),
                        play_session_id: format!("offline-local-{clean_item}-{now}"),
                        client_session_id: cs_id.clone(),
                        event_kind: "stopped".to_string(),
                        position_ticks,
                        is_paused: false,
                        seq: event_seq,
                        recorded_at: now,
                    })?;
                    let _ = db.prune_superseded_offline_events(
                        &srv.id,
                        &clean_item,
                        &clean_ms,
                        &cs_id,
                        event_seq.saturating_sub(1),
                    );
                }
                Ok(true)
            })
            .await?;
        Ok(queued)
    }

    /// Replay queued offline playback reports for the active profile with Compare-And-Guard protection:
    /// - Strictly scoped to the profile active when flush starts (never reads or flushes other profiles).
    /// - Queries remote progress once per `(server_id, item_id)` before posting.
    /// - Conservatively retains queue when remote progress is Unknown (missing `user_data`) or unreachable.
    /// - Atomically drops stale events and clears local progress only when no newer local progress exists.
    pub(crate) async fn flush_offline_playback_events_impl(
        &self,
    ) -> Result<FlushOfflineResult, CoreError> {
        // Serialize concurrent flush triggers (`onNetworkBecameReachable` + `reloadLiveServersAndHome`)
        // so two callers never snapshot & double-POST the same pending SQLite events (`[C8-P1-04]`).
        let _flush_guard = self.offline_flush_lock.lock().await;

        if self.is_kids_readonly_borrow() {
            let remaining_count = self
                .store
                .run(|db| {
                    let pid = db.get_active_profile()?.id;
                    db.count_pending_playback_events_for_profile(&pid)
                })
                .await?;
            return Ok(FlushOfflineResult {
                sent_count: 0,
                dropped_count: 0,
                remaining_count,
                auth_failed: false,
            });
        }
        let (flush_profile_id, pending) = self
            .store
            .run(|db| {
                let pid = db.get_active_profile()?.id;
                let events = db.list_pending_playback_events_for_profile(&pid, 100)?;
                Ok((pid, events))
            })
            .await?;
        let mut sent_count = 0u32;
        let mut dropped_count = 0u32;
        let mut auth_failed = false;
        let mut blocked_servers: Vec<String> = Vec::new();
        let mut remote_states: HashMap<(String, String), RemoteProgressState> = HashMap::new();

        for ev in pending {
            if self.is_kids_readonly_borrow() {
                break;
            }
            if blocked_servers.iter().any(|s| s == &ev.server_id) {
                continue;
            }
            let pid_clone = flush_profile_id.clone();
            let ev_srv_id = ev.server_id.clone();
            let ev_item_id = ev.item_id.clone();
            let cached_ticks = self.cached_item_duration_ticks(&ev.server_id, &ev.item_id);
            let (server_opt, dur_ticks_opt) = self
                .store
                .run(move |db| {
                    let srv = db.get_server_by_id_in_profile(&pid_clone, &ev_srv_id)?;
                    let dur = cached_ticks.or_else(|| {
                        srv.as_ref().and_then(|s| {
                            db.get_local_playback_progress(&s.id, &ev_item_id)
                                .ok()
                                .flatten()
                                .and_then(|r| r.duration_ticks)
                        })
                    });
                    Ok((srv, dur))
                })
                .await?;
            let Some(server) = server_opt else {
                // Server no longer belongs to this profile (deleted or reassigned): skip without clobbering other profiles.
                blocked_servers.push(ev.server_id);
                continue;
            };
            if server.access_token.trim().is_empty() {
                // Keystore reset cleared token: retain offline queue until user re-authenticates.
                auth_failed = true;
                blocked_servers.push(ev.server_id);
                continue;
            }
            let Ok(base_url) = normalize_base_url(&server.base_url) else {
                let ev_id = ev.id;
                let ev_seq = ev.seq;
                if self
                    .store
                    .run(move |db| db.delete_offline_event_if_unchanged(ev_id, ev_seq))
                    .await?
                {
                    dropped_count += 1;
                }
                continue;
            };
            let ev_kind = match ev.event_kind.as_str() {
                "start" => PlaybackEventKind::Start,
                "stopped" => PlaybackEventKind::Stopped,
                _ => PlaybackEventKind::Progress,
            };
            let cached_dur_ms = dur_ticks_opt.map(ticks_to_ms);
            let local_pos_ms = ticks_to_ms(ev.position_ticks);

            let Ok(server_api) = self.api_for_server(&server) else {
                // Invalid proxy config on this server: never fall back to direct; isolate this server only.
                blocked_servers.push(ev.server_id);
                continue;
            };

            // Compare-And-Guard: fetch remote state once per (server_id, item_id) in this flush pass.
            let cache_key = (server.id.clone(), ev.item_id.clone());
            let remote_state = if let Some(&cached) = remote_states.get(&cache_key) {
                cached
            } else {
                match backends::fetch_remote_progress(&server_api, &server, &base_url, &ev.item_id)
                    .await
                {
                    Ok(state) => {
                        remote_states.insert(cache_key.clone(), state);
                        state
                    }
                    Err(ApiError::AuthFailed { .. }) => {
                        auth_failed = true;
                        blocked_servers.push(ev.server_id);
                        continue;
                    }
                    Err(ApiError::HttpStatus { status: 404, .. }) => {
                        let ev_id = ev.id;
                        let ev_seq = ev.seq;
                        if self
                            .store
                            .run(move |db| db.delete_offline_event_if_unchanged(ev_id, ev_seq))
                            .await?
                        {
                            dropped_count += 1;
                        }
                        continue;
                    }
                    Err(_) => {
                        // Conservative guard: if remote state cannot be verified, retain queue for retry.
                        blocked_servers.push(ev.server_id);
                        continue;
                    }
                }
            };

            let remote_snapshot = match remote_state {
                RemoteProgressState::Known(snap) => snap,
                RemoteProgressState::Unknown => {
                    // Remote response omitted UserData: never assume 0ms; conservatively keep queued.
                    blocked_servers.push(ev.server_id);
                    continue;
                }
            };

            if should_skip_stale_offline_event(local_pos_ms, cached_dur_ms, &remote_snapshot) {
                let ev_id = ev.id;
                let ev_seq = ev.seq;
                let srv_id = server.id.clone();
                let item_id = ev.item_id.clone();
                let rec_at = ev.recorded_at;
                if self
                    .store
                    .run(move |db| {
                        db.drop_stale_offline_event_and_maybe_clear_local(
                            ev_id, ev_seq, &srv_id, &item_id, rec_at,
                        )
                    })
                    .await?
                {
                    dropped_count += 1;
                }
                continue;
            }

            // Re-verify AFTER `fetch_remote_progress(...).await` suspense window (`[C8-P1-03, C8-P1-04]`):
            // 1) User did NOT switch into Kids read-only borrow mode while remote query was in-flight;
            // 2) Active profile is still `flush_profile_id` and `(ev.id, ev.seq)` was NOT superseded by a newer event!
            if self.is_kids_readonly_borrow() {
                break;
            }
            let check_pid = flush_profile_id.clone();
            let check_id = ev.id;
            let check_seq = ev.seq;
            let still_current = self
                .store
                .run(move |db| db.is_offline_event_still_current(&check_pid, check_id, check_seq))
                .await?;
            if !still_current {
                continue;
            }

            let report = PlaybackReportRequest {
                item_id: &ev.item_id,
                media_source_id: &ev.media_source_id,
                play_session_id: &ev.play_session_id,
                kind: ev_kind,
                position_ms: local_pos_ms,
                is_paused: ev.is_paused,
                duration_ms: cached_dur_ms.or(remote_snapshot.duration_ms),
            };
            let res =
                backends::send_playback_report(&server_api, &server, &base_url, &report).await;
            match res {
                Ok(()) => {
                    let ev_id = ev.id;
                    let ev_seq = ev.seq;
                    let _ = self
                        .store
                        .run(move |db| db.delete_offline_event_if_unchanged(ev_id, ev_seq))
                        .await;
                    if let Some(RemoteProgressState::Known(entry)) =
                        remote_states.get_mut(&cache_key)
                    {
                        entry.position_ms = entry.position_ms.max(local_pos_ms);
                    }
                    sent_count += 1;
                }
                Err(ApiError::AuthFailed { .. }) => {
                    auth_failed = true;
                    blocked_servers.push(ev.server_id);
                }
                Err(ApiError::HttpStatus { status: 404, .. }) => {
                    let ev_id = ev.id;
                    let ev_seq = ev.seq;
                    if self
                        .store
                        .run(move |db| db.delete_offline_event_if_unchanged(ev_id, ev_seq))
                        .await?
                    {
                        dropped_count += 1;
                    }
                }
                Err(_) => {
                    // Transient network / 429 / 5xx: preserve ordering for this server and retry later.
                    blocked_servers.push(ev.server_id);
                }
            }
        }

        let remaining_count = self
            .store
            .run(move |db| db.count_pending_playback_events_for_profile(&flush_profile_id))
            .await?;
        Ok(FlushOfflineResult {
            sent_count,
            dropped_count,
            remaining_count,
            auth_failed,
        })
    }
}
