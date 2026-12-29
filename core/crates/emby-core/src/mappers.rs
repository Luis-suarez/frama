use std::time::{SystemTime, UNIX_EPOCH};

use emby_api::{
    build_backdrop_image_url, build_primary_image_url, is_disc_image_media_source,
    is_hls_stream_url, ticks_to_ms, MediaItemDto, MediaSourceDto, MediaStreamDto, PersonDto,
    UserDataDto,
};
use emby_store::PlaybackTrackMemoryRecord;
use url::Url;

use crate::types::{
    EpisodeItem, ItemDetail, MediaCard, MediaLibraryView, MediaSourceSummary, PersonCredit,
    PlaybackEventKind, RememberedTrackSelection, SeasonInfo, ServerKind, StreamTrackMetadata,
};

pub(crate) fn pick_next_season_id(
    seasons: &[MediaItemDto],
    current_season_id: &str,
) -> Option<String> {
    let cur_idx = seasons.iter().position(|s| s.id == current_season_id)?;
    let cur_num = seasons[cur_idx].index_number;

    // Prefer strictly ascending positive season numbers (skips Season 0 specials unless already in Season 0).
    if let Some(num) = cur_num {
        if let Some(next) = seasons
            .iter()
            .filter(|s| s.id != current_season_id)
            .filter_map(|s| s.index_number.map(|n| (n, s)))
            .filter(|(n, _)| *n > num && (*n > 0 || num == 0))
            .min_by_key(|(n, _)| *n)
            .map(|(_, s)| s.id.clone())
        {
            return Some(next);
        }
    }

    seasons
        .get(cur_idx + 1)
        .filter(|s| s.index_number != Some(0))
        .map(|s| s.id.clone())
}

pub(crate) fn item_memory_scope_key(item_id: &str) -> String {
    format!("item:{}", item_id.trim())
}

pub(crate) fn series_memory_scope_key(series_id: &str) -> String {
    format!("series:{}", series_id.trim())
}

pub(crate) fn normalize_opt_string(raw: Option<&str>) -> Option<String> {
    raw.map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
}

pub(crate) fn extract_source_signature_tokens(
    name: Option<&str>,
    badge: Option<&str>,
) -> Vec<String> {
    let combined =
        format!("{} {}", name.unwrap_or_default(), badge.unwrap_or_default()).to_ascii_lowercase();
    let mut tokens = Vec::new();
    for raw in combined.split(|c: char| !c.is_ascii_alphanumeric() && c != '+') {
        let tok = raw.trim();
        if tok.is_empty() {
            continue;
        }
        let canonical = match tok {
            "2160p" | "4k" | "uhd" => Some("4k"),
            "1080p" | "fhd" => Some("1080p"),
            "720p" | "hd" => Some("720p"),
            "remux" => Some("remux"),
            "bluray" | "bdrip" | "bdremux" => Some("bluray"),
            "webdl" | "webrip" | "web" => Some("web"),
            "dv" | "dovi" | "dolbyvision" => Some("dv"),
            "hdr10+" | "hdr10plus" => Some("hdr10+"),
            "hdr10" | "hdr" => Some("hdr"),
            "sdr" => Some("sdr"),
            "hevc" | "x265" | "h265" => Some("hevc"),
            "avc" | "x264" | "h264" => Some("avc"),
            "av1" => Some("av1"),
            "atmos" | "truehd" => Some("atmos"),
            "dts" | "dtshd" => Some("dts"),
            _ if tok.len() >= 3 => Some(tok),
            _ => None,
        };
        if let Some(c) = canonical {
            if !tokens.iter().any(|existing| existing == c) {
                tokens.push(c.to_string());
            }
        }
    }
    tokens
}

