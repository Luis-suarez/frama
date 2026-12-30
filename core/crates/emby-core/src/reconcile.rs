use std::collections::{HashMap, HashSet};

use emby_api::ticks_to_ms;
use emby_store::LocalPlaybackProgressRecord;

use crate::mappers::now_epoch_secs;
use crate::routing::{
    COMPLETED_PROGRESS_THRESHOLD_PERCENT, LOCAL_PROGRESS_FRESH_WINDOW_SECS,
    LOCAL_PROGRESS_SYNC_TOLERANCE_MS,
};
use crate::types::{EpisodeItem, HomeSection, ItemDetail, MediaCard};
use crate::EmbyCore;

impl EmbyCore {
    pub(crate) async fn cache_and_fill_card_ratings(
        &self,
        server_id: &str,
        cards: &mut [MediaCard],
        fallback_parent_ids: &HashMap<String, String>,
    ) {
        if cards.is_empty() {
            return;
        }
        let fresh: Vec<(String, f32)> = cards
            .iter()
            .filter_map(|c| {
                c.rating
                    .filter(|&r| r.is_finite() && r > 0.0)
                    .map(|r| (c.id.clone(), r))
            })
            .collect();

        let mut lookup_ids: Vec<String> = Vec::new();
        for c in cards.iter() {
            if c.rating.is_none_or(|r| !r.is_finite() || r <= 0.0) {
                lookup_ids.push(c.id.clone());
                if let Some(pid) = fallback_parent_ids.get(&c.id) {
                    lookup_ids.push(pid.clone());
                }
            }
        }
        if fresh.is_empty() && lookup_ids.is_empty() {
            return;
        }

        let srv_id = server_id.to_string();
        let now = now_epoch_secs();
        if let Ok(cached) = self
            .store
            .run(move |db| {
                if !fresh.is_empty() {
                    let _ = db.upsert_item_ratings(&srv_id, &fresh, now);
                }
                if lookup_ids.is_empty() {
                    Ok(HashMap::new())
                } else {
                    db.load_item_ratings_map(&srv_id, &lookup_ids)
                }
            })
            .await
        {
            if !cached.is_empty() {
                for c in cards.iter_mut() {
                    if c.rating.is_none_or(|r| !r.is_finite() || r <= 0.0) {
                        c.rating = cached.get(&c.id).copied().or_else(|| {
                            fallback_parent_ids
                                .get(&c.id)
                                .and_then(|pid| cached.get(pid).copied())
                        });
                    }
                }
            }
        }
    }

    async fn load_active_local_progress_state(
        &self,
        server_id: &str,
    ) -> (
        HashMap<String, LocalPlaybackProgressRecord>,
        HashSet<String>,
    ) {
        let srv_id = server_id.to_string();
        let (records, pending_list) = self
            .store
            .run(move |db| {
                let recs = db.list_local_playback_progress(&srv_id).unwrap_or_default();
                let pending = db
                    .list_pending_offline_item_ids(&srv_id)
                    .unwrap_or_default();
                Ok((recs, pending))
            })
            .await
            .unwrap_or_default();
        let map = records
            .into_iter()
            .map(|r| (r.item_id.clone(), r))
            .collect();
        let pending_ids = pending_list.into_iter().collect();
        (map, pending_ids)
    }

    async fn delete_expired_local_progress(&self, stale: Vec<(String, String)>) {
        if stale.is_empty() {
            return;
        }
        let _ = self
            .store
            .run(move |db| {
                for (srv_id, item_id) in stale {
                    let _ = db.delete_local_playback_progress(&srv_id, &item_id);
                }
                Ok(())
            })
            .await;
    }

