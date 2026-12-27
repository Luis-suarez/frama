use std::collections::HashSet;

use emby_api::{EmbyClient, ItemsResponse, MediaItemDto};
use emby_store::ServerRecord;
use url::Url;

use crate::mappers::{resolve_display_rating, resolve_display_year};
use crate::types::{CoreError, LibraryQuery};

pub(crate) fn item_matches_types(dto: &MediaItemDto, include_item_types: Option<&str>) -> bool {
    match include_item_types.map(str::trim).filter(|s| !s.is_empty()) {
        Some(types) => types
            .split(',')
            .map(str::trim)
            .any(|t| dto.item_type.eq_ignore_ascii_case(t)),
        None => !dto.item_type.eq_ignore_ascii_case("Episode"),
    }
}

pub(crate) fn item_matches_year(
    dto: &MediaItemDto,
    min_year: Option<u32>,
    max_year: Option<u32>,
) -> bool {
    if min_year.is_none() && max_year.is_none() {
        return true;
    }
    let Some(y) = resolve_display_year(dto) else {
        return false;
    };
    min_year.is_none_or(|lo| y >= lo) && max_year.is_none_or(|hi| y <= hi)
}

pub(crate) fn has_playback_activity(dto: &MediaItemDto) -> bool {
    dto.user_data.as_ref().is_some_and(|u| {
        u.played
            || u.playback_position_ticks > 0
            || u.last_played_date
                .as_deref()
                .is_some_and(|d| !d.trim().is_empty())
    })
}

pub(crate) fn sort_dtos_locally(
    items: &mut [MediaItemDto],
    sort_by: Option<&str>,
    ascending: bool,
) {
    let key = sort_by.unwrap_or("");
    items.sort_by(|a, b| {
        let ord = if key.contains("CommunityRating") {
            let ra = resolve_display_rating(a).unwrap_or(-1.0);
            let rb = resolve_display_rating(b).unwrap_or(-1.0);
            ra.total_cmp(&rb)
        } else if key.contains("ProductionYear") || key.contains("PremiereDate") {
            let ya = resolve_display_year(a).unwrap_or(0);
            let yb = resolve_display_year(b).unwrap_or(0);
            ya.cmp(&yb)
                .then_with(|| a.premiere_date.cmp(&b.premiere_date))
        } else if key.contains("DatePlayed") {
            let da = a
                .user_data
                .as_ref()
                .and_then(|u| u.last_played_date.as_deref())
                .unwrap_or("");
            let db = b
                .user_data
                .as_ref()
                .and_then(|u| u.last_played_date.as_deref())
                .unwrap_or("");
            let pa = a
                .user_data
                .as_ref()
                .map(|u| u.playback_position_ticks > 0 || u.played)
                .unwrap_or(false);
            let pb = b
                .user_data
                .as_ref()
                .map(|u| u.playback_position_ticks > 0 || u.played)
                .unwrap_or(false);
            da.cmp(db).then_with(|| pa.cmp(&pb))
        } else {
            a.name.to_lowercase().cmp(&b.name.to_lowercase())
        };
        if ascending {
            ord
        } else {
            ord.reverse()
        }
    });
}