pub(crate) fn score_media_source_hint(
    candidate_name: Option<&str>,
    candidate_badge: Option<&str>,
    target_name: Option<&str>,
    target_badge: Option<&str>,
) -> u32 {
    let mut score = 0u32;
    let c_name = candidate_name.map(str::trim).filter(|s| !s.is_empty());
    let t_name = target_name.map(str::trim).filter(|s| !s.is_empty());
    if let (Some(cn), Some(tn)) = (c_name, t_name) {
        if cn.eq_ignore_ascii_case(tn) {
            score += 120;
        }
    }
    let c_badge = candidate_badge.map(str::trim).filter(|s| !s.is_empty());
    let t_badge = target_badge.map(str::trim).filter(|s| !s.is_empty());
    if let (Some(cb), Some(tb)) = (c_badge, t_badge) {
        if cb.eq_ignore_ascii_case(tb) {
            score += 60;
        } else {
            let c_res = cb.split('·').next().map(str::trim).unwrap_or("");
            let t_res = tb.split('·').next().map(str::trim).unwrap_or("");
            if !c_res.is_empty() && c_res.eq_ignore_ascii_case(t_res) {
                score += 25;
            }
        }
    }
    let target_tokens = extract_source_signature_tokens(t_name, t_badge);
    if !target_tokens.is_empty() {
        let candidate_tokens = extract_source_signature_tokens(c_name, c_badge);
        let overlap = target_tokens
            .iter()
            .filter(|t| candidate_tokens.contains(*t))
            .count() as u32;
        score += overlap * 15;
    }
    score
}

pub(crate) fn pick_remembered_media_source_dto<'a>(
    sources: &'a [MediaSourceDto],
    item_mem: Option<&PlaybackTrackMemoryRecord>,
    series_mem: Option<&PlaybackTrackMemoryRecord>,
) -> Option<&'a MediaSourceDto> {
    if let Some(id) = item_mem.and_then(|m| m.media_source_id.as_deref()) {
        if let Some(exact) = sources.iter().find(|s| s.id == id && can_play_source(s)) {
            return Some(exact);
        }
    }
    let hint = [item_mem, series_mem]
        .into_iter()
        .flatten()
        .find(|m| m.media_source_name.is_some() || m.media_source_badge.is_some())?;
    sources
        .iter()
        .filter(|s| can_play_source(s))
        .filter_map(|s| {
            let badge = build_video_badge(s);
            let sc = score_media_source_hint(
                s.name.as_deref(),
                badge.as_deref(),
                hint.media_source_name.as_deref(),
                hint.media_source_badge.as_deref(),
            );
            (sc > 0).then_some((sc, s))
        })
        .max_by_key(|(sc, _)| *sc)
        .map(|(_, s)| s)
}

pub(crate) fn pick_remembered_media_source_summary<'a>(
    sources: &'a [MediaSourceSummary],
    item_mem: Option<&PlaybackTrackMemoryRecord>,
    series_mem: Option<&PlaybackTrackMemoryRecord>,
) -> Option<&'a MediaSourceSummary> {
    if let Some(id) = item_mem.and_then(|m| m.media_source_id.as_deref()) {
        if let Some(exact) = sources
            .iter()
            .find(|s| s.id == id && (s.supports_direct_play || s.supports_direct_stream))
        {
            return Some(exact);
        }
    }
    let hint = [item_mem, series_mem]
        .into_iter()
        .flatten()
        .find(|m| m.media_source_name.is_some() || m.media_source_badge.is_some())?;
    sources
        .iter()
        .filter(|s| s.supports_direct_play || s.supports_direct_stream)
        .filter_map(|s| {
            let sc = score_media_source_hint(
                Some(s.name.as_str()),
                s.video_badge.as_deref(),
                hint.media_source_name.as_deref(),
                hint.media_source_badge.as_deref(),
            );
            (sc > 0).then_some((sc, s))
        })
        .max_by_key(|(sc, _)| *sc)
        .map(|(_, s)| s)
}

fn has_audio_memory(rec: &PlaybackTrackMemoryRecord) -> bool {
    rec.audio_language.is_some()
        || rec.audio_label.is_some()
        || rec.audio_codec.is_some()
        || rec.audio_track_index.is_some()
}