    fn evaluate_local_override(
        local: &LocalPlaybackProgressRecord,
        has_pending_offline: bool,
        server_resume_ms: u64,
        duration_ms: Option<u64>,
        server_played: bool,
        now_secs: i64,
        stale_to_delete: &mut Vec<(String, String)>,
    ) -> Option<(u64, Option<f64>, bool)> {
        let local_ms = ticks_to_ms(local.position_ticks);
        let effective_dur_ms = duration_ms.or_else(|| local.duration_ticks.map(ticks_to_ms));
        let pct = effective_dur_ms
            .filter(|&d| d > 0)
            .map(|d| (local_ms as f64 / d as f64 * 100.0).clamp(0.0, 100.0));
        let is_completed =
            local.completed || pct.is_some_and(|p| p >= COMPLETED_PROGRESS_THRESHOLD_PERCENT);

        // Self-heal once Emby catches up (within ±2s, and never treat server=0 as caught up for local>0),
        // or explicitly reports the item/episode as played (e.g. whole-series "Mark Watched" or
        // watched on living-room TV), provided no offline report is pending.
        let server_caught_up = if is_completed {
            server_played || server_resume_ms == 0
        } else if server_played {
            true
        } else if local_ms > 0 && server_resume_ms == 0 {
            false
        } else {
            server_resume_ms.abs_diff(local_ms) <= LOCAL_PROGRESS_SYNC_TOLERANCE_MS
        };
        let is_fresh =
            now_secs.saturating_sub(local.updated_at) <= LOCAL_PROGRESS_FRESH_WINDOW_SECS;

        if !has_pending_offline && (server_caught_up || !is_fresh) {
            stale_to_delete.push((local.server_id.clone(), local.item_id.clone()));
            return None;
        }

        if is_completed {
            Some((0, None, true))
        } else {
            Some((local_ms, pct, false))
        }
    }

    pub(crate) async fn resolve_effective_resume_ms(
        &self,
        server_id: &str,
        item_id: &str,
        server_resume_ms: u64,
        duration_ms: Option<u64>,
        server_played: bool,
    ) -> u64 {
        let srv_id = server_id.to_string();
        let it_id = item_id.to_string();
        let Ok((Some(local), has_pending)) = self
            .store
            .run(move |db| {
                let local = db.get_local_playback_progress(&srv_id, &it_id)?;
                if local.is_none() {
                    return Ok((None, false));
                }
                let pending = db
                    .list_pending_offline_item_ids(&srv_id)
                    .unwrap_or_default()
                    .iter()
                    .any(|id| id == &it_id);
                Ok((local, pending))
            })
            .await
        else {
            return server_resume_ms;
        };
        let now = now_epoch_secs();
        let mut stale = Vec::new();
        let out = match Self::evaluate_local_override(
            &local,
            has_pending,
            server_resume_ms,
            duration_ms,
            server_played,
            now,
            &mut stale,
        ) {
            Some((override_ms, _, _)) => override_ms,
            None => server_resume_ms,
        };
        self.delete_expired_local_progress(stale).await;
        out
    }

    pub(crate) async fn reconcile_item_detail_with_local_progress(
        &self,
        server_id: &str,
        detail: &mut ItemDetail,
    ) {
        let srv_id = server_id.to_string();
        let det_id = detail.id.clone();
        let Ok((Some(local), has_pending)) = self
            .store
            .run(move |db| {
                let local = db.get_local_playback_progress(&srv_id, &det_id)?;
                if local.is_none() {
                    return Ok((None, false));
                }
                let pending = db
                    .list_pending_offline_item_ids(&srv_id)
                    .unwrap_or_default()
                    .iter()
                    .any(|id| id == &det_id);
                Ok((local, pending))
            })
            .await
        else {
            return;
        };
        let now = now_epoch_secs();
        let mut stale = Vec::new();
        if let Some((pos_ms, pct, completed)) = Self::evaluate_local_override(
            &local,
            has_pending,
            detail.resume_position_ms,
            detail.duration_ms,
            detail.is_played,
            now,
            &mut stale,
        ) {
            detail.resume_position_ms = pos_ms;
            detail.played_percentage = pct;
            if completed {
                detail.is_played = true;
            }
        }
        self.delete_expired_local_progress(stale).await;
    }