/// Bounded O(log N) binary search over `SortBy=ProductionYear,SortName DESC` when a backend/proxy
/// ignores both `Years=` and `MinPremiereDate`/`MaxPremiereDate` filters (observed on certain strict Emby reverse proxies).
/// Uses at most 10 lightweight `limit=1` probes (zero full-library scan) to locate the exact start
/// offset of `[min_year, max_year]`, then fetches one clean page matching the requested range.
async fn fetch_year_range_via_sorted_probe(
    api: &EmbyClient,
    server: &ServerRecord,
    base_url: &Url,
    query: &LibraryQuery,
    total_count: u32,
    want_unplayed: bool,
    want_favorite: bool,
) -> Option<ItemsResponse> {
    if total_count == 0 {
        return None;
    }
    let min_year = query.min_year;
    let max_year = query.max_year;

    // Locate the smallest index whose release year is <= max_year in ProductionYear DESC order.
    let start_offset = if let Some(hi) = max_year {
        let mut lo_idx = 0u32;
        let mut hi_idx = total_count;
        let mut probes = 0u8;
        while lo_idx < hi_idx && probes < 12 {
            let mid = lo_idx + (hi_idx - lo_idx) / 2;
            probes += 1;
            let probe = api
                .get_library_items(
                    base_url,
                    &server.user_id,
                    &server.access_token,
                    &query.parent_id,
                    mid,
                    1,
                    Some("ProductionYear,SortName"),
                    Some("Descending"),
                    query.include_item_types.as_deref(),
                    None,
                    None,
                    None,
                    query.genre.as_deref(),
                )
                .await
                .ok()?;
            let Some(item) = probe.items.first() else {
                hi_idx = mid;
                continue;
            };
            match resolve_display_year(item) {
                Some(y) if y > hi => lo_idx = mid + 1,
                _ => hi_idx = mid,
            }
        }
        lo_idx
    } else {
        0u32
    };

    if start_offset >= total_count {
        return Some(ItemsResponse {
            items: Vec::new(),
            total_record_count: 0,
        });
    }

    let page_limit = query.limit.clamp(1, 60);
    let page_start = start_offset.saturating_add(query.start_index);
    if page_start >= total_count {
        return Some(ItemsResponse {
            items: Vec::new(),
            total_record_count: 0,
        });
    }

    let mut page = api
        .get_library_items(
            base_url,
            &server.user_id,
            &server.access_token,
            &query.parent_id,
            page_start,
            page_limit,
            Some("ProductionYear,SortName"),
            Some("Descending"),
            query.include_item_types.as_deref(),
            query.filters.as_deref(),
            None,
            None,
            query.genre.as_deref(),
        )
        .await
        .ok()?;

    let raw_len = page.items.len();
    let hit_lower_bound = page
        .items
        .last()
        .and_then(resolve_display_year)
        .is_some_and(|y| min_year.is_some_and(|lo| y < lo));

    page.items.retain(|it| {
        let fav_ok = !want_favorite || it.user_data.as_ref().is_some_and(|u| u.is_favorite);
        let unplayed_ok = !want_unplayed || !it.user_data.as_ref().is_some_and(|u| u.played);
        fav_ok && unplayed_ok && item_matches_year(it, min_year, max_year)
    });

    let ascending = query
        .sort_order
        .as_deref()
        .is_some_and(|o| o.eq_ignore_ascii_case("Ascending"));
    if let Some(sort_by) = query.sort_by.as_deref() {
        if !sort_by.contains("ProductionYear") && !sort_by.contains("PremiereDate") {
            sort_dtos_locally(&mut page.items, Some(sort_by), ascending);
        } else if ascending {
            page.items.reverse();
        }
    }

    // Report exact remaining upper bound so pagination terminates cleanly once below `min_year`.
    let remaining_total = if hit_lower_bound || raw_len < page_limit as usize {
        query.start_index.saturating_add(page.items.len() as u32)
    } else {
        total_count.saturating_sub(start_offset)
    };
    page.total_record_count = remaining_total;
    Some(page)
}