fn has_subtitle_memory(rec: &PlaybackTrackMemoryRecord) -> bool {
    rec.subtitle_mode.is_some()
}

fn pick_freshest_memory<'a>(
    item_mem: Option<&'a PlaybackTrackMemoryRecord>,
    series_mem: Option<&'a PlaybackTrackMemoryRecord>,
    predicate: impl Fn(&PlaybackTrackMemoryRecord) -> bool,
    same_preference: impl Fn(&PlaybackTrackMemoryRecord, &PlaybackTrackMemoryRecord) -> bool,
) -> Option<(&'a PlaybackTrackMemoryRecord, bool)> {
    let item = item_mem.filter(|r| predicate(r));
    let series = series_mem.filter(|r| predicate(r));
    match (item, series) {
        (Some(i), Some(s)) => {
            if i.updated_at >= s.updated_at || same_preference(i, s) {
                Some((i, true))
            } else {
                Some((s, false))
            }
        }
        (Some(i), None) => Some((i, true)),
        (None, Some(s)) => Some((s, false)),
        (None, None) => None,
    }
}

pub(crate) fn build_remembered_track_selection(
    selected_source_id: &str,
    item_mem: Option<&PlaybackTrackMemoryRecord>,
    series_mem: Option<&PlaybackTrackMemoryRecord>,
) -> Option<RememberedTrackSelection> {
    let exact_source_match = item_mem
        .and_then(|m| m.media_source_id.as_deref())
        .is_some_and(|id| id == selected_source_id);

    let audio_src = pick_freshest_memory(item_mem, series_mem, has_audio_memory, |i, s| {
        i.audio_language == s.audio_language && i.audio_label == s.audio_label
    });
    let sub_src = pick_freshest_memory(item_mem, series_mem, has_subtitle_memory, |i, s| {
        i.subtitle_mode == s.subtitle_mode
            && i.subtitle_language == s.subtitle_language
            && i.subtitle_label == s.subtitle_label
    });
    if audio_src.is_none() && sub_src.is_none() {
        return None;
    }

    let (audio_language, audio_label, audio_codec, audio_track_index) = match audio_src {
        Some((rec, from_item)) => (
            rec.audio_language.clone(),
            rec.audio_label.clone(),
            rec.audio_codec.clone(),
            if from_item && exact_source_match {
                rec.audio_track_index
            } else {
                None
            },
        ),
        None => (None, None, None, None),
    };

    let (
        subtitle_mode,
        subtitle_language,
        subtitle_label,
        subtitle_codec,
        subtitle_track_index,
        subtitle_external_id,
    ) = match sub_src {
        Some((rec, from_item)) => (
            rec.subtitle_mode.clone(),
            rec.subtitle_language.clone(),
            rec.subtitle_label.clone(),
            rec.subtitle_codec.clone(),
            if from_item && exact_source_match {
                rec.subtitle_track_index
            } else {
                None
            },
            if from_item && exact_source_match {
                rec.subtitle_external_id.clone()
            } else {
                None
            },
        ),
        None => (None, None, None, None, None, None),
    };

    Some(RememberedTrackSelection {
        exact_source_match,
        audio_language,
        audio_label,
        audio_codec,
        audio_track_index,
        subtitle_mode,
        subtitle_language,
        subtitle_label,
        subtitle_codec,
        subtitle_track_index,
        subtitle_external_id,
    })
}

pub(crate) fn has_transcode_stream(source: &MediaSourceDto) -> bool {
    source
        .transcoding_url
        .as_deref()
        .is_some_and(|u| !u.trim().is_empty())
        || source
            .direct_stream_url
            .as_deref()
            .is_some_and(is_hls_stream_url)
}

pub(crate) fn can_direct_play(source: &MediaSourceDto) -> bool {
    if is_disc_image_media_source(source) {
        return false;
    }
    source.supports_direct_play
        || source.supports_direct_stream
        || source
            .direct_stream_url
            .as_deref()
            .is_some_and(|u| !u.trim().is_empty())
}