    pub(crate) async fn reconcile_episodes_with_local_progress(
        &self,
        server_id: &str,
        episodes: &mut [EpisodeItem],
    ) {
        let (local_map, pending_ids) = self.load_active_local_progress_state(server_id).await;
        if local_map.is_empty() {
            return;
        }
        let now = now_epoch_secs();
        let mut stale = Vec::new();
        for ep in episodes.iter_mut() {
            if let Some(local) = local_map.get(&ep.id) {
                let server_played = ep.played_percentage.is_some_and(|p| p >= 99.9);
                if let Some((pos_ms, pct, _)) = Self::evaluate_local_override(
                    local,
                    pending_ids.contains(&ep.id),
                    ep.resume_position_ms,
                    ep.duration_ms,
                    server_played,
                    now,
                    &mut stale,
                ) {
                    ep.resume_position_ms = pos_ms;
                    ep.played_percentage = pct;
                }
            }
        }
        self.delete_expired_local_progress(stale).await;
    }

    pub(crate) async fn reconcile_home_with_local_progress(
        &self,
        server_id: &str,
        resume_items: &mut Vec<MediaCard>,
        favorite_items: &mut [MediaCard],
        latest_sections: &mut [HomeSection],
    ) {
        let (local_map, pending_ids) = self.load_active_local_progress_state(server_id).await;
        if local_map.is_empty() {
            return;
        }
        let now = now_epoch_secs();
        let mut completed_ids: HashSet<String> = HashSet::new();
        let mut promoted: Vec<(i64, MediaCard)> = Vec::new();
        let mut freshest_resume: Option<(i64, String)> = None;
        let mut stale = Vec::new();

        for card in resume_items.iter_mut() {
            if let Some(local) = local_map.get(&card.id) {
                let server_played = card.played_percentage.is_some_and(|p| p >= 99.9);
                if let Some((pos_ms, pct, completed)) = Self::evaluate_local_override(
                    local,
                    pending_ids.contains(&card.id),
                    card.resume_position_ms,
                    card.duration_ms,
                    server_played,
                    now,
                    &mut stale,
                ) {
                    card.resume_position_ms = pos_ms;
                    card.played_percentage = pct;
                    if completed {
                        completed_ids.insert(card.id.clone());
                    } else if pos_ms > 0
                        && freshest_resume
                            .as_ref()
                            .is_none_or(|(ts, _)| local.updated_at > *ts)
                    {
                        freshest_resume = Some((local.updated_at, card.id.clone()));
                    }
                }
            }
        }

        for card in favorite_items.iter_mut() {
            if let Some(local) = local_map.get(&card.id) {
                let server_played = card.played_percentage.is_some_and(|p| p >= 99.9);
                if let Some((pos_ms, pct, completed)) = Self::evaluate_local_override(
                    local,
                    pending_ids.contains(&card.id),
                    card.resume_position_ms,
                    card.duration_ms,
                    server_played,
                    now,
                    &mut stale,
                ) {
                    card.resume_position_ms = pos_ms;
                    card.played_percentage = pct;
                    if !completed && pos_ms > 0 {
                        promoted.push((local.updated_at, card.clone()));
                    }
                }
            }
        }

        for section in latest_sections.iter_mut() {
            for card in section.items.iter_mut() {
                if let Some(local) = local_map.get(&card.id) {
                    let server_played = card.played_percentage.is_some_and(|p| p >= 99.9);
                    if let Some((pos_ms, pct, completed)) = Self::evaluate_local_override(
                        local,
                        pending_ids.contains(&card.id),
                        card.resume_position_ms,
                        card.duration_ms,
                        server_played,
                        now,
                        &mut stale,
                    ) {
                        card.resume_position_ms = pos_ms;
                        card.played_percentage = pct;
                        if !completed && pos_ms > 0 {
                            promoted.push((local.updated_at, card.clone()));
                        }
                    }
                }
            }
        }

        self.delete_expired_local_progress(stale).await;

        if !completed_ids.is_empty() {
            resume_items.retain(|c| !completed_ids.contains(&c.id));
        }

        // Move the freshest locally updated resume card to index 0 so users see it immediately.
        if let Some((_, freshest_id)) = freshest_resume {
            if let Some(pos) = resume_items.iter().position(|c| c.id == freshest_id) {
                if pos > 0 {
                    let card = resume_items.remove(pos);
                    resume_items.insert(0, card);
                }
            }
        }

        // Promote most recently played local item to the front of Continue Watching if found in Favorites/Latest.
        promoted.sort_by_key(|(ts, _)| *ts);
        for (_, card) in promoted {
            if !resume_items.iter().any(|c| c.id == card.id) {
                resume_items.insert(0, card);
            }
        }
    }

