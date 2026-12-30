use std::collections::HashMap;

use emby_api::{client::normalize_base_url, ms_to_ticks};
use emby_store::DEFAULT_PROFILE_ID;

use crate::backends;
use crate::mappers::{
    item_memory_scope_key, map_episode, map_item_detail, map_library_view, map_media_card,
    map_season, now_epoch_secs, pick_remembered_media_source_summary, series_memory_scope_key,
};
use crate::types::{
    CoreError, EpisodeItem, HomeData, ItemDetail, LibraryQuery, MediaCard, MediaLibraryView,
    PagedItems, ProfileLibrariesSnapshot, SeasonInfo, ServerKind, ServerLoginInput, ServerProfile,
};
use crate::EmbyCore;

impl EmbyCore {
    pub(crate) fn ensure_not_kids_readonly_borrow(&self) -> Result<(), CoreError> {
        if self.is_kids_readonly_borrow() {
            return Err(CoreError::InvalidInput {
                detail: "儿童模式下已锁定媒体服务器与配置修改".to_string(),
            });
        }
        Ok(())
    }

    pub(crate) async fn push_server_to_lan_tv_impl(
        &self,
        pair_url: String,
        input: ServerLoginInput,
    ) -> Result<(), CoreError> {
        self.ensure_not_kids_readonly_borrow()?;
        let base_url = normalize_base_url(&input.server_url)?;
        if !base_url.username().is_empty() || base_url.password().is_some() {
            return Err(CoreError::InvalidInput {
                detail: "请勿在服务器地址中拼接用户名或密码".to_string(),
            });
        }
        let clean_server_url = base_url.as_str().trim_end_matches('/').to_string();
        let clean_username = input.username.trim().to_string();
        if input.server_kind != ServerKind::Plex && clean_username.is_empty() {
            return Err(CoreError::InvalidInput {
                detail: "推送非 Plex 服务器时登录用户名不能为空".to_string(),
            });
        }
        let mut effective_password = input.password;
        if input.server_kind == ServerKind::Plex && effective_password.trim().is_empty() {
            // Seamlessly reuse the active logged-in Plex server's encrypted token inside Rust Core
            // (never exposing plaintext tokens to Kotlin UI) when pushing the same Plex server to TV.
            if let Ok(active) = self.require_active_server().await {
                let normalized_active_url = normalize_base_url(&active.base_url)
                    .map(|u| u.as_str().trim_end_matches('/').to_string())
                    .unwrap_or_else(|_| active.base_url.trim_end_matches('/').to_string());
                if ServerKind::from_storage_key(&active.server_type) == ServerKind::Plex
                    && normalized_active_url.eq_ignore_ascii_case(&clean_server_url)
                    && !active.access_token.trim().is_empty()
                {
                    effective_password = active.access_token;
                }
            }
        }
        if input.server_kind == ServerKind::Plex && effective_password.trim().is_empty() {
            return Err(CoreError::InvalidInput {
                detail: "推送 Plex 服务器至电视端时必须提供有效 Plex 访问令牌（或先在本机登录同一 Plex 服务器后直接推送）".to_string(),
            });
        }
        let clean_tv_proxy =
            crate::proxy::normalize_optional_proxy_input(input.proxy_url.as_deref())?;
        let display_name = input
            .display_name
            .as_deref()
            .map(str::trim)
            .unwrap_or_default()
            .to_string();
        let proxy_field = clean_tv_proxy.unwrap_or_default();
        let fields = [
            ("server_kind", input.server_kind.as_storage_key()),
            ("server_url", clean_server_url.as_str()),
            ("username", clean_username.as_str()),
            ("password", effective_password.as_str()),
            ("display_name", display_name.as_str()),
            ("proxy_url", proxy_field.as_str()),
        ];
        self.api.submit_lan_tv_pairing(&pair_url, &fields).await?;
        Ok(())
    }