pub(crate) fn can_play_source(source: &MediaSourceDto) -> bool {
    if is_disc_image_media_source(source) {
        has_transcode_stream(source)
    } else {
        can_direct_play(source) || has_transcode_stream(source)
    }
}

pub(crate) fn playback_event_name(kind: PlaybackEventKind) -> Option<&'static str> {
    match kind {
        PlaybackEventKind::Paused => Some("Pause"),
        PlaybackEventKind::Seeked => Some("TimeUpdate"),
        PlaybackEventKind::Progress => Some("TimeUpdate"),
        PlaybackEventKind::Start | PlaybackEventKind::Stopped => None,
    }
}

pub(crate) fn build_video_badge(source: &MediaSourceDto) -> Option<String> {
    let video = source
        .media_streams
        .iter()
        .find(|s| s.stream_type.eq_ignore_ascii_case("Video"));
    let mut parts = Vec::new();
    if let Some(v) = video {
        let h = v.height.unwrap_or(0);
        let w = v.width.unwrap_or(0);
        if h > 0 || w > 0 {
            let res = if h >= 2100 || w >= 3800 {
                "4K"
            } else if h >= 1000 || w >= 1900 {
                "1080p"
            } else if h >= 700 || w >= 1200 {
                "720p"
            } else {
                "SD"
            };
            parts.push(res.to_string());
        }
        if let Some(range) = v
            .video_range
            .as_deref()
            .map(str::trim)
            .filter(|r| !r.is_empty() && !r.eq_ignore_ascii_case("SDR"))
        {
            parts.push(range.to_uppercase());
        }
        if let Some(codec) = v.codec.as_deref().map(str::trim).filter(|c| !c.is_empty()) {
            parts.push(codec.to_uppercase());
        }
    }
    if let Some(bitrate) = source.bitrate.filter(|&b| b > 0) {
        parts.push(format!("{:.1} Mbps", bitrate as f64 / 1_000_000.0));
    }
    if parts.is_empty() {
        None
    } else {
        Some(parts.join(" · "))
    }
}

pub(crate) fn format_stream_label(s: &MediaStreamDto) -> String {
    if let Some(dt) = s
        .display_title
        .as_deref()
        .map(str::trim)
        .filter(|v| !v.is_empty())
    {
        return dt.to_string();
    }
    let mut parts = Vec::new();
    if let Some(title) = s.title.as_deref().map(str::trim).filter(|v| !v.is_empty()) {
        parts.push(title.to_string());
    }
    if let Some(lang) = s
        .language
        .as_deref()
        .map(str::trim)
        .filter(|v| !v.is_empty())
    {
        parts.push(lang.to_uppercase());
    }
    if let Some(codec) = s.codec.as_deref().map(str::trim).filter(|c| !c.is_empty()) {
        parts.push(codec.to_uppercase());
    }
    if let Some(ch) = s.channels.filter(|&c| c > 0) {
        parts.push(format!("{ch}ch"));
    }
    if parts.is_empty() {
        format!("Track #{}", s.index)
    } else {
        parts.join(" · ")
    }
}

pub(crate) fn map_stream_track(s: &MediaStreamDto) -> StreamTrackMetadata {
    StreamTrackMetadata {
        emby_index: s.index,
        stream_type: s.stream_type.clone(),
        label: format_stream_label(s),
        language: s.language.clone(),
        codec: s.codec.clone(),
        channels: s.channels,
        is_default: s.is_default,
        is_forced: s.is_forced,
        is_external: s.is_external,
    }
}

pub(crate) fn extract_video_codec(source: &MediaSourceDto) -> Option<String> {
    source
        .media_streams
        .iter()
        .find(|s| s.stream_type.eq_ignore_ascii_case("Video"))
        .and_then(|v| v.codec.as_deref())
        .map(str::trim)
        .filter(|c| !c.is_empty())
        .map(|c| c.to_ascii_uppercase())
}