    pub(crate) async fn reconcile_cards_with_local_progress(
        &self,
        server_id: &str,
        cards: &mut [MediaCard],
        promote_freshest_to_front: bool,
    ) {
        if cards.is_empty() {
            return;
        }
        let (local_map, pending_ids) = self.load_active_local_progress_state(server_id).await;
        if local_map.is_empty() {
            return;
        }
        let now = now_epoch_secs();
        let mut stale = Vec::new();
        let mut updated_order: Vec<(i64, usize)> = Vec::new();
        for (idx, card) in cards.iter_mut().enumerate() {
            if let Some(local) = local_map.get(&card.id) {
                let server_played = card.played_percentage.is_some_and(|p| p >= 99.9);
                if let Some((pos_ms, pct, _)) = Self::evaluate_local_override(
                    local,
                    pending_ids.contains(&card.id),
                    card.resume_position_ms,
                    card.duration_ms,
                    server_played,
                    now,
                    &mut stale,
                ) {
                    card.resume_position_ms = pos_ms;
                    card.played_percentage = pct;
                    if promote_freshest_to_front {
                        updated_order.push((local.updated_at, idx));
                    }
                }
            }
        }
        self.delete_expired_local_progress(stale).await;
        if promote_freshest_to_front && !updated_order.is_empty() {
            updated_order.sort_by_key(|(ts, _)| std::cmp::Reverse(*ts));
            let promoted_indices: Vec<usize> = updated_order.into_iter().map(|(_, i)| i).collect();
            let mut promoted_cards = Vec::with_capacity(promoted_indices.len());
            let mut promoted_set = HashSet::with_capacity(promoted_indices.len());
            for idx in promoted_indices {
                if promoted_set.insert(idx) {
                    promoted_cards.push(cards[idx].clone());
                }
            }
            let remaining: Vec<MediaCard> = cards
                .iter()
                .enumerate()
                .filter(|(i, _)| !promoted_set.contains(i))
                .map(|(_, c)| c.clone())
                .collect();
            for (slot, card) in promoted_cards.into_iter().chain(remaining).enumerate() {
                cards[slot] = card;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn server_played_episode_is_not_rolled_back_by_uncompleted_local_progress() {
        let now = 1_700_000_100i64;
        let local = LocalPlaybackProgressRecord {
            server_id: "srv1".to_string(),
            item_id: "ep2".to_string(),
            position_ticks: 900_000 * 10_000, // 15 min
            duration_ticks: Some(2_700_000 * 10_000),
            completed: false,
            updated_at: now - 30,
            last_seq: 1,
        };
        let mut stale = Vec::new();
        let result = EmbyCore::evaluate_local_override(
            &local,
            false,
            0,
            Some(2_700_000),
            true,
            now,
            &mut stale,
        );
        assert!(result.is_none());
        assert_eq!(stale, vec![("srv1".to_string(), "ep2".to_string())]);
    }

    #[test]
    fn server_unplayed_zero_still_preserves_fresh_local_progress() {
        let now = 1_700_000_100i64;
        let local = LocalPlaybackProgressRecord {
            server_id: "srv1".to_string(),
            item_id: "ep2".to_string(),
            position_ticks: 900_000 * 10_000,
            duration_ticks: Some(2_700_000 * 10_000),
            completed: false,
            updated_at: now - 30,
            last_seq: 1,
        };
        let mut stale = Vec::new();
        let result = EmbyCore::evaluate_local_override(
            &local,
            false,
            0,
            Some(2_700_000),
            false,
            now,
            &mut stale,
        );
        assert!(result.is_some());
        assert_eq!(result.unwrap().0, 900_000);
        assert!(stale.is_empty());
    }
}