    pub(crate) async fn add_and_login_server_impl(
        &self,
        input: ServerLoginInput,
    ) -> Result<ServerProfile, CoreError> {
        self.ensure_not_kids_readonly_borrow()?;
        let base_url = normalize_base_url(&input.server_url)?;
        let normalized_proxy =
            crate::proxy::normalize_optional_proxy_input(input.proxy_url.as_deref())?;
        let login_api = self.api.for_proxy(normalized_proxy.as_deref())?;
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
        let persisted = self
            .store
            .run(move |db| db.get_server_by_id_in_profile(&pid_for_read, &stored_id))
            .await?
            .unwrap_or(record);
        Ok(ServerProfile::from(persisted))
    }

    pub(crate) async fn get_library_views_impl(&self) -> Result<Vec<MediaLibraryView>, CoreError> {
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

    pub(crate) async fn list_profile_home_libraries_impl(
        &self,
        profile_id: String,
    ) -> Result<Option<ProfileLibrariesSnapshot>, CoreError> {
        let clean = profile_id.trim().to_string();
        if clean.is_empty() {
            return Err(CoreError::InvalidInput {
                detail: "profile_id 不能为空".to_string(),
            });
        }
        let server = self
            .store
            .run(move |db| db.get_active_server_for_profile(&clean))
            .await?;
        let Some(server) = server else {
            return Ok(None);
        };
        if server.access_token.trim().is_empty() {
            return Ok(None);
        }
        let api = self.api_for_server(&server)?;
        let server_kind = ServerKind::from_storage_key(&server.server_type);
        let base_url = normalize_base_url(&server.base_url)?;
        let items = backends::get_library_views(&api, &server, &base_url).await?;
        let libraries = items
            .into_iter()
            .map(|dto| map_library_view(server_kind, &base_url, dto))
            .collect();
        Ok(Some(ProfileLibrariesSnapshot {
            server_id: server.id,
            libraries,
        }))
    }

    pub(crate) async fn get_home_data_impl(&self) -> Result<HomeData, CoreError> {
        let active = self.require_active_server().await?;
        let api = self.api_for_server(&active)?;
        let base_url = normalize_base_url(&active.base_url)?;
        let mut bundle = backends::fetch_home_bundle(&api, &active, &base_url).await?;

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

    pub(crate) async fn get_library_items_impl(
        &self,
        query: LibraryQuery,
    ) -> Result<PagedItems, CoreError> {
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

    pub(crate) async fn get_item_detail_impl(
        &self,
        item_id: String,
    ) -> Result<ItemDetail, CoreError> {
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

    pub(crate) async fn get_seasons_impl(
        &self,
        series_id: String,
    ) -> Result<Vec<SeasonInfo>, CoreError> {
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

    pub(crate) async fn get_episodes_impl(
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

    pub(crate) async fn search_items_impl(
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

    pub(crate) async fn search_items_in_library_impl(
        &self,
        keyword: String,
        parent_id: String,
        limit: u32,
        include_item_types: Option<String>,
    ) -> Result<Vec<MediaCard>, CoreError> {
        let trimmed = keyword.trim();
        let clean_parent = parent_id.trim();
        if trimmed.is_empty() || clean_parent.is_empty() {
            return Ok(Vec::new());
        }
        let active = self.require_active_server().await?;
        let api = self.api_for_server(&active)?;
        let server_kind = ServerKind::from_storage_key(&active.server_type);
        let base_url = normalize_base_url(&active.base_url)?;
        let clamped_limit = limit.clamp(1, 40);

        let items = match server_kind {
            ServerKind::Emby | ServerKind::Jellyfin => {
                // Native server-side ParentId scoping: works on arbitrarily large libraries in 1
                // request and never leaks items outside the authorized library.
                api.search_items_in_parent(
                    &base_url,
                    &active.user_id,
                    &active.access_token,
                    trimmed,
                    clamped_limit,
                    include_item_types.as_deref(),
                    Some(clean_parent),
                )
                .await?
            }
            ServerKind::Plex | ServerKind::FnOs => {
                // Scoped fallback for backends without native ParentId search query parameter:
                // inspect bounded pages strictly inside `clean_parent` without touching other libraries.
                let lower_kw = trimmed.to_lowercase();
                let mut matched = Vec::new();
                let mut offset: u32 = 0;
                for _ in 0..4 {
                    let query = LibraryQuery {
                        parent_id: clean_parent.to_string(),
                        start_index: offset,
                        limit: 60,
                        sort_by: None,
                        sort_order: None,
                        include_item_types: include_item_types.clone(),
                        filters: None,
                        min_year: None,
                        max_year: None,
                        genre: None,
                    };
                    let resp = backends::get_library_items(&api, &active, &base_url, &query).await?;
                    let page_len = resp.items.len() as u32;
                    for dto in resp.items {
                        let name_hit = dto.name.to_lowercase().contains(&lower_kw);
                        let series_hit = dto
                            .series_name
                            .as_deref()
                            .is_some_and(|n| n.to_lowercase().contains(&lower_kw));
                        if name_hit || series_hit {
                            matched.push(dto);
                            if matched.len() >= clamped_limit as usize {
                                break;
                            }
                        }
                    }
                    offset = offset.saturating_add(page_len);
                    if page_len < 60
                        || offset >= resp.total_record_count
                        || matched.len() >= clamped_limit as usize
                    {
                        break;
                    }
                }
                matched
            }
        };

        let mut cards: Vec<MediaCard> = items
            .into_iter()
            .map(|dto| map_media_card(server_kind, &base_url, dto))
            .collect();
        self.cache_and_fill_card_ratings(&active.id, &mut cards, &HashMap::new())
            .await;
        Ok(cards)
    }

    pub(crate) async fn set_item_played_impl(
        &self,
        item_id: String,
        played: bool,
    ) -> Result<(), CoreError> {
        if self.is_kids_readonly_borrow() {
            return Ok(());
        }
        let active = self.require_active_server().await?;
        let api = self.api_for_server(&active)?;
        let base_url = normalize_base_url(&active.base_url)?;
        let cached_item_type = self
            .take_cached_item_detail(&active.id, &item_id)
            .map(|dto| dto.item_type);
        backends::set_item_played(&api, &active, &base_url, &item_id, played).await?;
        self.invalidate_recent_item_detail(&active.id, &item_id);

        let mut ids_to_clear = vec![item_id.clone()];
        let srv_check = active.id.clone();
        let item_check = item_id.clone();
        let has_other_progress = self
            .store
            .run(move |db| db.has_other_local_or_offline_progress(&srv_check, &item_check))
            .await
            .unwrap_or(false);
        // When marking a Series watched/unwatched while the server has other local progress or
        // queued offline events, cascade-clear episode progress & offline queue entries so child
        // episodes can never roll back or re-upload stale positions.
        if has_other_progress {
            let is_series = match cached_item_type.as_deref() {
                Some(t) => t.eq_ignore_ascii_case("Series"),
                None => backends::get_item_detail_dto(&api, &active, &base_url, &item_id)
                    .await
                    .is_ok_and(|dto| dto.item_type.eq_ignore_ascii_case("Series")),
            };
            if is_series {
                if let Ok(seasons) = backends::get_seasons(&api, &active, &base_url, &item_id).await
                {
                    for season in seasons {
                        if let Ok(eps) = backends::get_episodes(
                            &api,
                            &active,
                            &base_url,
                            &item_id,
                            &season.id,
                        )
                        .await
                        {
                            for ep in eps {
                                self.invalidate_recent_item_detail(&active.id, &ep.id);
                                ids_to_clear.push(ep.id);
                            }
                        }
                    }
                }
            }
        }
        let srv_id = active.id.clone();
        let _ = self
            .store
            .run(move |db| db.clear_item_progress_and_offline_events(&srv_id, &ids_to_clear))
            .await;
        Ok(())
    }

    pub(crate) async fn set_item_favorite_impl(
        &self,
        item_id: String,
        favorite: bool,
    ) -> Result<(), CoreError> {
        if self.is_kids_readonly_borrow() {
            return Ok(());
        }
        let active = self.require_active_server().await?;
        let api = self.api_for_server(&active)?;
        let base_url = normalize_base_url(&active.base_url)?;
        backends::set_item_favorite(&api, &active, &base_url, &item_id, favorite).await?;
        self.invalidate_recent_item_detail(&active.id, &item_id);
        Ok(())
    }

    pub(crate) async fn get_person_items_impl(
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
}