pub(crate) fn build_audio_summary(source: &MediaSourceDto) -> Option<String> {
    let audio = source
        .media_streams
        .iter()
        .filter(|s| s.stream_type.eq_ignore_ascii_case("Audio"))
        .find(|s| s.is_default)
        .or_else(|| {
            source
                .media_streams
                .iter()
                .find(|s| s.stream_type.eq_ignore_ascii_case("Audio"))
        })?;
    let mut parts = Vec::new();
    if let Some(codec) = audio
        .codec
        .as_deref()
        .map(str::trim)
        .filter(|c| !c.is_empty())
    {
        parts.push(codec.to_ascii_uppercase());
    }
    if let Some(ch) = audio.channels.filter(|&c| c > 0) {
        let layout = match ch {
            8 => "7.1".to_string(),
            6 => "5.1".to_string(),
            2 => "2.0".to_string(),
            1 => "1.0".to_string(),
            other => format!("{other}ch"),
        };
        parts.push(layout);
    }
    let title_blob = format!(
        "{} {}",
        audio.display_title.as_deref().unwrap_or(""),
        audio.title.as_deref().unwrap_or("")
    )
    .to_ascii_lowercase();
    if title_blob.contains("atmos") && !parts.iter().any(|p| p.eq_ignore_ascii_case("ATMOS")) {
        parts.push("Atmos".to_string());
    }
    if parts.is_empty() {
        audio
            .display_title
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string)
    } else {
        Some(parts.join(" "))
    }
}

pub(crate) fn is_avplayer_native_container(source: &MediaSourceDto) -> bool {
    if is_disc_image_media_source(source) {
        return false;
    }
    if source
        .direct_stream_url
        .as_deref()
        .is_some_and(is_hls_stream_url)
    {
        return true;
    }
    if let Some(container) = source
        .container
        .as_deref()
        .map(str::trim)
        .filter(|c| !c.is_empty())
    {
        for token in container.split(',').map(|t| t.trim().to_ascii_lowercase()) {
            if matches!(
                token.as_str(),
                "mp4"
                    | "m4v"
                    | "mov"
                    | "qt"
                    | "ts"
                    | "mpegts"
                    | "m2ts"
                    | "hls"
                    | "m3u8"
                    | "mp3"
                    | "m4a"
                    | "aac"
                    | "flac"
                    | "wav"
                    | "alac"
            ) {
                return true;
            }
        }
        return false;
    }
    for candidate in [
        source.path.as_deref(),
        source.name.as_deref(),
        source.direct_stream_url.as_deref(),
    ]
    .into_iter()
    .flatten()
    {
        let clean = candidate
            .trim()
            .split(['?', '#'])
            .next()
            .unwrap_or("")
            .to_ascii_lowercase();
        if clean.ends_with(".mkv")
            || clean.ends_with(".webm")
            || clean.ends_with(".avi")
            || clean.ends_with(".wmv")
            || clean.ends_with(".flv")
            || clean.ends_with(".rmvb")
            || clean.ends_with(".iso")
        {
            return false;
        }
    }
    true
}

pub(crate) fn map_media_source_summary(source: &MediaSourceDto) -> MediaSourceSummary {
    let playable_direct = can_direct_play(source);
    let playable_stream = source.supports_direct_stream || has_transcode_stream(source);
    MediaSourceSummary {
        id: source.id.clone(),
        name: source
            .name
            .clone()
            .filter(|n| !n.trim().is_empty())
            .unwrap_or_else(|| source.id.clone()),
        container: source.container.clone(),
        size_bytes: source.size,
        bitrate: source.bitrate,
        video_badge: build_video_badge(source),
        video_codec: extract_video_codec(source),
        audio_summary: build_audio_summary(source),
        supports_direct_play: playable_direct,
        supports_direct_stream: playable_stream,
    }
}