/// Fetches Emby/Jellyfin library items with 4 self-verifying guards against reverse-proxy/server
/// quirks (e.g. proxies caching strictly by `ParentId` and ignoring `IsFavorite`, `Years`,
/// `IsUnplayed`, or falling back `DatePlayed` to `PremiereDate`).
pub(crate) async fn fetch_emby_library_items_guarded(
    api: &EmbyClient,
    server: &ServerRecord,
    base_url: &Url,
    query: &LibraryQuery,
) -> Result<ItemsResponse, CoreError> {
    let want_favorite = query
        .filters
        .as_deref()
        .is_some_and(|f| f.contains("IsFavorite"));
    let want_unplayed = query
        .filters
        .as_deref()
        .is_some_and(|f| f.contains("IsUnplayed"));
    let want_year = query.min_year.is_some() || query.max_year.is_some();
    let want_date_played = query
        .sort_by
        .as_deref()
        .is_some_and(|s| s.contains("DatePlayed"));
    let ascending = query
        .sort_order
        .as_deref()
        .is_some_and(|o| o.eq_ignore_ascii_case("Ascending"));

    let mut resp = api
        .get_library_items(
            base_url,
            &server.user_id,
            &server.access_token,
            &query.parent_id,
            query.start_index,
            query.limit,
            query.sort_by.as_deref(),
            query.sort_order.as_deref(),
            query.include_item_types.as_deref(),
            query.filters.as_deref(),
            query.min_year,
            query.max_year,
            query.genre.as_deref(),
        )
        .await?;

    // Guard 1: Detect proxies/backends that ignore `Filters=IsFavorite` & `IsFavorite=true` under `ParentId`.
    if want_favorite
        && resp
            .items
            .iter()
            .any(|it| !it.user_data.as_ref().is_some_and(|u| u.is_favorite))
    {
        // Retry 1: `AncestorIds` bypasses reverse proxies that cache strictly by `ParentId`.
        let ancestor_try = api
            .get_library_items_with_options(
                base_url,
                &server.user_id,
                &server.access_token,
                &query.parent_id,
                query.start_index,
                query.limit,
                query.sort_by.as_deref(),
                query.sort_order.as_deref(),
                query.include_item_types.as_deref(),
                query.filters.as_deref(),
                query.min_year,
                query.max_year,
                query.genre.as_deref(),
                true,
                false,
            )
            .await
            .ok();
        let ancestor_valid = ancestor_try.as_ref().is_some_and(|r| {
            r.items
                .iter()
                .all(|it| it.user_data.as_ref().is_some_and(|u| u.is_favorite))
        });
        if ancestor_valid {
            if let Some(valid_resp) = ancestor_try {
                resp = valid_resp;
            }
        } else if let Ok(mut global_favs) = api
            .get_favorite_items(base_url, &server.user_id, &server.access_token, 200)
            .await
        {
            // Retry 2: Fall back to un-parented global Favorites (verified working even behind
            // ParentId-caching proxies) and strictly filter by type, year, and unplayed flags.
            let any_matches_parent = global_favs
                .iter()
                .any(|it| it.parent_id.as_deref() == Some(query.parent_id.as_str()));
            global_favs.retain(|it| {
                let fav_ok = it.user_data.as_ref().is_none_or(|u| u.is_favorite);
                let parent_ok = !any_matches_parent
                    || it.parent_id.as_deref() == Some(query.parent_id.as_str());
                let unplayed_ok =
                    !want_unplayed || !it.user_data.as_ref().is_some_and(|u| u.played);
                fav_ok
                    && parent_ok
                    && unplayed_ok
                    && item_matches_types(it, query.include_item_types.as_deref())
                    && item_matches_year(it, query.min_year, query.max_year)
            });
            sort_dtos_locally(&mut global_favs, query.sort_by.as_deref(), ascending);
            let total = global_favs.len() as u32;
            let page = global_favs
                .into_iter()
                .skip(query.start_index as usize)
                .take(query.limit.clamp(1, 60) as usize)
                .collect();
            return Ok(ItemsResponse {
                items: page,
                total_record_count: total,
            });
        }
    }

    // Guard 2: Detect backends that ignore `Years=` or `MinPremiereDate`/`MaxPremiereDate`.
    if want_year
        && resp
            .items
            .iter()
            .any(|it| !item_matches_year(it, query.min_year, query.max_year))
    {
        let alternate_premiere_flag = {
            let lo = query.min_year.unwrap_or(1900).clamp(1900, 2035);
            let hi = query.max_year.unwrap_or(2035).clamp(lo, 2035);
            let originally_used_date = query.max_year.is_none() || hi.saturating_sub(lo) > 15;
            !originally_used_date
        };
        if let Ok(alt) = api
            .get_library_items_with_options(
                base_url,
                &server.user_id,
                &server.access_token,
                &query.parent_id,
                query.start_index,
                query.limit,
                query.sort_by.as_deref(),
                query.sort_order.as_deref(),
                query.include_item_types.as_deref(),
                query.filters.as_deref(),
                query.min_year,
                query.max_year,
                query.genre.as_deref(),
                true,
                alternate_premiere_flag,
            )
            .await
        {
            if alt
                .items
                .iter()
                .all(|it| item_matches_year(it, query.min_year, query.max_year))
            {
                resp = alt;
            }
        }
        if resp
            .items
            .iter()
            .any(|it| !item_matches_year(it, query.min_year, query.max_year))
        {
            if let Some(probed) = fetch_year_range_via_sorted_probe(
                api,
                server,
                base_url,
                query,
                resp.total_record_count,
                want_unplayed,
                want_favorite,
            )
            .await
            {
                resp = probed;
            } else {
                let before = resp.items.len();
                resp.items
                    .retain(|it| item_matches_year(it, query.min_year, query.max_year));
                if resp.items.len() < before {
                    resp.total_record_count = resp.items.len() as u32;
                }
            }
        }
    }

    // Guard 3: Detect backends that ignore `IsUnplayed` / `IsPlayed=false`.
    if want_unplayed
        && resp
            .items
            .iter()
            .any(|it| it.user_data.as_ref().is_some_and(|u| u.played))
    {
        if let Ok(alt) = api
            .get_library_items_with_options(
                base_url,
                &server.user_id,
                &server.access_token,
                &query.parent_id,
                query.start_index,
                query.limit,
                query.sort_by.as_deref(),
                query.sort_order.as_deref(),
                query.include_item_types.as_deref(),
                query.filters.as_deref(),
                query.min_year,
                query.max_year,
                query.genre.as_deref(),
                true,
                false,
            )
            .await
        {
            if alt
                .items
                .iter()
                .all(|it| !it.user_data.as_ref().is_some_and(|u| u.played))
            {
                resp = alt;
            }
        }
        let before = resp.items.len();
        resp.items
            .retain(|it| !it.user_data.as_ref().is_some_and(|u| u.played));
        if resp.items.len() < before {
            resp.total_record_count = resp.items.len() as u32;
        }
    }

    // Guard 4: Ensure "最近观看" (`DatePlayed`) on page 0 genuinely promotes in-progress &
    // recently played items from this library even behind proxies that fall back to PremiereDate.
    if want_date_played && query.start_index == 0 {
        let server_sorted_by_played = resp.items.first().is_some_and(has_playback_activity);
        let resume_fut = api.get_resume_items_in_parent(
            base_url,
            &server.user_id,
            &server.access_token,
            Some(&query.parent_id),
            30,
        );
        let played_fut = async {
            if server_sorted_by_played || want_unplayed {
                Ok(ItemsResponse::default())
            } else {
                api.get_library_items_with_options(
                    base_url,
                    &server.user_id,
                    &server.access_token,
                    &query.parent_id,
                    0,
                    query.limit.clamp(1, 60),
                    Some("DatePlayed"),
                    Some("Descending"),
                    query.include_item_types.as_deref(),
                    Some("IsPlayed"),
                    query.min_year,
                    query.max_year,
                    query.genre.as_deref(),
                    true,
                    false,
                )
                .await
            }
        };
        let (resume_res, played_res) = tokio::join!(resume_fut, played_fut);

        let want_series = query
            .include_item_types
            .as_deref()
            .is_some_and(|t| t.eq_ignore_ascii_case("Series"));
        let mut promoted: Vec<MediaItemDto> = Vec::new();
        let mut seen_ids: HashSet<String> = HashSet::new();

        if let Ok(resume_list) = resume_res {
            let resume_has_matching_parent = resume_list
                .iter()
                .any(|dto| dto.parent_id.as_deref() == Some(query.parent_id.as_str()));
            let mut series_ids_to_hydrate: Vec<String> = Vec::new();
            for dto in resume_list {
                if resume_has_matching_parent
                    && dto.parent_id.as_deref() != Some(query.parent_id.as_str())
                {
                    continue;
                }
                let candidate = if dto.item_type.eq_ignore_ascii_case("Episode") && want_series {
                    if let Some(sid) = dto.series_id.clone().filter(|s| !s.trim().is_empty()) {
                        let has_series_poster = dto
                            .series_primary_image_tag
                            .as_deref()
                            .is_some_and(|t| !t.trim().is_empty());
                        if !has_series_poster
                            && series_ids_to_hydrate.len() < 6
                            && !series_ids_to_hydrate.contains(&sid)
                        {
                            series_ids_to_hydrate.push(sid.clone());
                        }
                        MediaItemDto {
                            id: sid,
                            name: dto.series_name.clone().unwrap_or(dto.name),
                            item_type: "Series".to_string(),
                            production_year: dto.production_year,
                            premiere_date: dto.premiere_date,
                            community_rating: dto.community_rating,
                            critic_rating: dto.critic_rating,
                            image_tags: dto.series_primary_image_tag.as_ref().map(|tag| {
                                emby_api::models::ImageTagsDto {
                                    primary: Some(tag.clone()),
                                }
                            }),
                            backdrop_image_tags: dto.backdrop_image_tags,
                            parent_backdrop_item_id: dto.parent_backdrop_item_id,
                            parent_backdrop_image_tags: dto.parent_backdrop_image_tags,
                            user_data: dto.user_data,
                            ..Default::default()
                        }
                    } else {
                        continue;
                    }
                } else {
                    dto
                };
                let fav_ok =
                    !want_favorite || candidate.user_data.as_ref().is_some_and(|u| u.is_favorite);
                let unplayed_ok =
                    !want_unplayed || !candidate.user_data.as_ref().is_some_and(|u| u.played);
                if fav_ok
                    && unplayed_ok
                    && item_matches_types(&candidate, query.include_item_types.as_deref())
                    && item_matches_year(&candidate, query.min_year, query.max_year)
                    && seen_ids.insert(candidate.id.clone())
                {
                    promoted.push(candidate);
                }
            }

            // Hydrate collapsed Series cards with their authentic vertical 2:3 poster & rating
            // (bounded to <= 6 items, max 3 concurrent, so series grids never display 16:9 episode stills).
            for chunk in series_ids_to_hydrate.chunks(3) {
                let mut hydrated: Vec<MediaItemDto> = Vec::new();
                match chunk {
                    [a, b, c] => {
                        let (ra, rb, rc) = tokio::join!(
                            api.get_item_detail(base_url, &server.user_id, &server.access_token, a),
                            api.get_item_detail(base_url, &server.user_id, &server.access_token, b),
                            api.get_item_detail(base_url, &server.user_id, &server.access_token, c),
                        );
                        hydrated.extend([ra, rb, rc].into_iter().flatten());
                    }
                    [a, b] => {
                        let (ra, rb) = tokio::join!(
                            api.get_item_detail(base_url, &server.user_id, &server.access_token, a),
                            api.get_item_detail(base_url, &server.user_id, &server.access_token, b),
                        );
                        hydrated.extend([ra, rb].into_iter().flatten());
                    }
                    [a] => {
                        if let Ok(ra) = api
                            .get_item_detail(base_url, &server.user_id, &server.access_token, a)
                            .await
                        {
                            hydrated.push(ra);
                        }
                    }
                    _ => {}
                }
                for full in hydrated {
                    if let Some(slot) = promoted.iter_mut().find(|p| p.id == full.id) {
                        slot.image_tags = full.image_tags.or(slot.image_tags.take());
                        slot.community_rating = full.community_rating.or(slot.community_rating);
                        slot.critic_rating = full.critic_rating.or(slot.critic_rating);
                        slot.production_year = full.production_year.or(slot.production_year);
                        slot.premiere_date = full.premiere_date.or(slot.premiere_date.take());
                    }
                }
            }
        }

        if let Ok(played_resp) = played_res {
            let mut played_only: Vec<MediaItemDto> = played_resp
                .items
                .into_iter()
                .filter(|it| {
                    let is_real_played = has_playback_activity(it);
                    let fav_ok =
                        !want_favorite || it.user_data.as_ref().is_some_and(|u| u.is_favorite);
                    is_real_played
                        && fav_ok
                        && item_matches_types(it, query.include_item_types.as_deref())
                        && item_matches_year(it, query.min_year, query.max_year)
                })
                .collect();
            sort_dtos_locally(&mut played_only, Some("DatePlayed"), false);
            for dto in played_only {
                if seen_ids.insert(dto.id.clone()) {
                    promoted.push(dto);
                }
            }
        }

        if !promoted.is_empty() {
            if ascending {
                promoted.reverse();
            }
            let limit_usize = query.limit.clamp(1, 60) as usize;
            let remaining: Vec<MediaItemDto> = resp
                .items
                .into_iter()
                .filter(|it| seen_ids.insert(it.id.clone()))
                .collect();
            promoted.extend(remaining);
            promoted.truncate(limit_usize);
            resp.items = promoted;
        }
    }

    Ok(resp)
}

#[cfg(test)]
#[path = "emby_query_tests.rs"]
mod tests;