fn resolve_dto_primary_image_url(
    server_kind: ServerKind,
    base_url: &Url,
    item_id: &str,
    tag: Option<&str>,
    fallback_series_id: Option<&str>,
    fallback_series_tag: Option<&str>,
    max_width: u32,
) -> Option<String> {
    if let Some(t) = tag.map(str::trim).filter(|s| !s.is_empty()) {
        if t.starts_with("http://") || t.starts_with("https://") {
            return Some(t.to_string());
        }
    }
    if matches!(server_kind, ServerKind::FnOs | ServerKind::Plex) {
        // Non-Emby backends always pre-resolve full image URLs; never synthesize 404 Emby image paths.
        return None;
    }
    if tag.map(str::trim).is_some_and(|s| !s.is_empty()) {
        return build_primary_image_url(base_url, item_id, tag, max_width);
    }
    if let (Some(sid), Some(stag)) = (
        fallback_series_id.map(str::trim).filter(|s| !s.is_empty()),
        fallback_series_tag.map(str::trim).filter(|s| !s.is_empty()),
    ) {
        return build_primary_image_url(base_url, sid, Some(stag), max_width);
    }
    build_primary_image_url(base_url, item_id, None, max_width)
}

fn resolve_dto_backdrop_image_url(
    server_kind: ServerKind,
    base_url: &Url,
    dto: &MediaItemDto,
    max_width: u32,
) -> Option<String> {
    let tag = dto
        .backdrop_image_tags
        .as_ref()
        .and_then(|tags| tags.first())
        .map(String::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty());
    if let Some(t) = tag {
        if t.starts_with("http://") || t.starts_with("https://") {
            return Some(t.to_string());
        }
        if matches!(server_kind, ServerKind::Emby | ServerKind::Jellyfin) {
            return build_backdrop_image_url(base_url, &dto.id, Some(t), max_width);
        }
        return None;
    }
    if matches!(server_kind, ServerKind::FnOs | ServerKind::Plex) {
        return None;
    }
    // For Emby/Jellyfin episodes & items without own backdrop, fall back to ParentBackdropItemId when present;
    // otherwise return None so UI falls back cleanly to poster_url instead of requesting a 404 backdrop URL.
    let parent_id = dto
        .parent_backdrop_item_id
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty());
    let parent_tag = dto
        .parent_backdrop_image_tags
        .as_ref()
        .and_then(|tags| tags.first())
        .map(String::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty());
    if let (Some(pid), Some(ptag)) = (parent_id, parent_tag) {
        return build_backdrop_image_url(base_url, pid, Some(ptag), max_width);
    }
    None
}

pub(crate) fn map_library_view(
    server_kind: ServerKind,
    base_url: &Url,
    dto: MediaItemDto,
) -> MediaLibraryView {
    let tag = dto.image_tags.as_ref().and_then(|t| t.primary.as_deref());
    MediaLibraryView {
        poster_url: resolve_dto_primary_image_url(
            server_kind,
            base_url,
            &dto.id,
            tag,
            None,
            None,
            360,
        ),
        id: dto.id,
        name: dto.name,
        collection_type: dto.collection_type,
    }
}

pub(crate) fn resolve_display_rating(dto: &MediaItemDto) -> Option<f32> {
    dto.community_rating
        .filter(|&r| r.is_finite() && r > 0.0)
        .or_else(|| {
            dto.critic_rating
                .filter(|&r| r.is_finite() && r > 0.0)
                .map(|r| if r > 10.0 { r / 10.0 } else { r })
        })
}

pub(crate) fn resolve_display_year(dto: &MediaItemDto) -> Option<u32> {
    dto.production_year.filter(|&y| y > 0).or_else(|| {
        dto.premiere_date
            .as_deref()
            .and_then(|raw| raw.trim().get(..4))
            .and_then(|prefix| prefix.parse::<u32>().ok())
            .filter(|&y| (1888..=2100).contains(&y))
    })
}

/// Normalize `played_percentage` against the authoritative `user_data.played` flag so that:
/// - manually marked-as-watched items (`played == true`, `played_percentage == Some(0.0)` or `None`)
///   consistently report `Some(100.0)` across cards, details, and episodes;
/// - explicitly unwatched items (`played == false`) never display a stale `>= 95%` watched badge
///   even if a media server leaves behind a stale `played_percentage == 100.0`.
pub(crate) fn resolve_normalized_played_percentage(user_data: Option<&UserDataDto>) -> Option<f64> {
    let ud = user_data?;
    if ud.played {
        return Some(100.0);
    }
    if ud.playback_position_ticks == 0 {
        return None;
    }
    ud.played_percentage
        .filter(|&p| p > 0.0)
        .map(|p| p.min(94.9))
}

pub(crate) fn map_media_card(
    server_kind: ServerKind,
    base_url: &Url,
    dto: MediaItemDto,
) -> MediaCard {
    let primary_tag = dto.image_tags.as_ref().and_then(|t| t.primary.as_deref());
    let poster_url = resolve_dto_primary_image_url(
        server_kind,
        base_url,
        &dto.id,
        primary_tag,
        dto.series_id.as_deref(),
        dto.series_primary_image_tag.as_deref(),
        360,
    );
    let backdrop_url = resolve_dto_backdrop_image_url(server_kind, base_url, &dto, 1280);
    let played_percentage = resolve_normalized_played_percentage(dto.user_data.as_ref());
    let resume_position_ms = dto
        .user_data
        .as_ref()
        .map(|u| ticks_to_ms(u.playback_position_ticks))
        .unwrap_or(0);
    let duration_ms = dto.run_time_ticks.filter(|&t| t > 0).map(ticks_to_ms);
    let year = resolve_display_year(&dto);
    let rating = resolve_display_rating(&dto);
    let is_episode = dto.item_type.eq_ignore_ascii_case("Episode");
    let series_id = dto
        .series_id
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string);
    let season_number = if is_episode {
        dto.parent_index_number.filter(|&n| n > 0)
    } else {
        None
    };
    let episode_number = if is_episode {
        dto.index_number.filter(|&n| n > 0)
    } else {
        None
    };
    let video_badge = dto.media_sources.first().and_then(build_video_badge);

    MediaCard {
        poster_url,
        backdrop_url,
        id: dto.id,
        title: dto.name,
        subtitle: dto.series_name,
        item_type: dto.item_type,
        year,
        rating,
        played_percentage,
        resume_position_ms,
        duration_ms,
        official_rating: dto
            .official_rating
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty()),
        genres: dto.genres,
        series_id,
        season_number,
        episode_number,
        video_badge,
    }
}

fn map_person_credit(
    server_kind: ServerKind,
    base_url: &Url,
    dto: PersonDto,
) -> Option<PersonCredit> {
    if dto.id.trim().is_empty() || dto.name.trim().is_empty() {
        return None;
    }
    let image_url = dto
        .primary_image_tag
        .as_deref()
        .filter(|t| !t.is_empty())
        .and_then(|tag| {
            resolve_dto_primary_image_url(
                server_kind,
                base_url,
                &dto.id,
                Some(tag),
                None,
                None,
                240,
            )
        });
    Some(PersonCredit {
        id: dto.id,
        name: dto.name,
        role: dto.role,
        person_type: dto.person_type,
        image_url,
    })
}

pub(crate) fn map_item_detail(
    server_kind: ServerKind,
    base_url: &Url,
    dto: MediaItemDto,
) -> ItemDetail {
    let primary_tag = dto.image_tags.as_ref().and_then(|t| t.primary.as_deref());
    let poster_url = resolve_dto_primary_image_url(
        server_kind,
        base_url,
        &dto.id,
        primary_tag,
        dto.series_id.as_deref(),
        dto.series_primary_image_tag.as_deref(),
        360,
    );
    let backdrop_url = resolve_dto_backdrop_image_url(server_kind, base_url, &dto, 1280);
    let resume_position_ms = dto
        .user_data
        .as_ref()
        .map(|u| ticks_to_ms(u.playback_position_ticks))
        .unwrap_or(0);
    let played_percentage = resolve_normalized_played_percentage(dto.user_data.as_ref());
    let is_played = dto.user_data.as_ref().map(|u| u.played).unwrap_or(false);
    let is_favorite = dto
        .user_data
        .as_ref()
        .map(|u| u.is_favorite)
        .unwrap_or(false);
    let duration_ms = dto.run_time_ticks.filter(|&t| t > 0).map(ticks_to_ms);
    let media_sources = dto
        .media_sources
        .iter()
        .map(map_media_source_summary)
        .collect();
    let year = resolve_display_year(&dto);
    let rating = resolve_display_rating(&dto);
    let people: Vec<PersonCredit> = dto
        .people
        .into_iter()
        .filter_map(|p| map_person_credit(server_kind, base_url, p))
        .take(12)
        .collect();

    ItemDetail {
        poster_url,
        backdrop_url,
        id: dto.id,
        title: dto.name,
        item_type: dto.item_type,
        overview: dto.overview,
        year,
        rating,
        official_rating: dto
            .official_rating
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty()),
        genres: dto.genres,
        duration_ms,
        resume_position_ms,
        played_percentage,
        is_played,
        is_favorite,
        series_id: dto.series_id,
        season_id: dto.season_id,
        media_sources,
        preferred_media_source_id: None,
        people,
    }
}

pub(crate) fn map_season(server_kind: ServerKind, base_url: &Url, dto: MediaItemDto) -> SeasonInfo {
    let tag = dto.image_tags.as_ref().and_then(|t| t.primary.as_deref());
    SeasonInfo {
        poster_url: resolve_dto_primary_image_url(
            server_kind,
            base_url,
            &dto.id,
            tag,
            None,
            None,
            360,
        ),
        id: dto.id,
        title: dto.name,
        season_number: dto.index_number,
    }
}

pub(crate) fn map_episode(
    server_kind: ServerKind,
    base_url: &Url,
    dto: MediaItemDto,
) -> EpisodeItem {
    let tag = dto.image_tags.as_ref().and_then(|t| t.primary.as_deref());
    let resume_position_ms = dto
        .user_data
        .as_ref()
        .map(|u| ticks_to_ms(u.playback_position_ticks))
        .unwrap_or(0);
    let played_percentage = resolve_normalized_played_percentage(dto.user_data.as_ref());
    let duration_ms = dto.run_time_ticks.filter(|&t| t > 0).map(ticks_to_ms);

    EpisodeItem {
        poster_url: resolve_dto_primary_image_url(
            server_kind,
            base_url,
            &dto.id,
            tag,
            dto.series_id.as_deref(),
            dto.series_primary_image_tag.as_deref(),
            360,
        ),
        id: dto.id,
        title: dto.name,
        season_number: dto.parent_index_number,
        episode_number: dto.index_number,
        overview: dto.overview,
        duration_ms,
        resume_position_ms,
        played_percentage,
    }
}

pub(crate) fn now_epoch_secs() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
}

#[cfg(test)]
mod played_badge_tests {
    use super::*;

    #[test]
    fn manual_watched_without_percentage_reports_100() {
        let ud = UserDataDto {
            playback_position_ticks: 0,
            played_percentage: Some(0.0),
            played: true,
            is_favorite: false,
            last_played_date: None,
        };
        assert_eq!(resolve_normalized_played_percentage(Some(&ud)), Some(100.0));
    }

    #[test]
    fn unwatched_with_stale_100_percentage_never_shows_watched_badge() {
        let cleared = UserDataDto {
            playback_position_ticks: 0,
            played_percentage: Some(100.0),
            played: false,
            is_favorite: false,
            last_played_date: None,
        };
        assert_eq!(resolve_normalized_played_percentage(Some(&cleared)), None);

        let resumed = UserDataDto {
            playback_position_ticks: 100_000_000,
            played_percentage: Some(100.0),
            played: false,
            is_favorite: false,
            last_played_date: None,
        };
        assert_eq!(
            resolve_normalized_played_percentage(Some(&resumed)),
            Some(94.9)
        );
    }
}
