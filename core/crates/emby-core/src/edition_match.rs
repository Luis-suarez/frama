use std::collections::HashSet;

use emby_api::MediaSourceDto;
use emby_store::PlaybackTrackMemoryRecord;

use crate::mappers::{build_video_badge, can_play_source};
use crate::types::MediaSourceSummary;

const ASCII_DISTINCT_KEYWORDS: &[&str] = &[
    "director",
    "extended",
    "theatrical",
    "uncut",
    "unrated",
    "remastered",
    "imax",
    "lite",
    "mobile",
];

const CJK_DISTINCT_KEYWORDS: &[&str] = &[
    "国语",
    "粤语",
    "日语",
    "英语",
    "韩语",
    "双语",
    "配音",
    "原声",
    "轻量",
    "省流",
    "移动",
    "标清",
    "流畅",
    "原盘",
    "原画",
    "无损",
    "导剪",
    "剪辑",
    "加长",
    "重制",
    "未删减",
    "高码",
    "低码",
];

const CONTAINER_EXTS: &[&str] = &[
    ".mkv", ".mp4", ".m2ts", ".ts", ".avi", ".mov", ".wmv", ".flv", ".webm", ".iso",
];

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct EditionSignature {
    pub resolution: Option<&'static str>,
    pub source: Option<&'static str>,
    pub dynamic_range: Option<&'static str>,
    pub codec: Option<&'static str>,
    pub normalized_name: String,
    pub tokens: HashSet<String>,
    pub distinct_keywords: HashSet<String>,
}

fn resolution_rank(val: &str) -> u8 {
    match val {
        "4k" => 4,
        "1080p" => 3,
        "720p" => 2,
        "480p" => 1,
        _ => 0,
    }
}

fn source_rank(val: &str) -> u8 {
    match val {
        "remux" => 4,
        "bluray" => 3,
        "web" => 2,
        "hdtv" => 1,
        _ => 0,
    }
}

fn dynamic_range_rank(val: &str) -> u8 {
    match val {
        "dv" => 4,
        "hdr10+" => 3,
        "hdr" => 2,
        "sdr" => 1,
        _ => 0,
    }
}

fn codec_rank(val: &str) -> u8 {
    match val {
        "av1" => 4,
        "hevc" => 3,
        "vp9" => 2,
        "avc" => 1,
        _ => 0,
    }
}

fn update_by_priority(
    slot: &mut Option<&'static str>,
    candidate: &'static str,
    rank_fn: fn(&str) -> u8,
) {
    let replace = match *slot {
        None => true,
        Some(existing) => rank_fn(candidate) > rank_fn(existing),
    };
    if replace {
        *slot = Some(candidate);
    }
}

fn is_ascii_alnum(b: u8) -> bool {
    b.is_ascii_alphanumeric()
}

/// Strip container suffixes, episode numbers (`S01E01`, `Show_S01E02_`, `EP01`, `1x02`, `第01集`),
/// and floating bitrates (`8.2 Mbps`, `4500 kbps`), and fold compound release tags (`WEB-DL`,
/// `Blu-Ray`, `H.265`, `H.264`, `DTS-HD`, `Dolby Vision`, `HDR10+`) with zero external regex crates.
pub(crate) fn strip_episode_and_bitrate_noise(raw: &str) -> String {
    let mut s = raw.trim().to_lowercase();
    if s.is_empty() {
        return String::new();
    }

    // 1. Strip container extensions at end or before non-alnum separator.
    for ext in CONTAINER_EXTS {
        let mut out = String::with_capacity(s.len());
        let bytes = s.as_bytes();
        let mut i = 0usize;
        while i < bytes.len() {
            if s[i..].starts_with(ext) {
                let after = i + ext.len();
                let boundary_after = after >= bytes.len() || !is_ascii_alnum(bytes[after]);
                if boundary_after {
                    out.push(' ');
                    i = after;
                    continue;
                }
            }
            let ch = s[i..].chars().next().unwrap_or(' ');
            out.push(ch);
            i += ch.len_utf8();
        }
        s = out;
    }

    // 2. Strip CJK episode markers: `第 01 集 / 话 / 話 / 期`
    {
        let chars: Vec<char> = s.chars().collect();
        let mut out = String::with_capacity(s.len());
        let mut i = 0usize;
        while i < chars.len() {
            if chars[i] == '第' {
                let mut j = i + 1;
                while j < chars.len() && chars[j].is_whitespace() {
                    j += 1;
                }
                let digit_start = j;
                while j < chars.len() && chars[j].is_ascii_digit() {
                    j += 1;
                }
                let digit_count = j - digit_start;
                while j < chars.len() && chars[j].is_whitespace() {
                    j += 1;
                }
                if (1..=4).contains(&digit_count)
                    && j < chars.len()
                    && matches!(chars[j], '集' | '话' | '話' | '期')
                {
                    out.push(' ');
                    i = j + 1;
                    continue;
                }
            }
            out.push(chars[i]);
            i += 1;
        }
        s = out;
    }

    // 3. Strip ASCII episode markers & floating bitrates bounded by non-alnum (works with `_`!).
    {
        let bytes = s.as_bytes();
        let mut out = String::with_capacity(s.len());
        let mut i = 0usize;
        while i < bytes.len() {
            let prev_is_alnum = i > 0 && is_ascii_alnum(bytes[i - 1]);
            if !prev_is_alnum {
                // Pattern A: S01E02 (optional -E03 range)
                if bytes[i] == b's' {
                    let mut j = i + 1;
                    let s_start = j;
                    while j < bytes.len() && bytes[j].is_ascii_digit() {
                        j += 1;
                    }
                    let s_digits = j - s_start;
                    if (1..=3).contains(&s_digits) {
                        while j < bytes.len() && bytes[j].is_ascii_whitespace() {
                            j += 1;
                        }
                        if j < bytes.len() && bytes[j] == b'e' {
                            j += 1;
                            let e_start = j;
                            while j < bytes.len() && bytes[j].is_ascii_digit() {
                                j += 1;
                            }
                            let e_digits = j - e_start;
                            if (1..=4).contains(&e_digits) {
                                // Optional second episode in range: `-E03` / `-03`
                                let saved = j;
                                if j < bytes.len() && matches!(bytes[j], b'-' | b'~') {
                                    let mut k = j + 1;
                                    if k < bytes.len() && bytes[k] == b'e' {
                                        k += 1;
                                    }
                                    let e2_start = k;
                                    while k < bytes.len() && bytes[k].is_ascii_digit() {
                                        k += 1;
                                    }
                                    if (1..=4).contains(&(k - e2_start)) {
                                        j = k;
                                    } else {
                                        j = saved;
                                    }
                                }
                                if j >= bytes.len() || !is_ascii_alnum(bytes[j]) {
                                    out.push(' ');
                                    i = j;
                                    continue;
                                }
                            }
                        }
                    }
                }

                // Pattern B: E01 / EP01
                if bytes[i] == b'e' {
                    let mut j = i + 1;
                    if j < bytes.len() && bytes[j] == b'p' {
                        j += 1;
                    }
                    let d_start = j;
                    while j < bytes.len() && bytes[j].is_ascii_digit() {
                        j += 1;
                    }
                    if (1..=4).contains(&(j - d_start))
                        && (j >= bytes.len() || !is_ascii_alnum(bytes[j]))
                    {
                        out.push(' ');
                        i = j;
                        continue;
                    }
                }

                // Pattern C: 1x02
                if bytes[i].is_ascii_digit() {
                    let mut j = i;
                    while j < bytes.len() && bytes[j].is_ascii_digit() {
                        j += 1;
                    }
                    let s_digits = j - i;
                    if (1..=2).contains(&s_digits) && j < bytes.len() && bytes[j] == b'x' {
                        let e_start = j + 1;
                        let mut k = e_start;
                        while k < bytes.len() && bytes[k].is_ascii_digit() {
                            k += 1;
                        }
                        if (1..=4).contains(&(k - e_start))
                            && (k >= bytes.len() || !is_ascii_alnum(bytes[k]))
                        {
                            out.push(' ');
                            i = k;
                            continue;
                        }
                    }

                    // Pattern D: floating bitrate `8.2 mbps` / `4500 kbps` / `12 mb/s`
                    let mut b = j;
                    if b < bytes.len() && bytes[b] == b'.' {
                        let frac_start = b + 1;
                        let mut f = frac_start;
                        while f < bytes.len() && bytes[f].is_ascii_digit() {
                            f += 1;
                        }
                        if f > frac_start {
                            b = f;
                        }
                    }
                    while b < bytes.len() && bytes[b].is_ascii_whitespace() {
                        b += 1;
                    }
                    let rest = &s[b..];
                    let unit_len = ["kbps", "mbps", "kb/s", "mb/s", "bps"]
                        .iter()
                        .find(|u| rest.starts_with(**u))
                        .map(|u| u.len());
                    if let Some(ulen) = unit_len {
                        let end = b + ulen;
                        if end >= bytes.len() || !is_ascii_alnum(bytes[end]) {
                            out.push(' ');
                            i = end;
                            continue;
                        }
                    }
                }
            }
            let ch = s[i..].chars().next().unwrap_or(' ');
            out.push(ch);
            i += ch.len_utf8();
        }
        s = out;
    }

    // 4. Fold compound release tags so `WEB-DL`, `Blu-Ray`, `H.265`, `DTS-HD`, `Dolby Vision` normalize identically.
    for (pat, rep) in [
        ("web-dl", "webdl"),
        ("web_dl", "webdl"),
        ("web.dl", "webdl"),
        ("web dl", "webdl"),
        ("web-rip", "webrip"),
        ("web_rip", "webrip"),
        ("web.rip", "webrip"),
        ("web rip", "webrip"),
        ("blu-ray", "bluray"),
        ("blu_ray", "bluray"),
        ("blu.ray", "bluray"),
        ("blu ray", "bluray"),
        ("h.265", "h265"),
        ("h.264", "h264"),
        ("dts-hd", "dtshd"),
        ("dts_hd", "dtshd"),
        ("dts.hd", "dtshd"),
        ("dts hd", "dtshd"),
        ("dolby-vision", "dolbyvision"),
        ("dolby_vision", "dolbyvision"),
        ("dolby.vision", "dolbyvision"),
        ("dolby vision", "dolbyvision"),
        ("hdr10plus", "hdr10+"),
    ] {
        if s.contains(pat) {
            s = s.replace(pat, rep);
        }
    }
    s
}

pub(crate) fn extract_edition_signature(
    name: Option<&str>,
    badge: Option<&str>,
) -> EditionSignature {
    let stripped_name = strip_episode_and_bitrate_noise(name.unwrap_or_default());
    let stripped_badge = strip_episode_and_bitrate_noise(badge.unwrap_or_default());
    let combined = format!("{stripped_name} {stripped_badge}");

    let normalized_name = stripped_name
        .split(|c: char| !c.is_alphanumeric() && c != '+')
        .filter(|part| !part.is_empty())
        .collect::<Vec<_>>()
        .join(" ");

    let mut resolution: Option<&'static str> = None;
    let mut source: Option<&'static str> = None;
    let mut dynamic_range: Option<&'static str> = None;
    let mut codec: Option<&'static str> = None;
    let mut tokens: HashSet<String> = HashSet::new();
    let mut distinct_keywords: HashSet<String> = HashSet::new();

    for raw in combined.split(|c: char| !c.is_ascii_alphanumeric() && c != '+') {
        let tok = raw.trim();
        if tok.is_empty() {
            continue;
        }
        match tok {
            "2160p" | "4k" | "uhd" => {
                update_by_priority(&mut resolution, "4k", resolution_rank);
                tokens.insert("4k".to_string());
            }
            "1080p" | "fhd" => {
                update_by_priority(&mut resolution, "1080p", resolution_rank);
                tokens.insert("1080p".to_string());
            }
            "720p" => {
                update_by_priority(&mut resolution, "720p", resolution_rank);
                tokens.insert("720p".to_string());
            }
            "hd" => {
                // Only use bare `hd` as low-priority fallback when no higher resolution exists.
                if resolution.is_none() {
                    resolution = Some("720p");
                }
                tokens.insert("720p".to_string());
            }
            "576p" | "480p" | "sd" => {
                update_by_priority(&mut resolution, "480p", resolution_rank);
                tokens.insert("480p".to_string());
            }
            "remux" | "bdremux" => {
                update_by_priority(&mut source, "remux", source_rank);
                tokens.insert("remux".to_string());
            }
            "bluray" | "bdrip" => {
                update_by_priority(&mut source, "bluray", source_rank);
                tokens.insert("bluray".to_string());
            }
            "webdl" | "webrip" | "web" => {
                update_by_priority(&mut source, "web", source_rank);
                tokens.insert("web".to_string());
            }
            "hdtv" => {
                update_by_priority(&mut source, "hdtv", source_rank);
                tokens.insert("hdtv".to_string());
            }
            "dv" | "dovi" | "dolbyvision" => {
                update_by_priority(&mut dynamic_range, "dv", dynamic_range_rank);
                tokens.insert("dv".to_string());
            }
            "hdr10+" => {
                update_by_priority(&mut dynamic_range, "hdr10+", dynamic_range_rank);
                tokens.insert("hdr10+".to_string());
            }
            "hdr10" | "hdr" => {
                update_by_priority(&mut dynamic_range, "hdr", dynamic_range_rank);
                tokens.insert("hdr".to_string());
            }
            "sdr" => {
                update_by_priority(&mut dynamic_range, "sdr", dynamic_range_rank);
                tokens.insert("sdr".to_string());
            }
            "hevc" | "x265" | "h265" => {
                update_by_priority(&mut codec, "hevc", codec_rank);
                tokens.insert("hevc".to_string());
            }
            "avc" | "x264" | "h264" => {
                update_by_priority(&mut codec, "avc", codec_rank);
                tokens.insert("avc".to_string());
            }
            "av1" => {
                update_by_priority(&mut codec, "av1", codec_rank);
                tokens.insert("av1".to_string());
            }
            "vp9" => {
                update_by_priority(&mut codec, "vp9", codec_rank);
                tokens.insert("vp9".to_string());
            }
            "atmos" | "truehd" => {
                tokens.insert("atmos".to_string());
            }
            "dts" | "dtshd" | "dtsma" => {
                tokens.insert("dts".to_string());
            }
            "ddp" | "eac3" => {
                tokens.insert("ddp".to_string());
            }
            _ => {
                // Word-level ASCII distinct edition keywords (avoids matching "Elite" -> "lite" or "Climax" -> "imax").
                if ASCII_DISTINCT_KEYWORDS.contains(&tok) {
                    distinct_keywords.insert(tok.to_string());
                    tokens.insert(tok.to_string());
                } else if tok.len() >= 3 && !tok.bytes().all(|b| b.is_ascii_digit()) {
                    tokens.insert(tok.to_string());
                }
            }
        }
    }

    if combined.contains("杜比视界") {
        update_by_priority(&mut dynamic_range, "dv", dynamic_range_rank);
        tokens.insert("dv".to_string());
    }
    if combined.contains("原盘") {
        update_by_priority(&mut source, "remux", source_rank);
        tokens.insert("remux".to_string());
    }
    for kw in CJK_DISTINCT_KEYWORDS {
        if combined.contains(kw) {
            distinct_keywords.insert((*kw).to_string());
            tokens.insert((*kw).to_string());
        }
    }

    EditionSignature {
        resolution,
        source,
        dynamic_range,
        codec,
        normalized_name,
        tokens,
        distinct_keywords,
    }
}

pub(crate) fn score_media_source_hint(
    candidate_name: Option<&str>,
    candidate_badge: Option<&str>,
    target_name: Option<&str>,
    target_badge: Option<&str>,
) -> u32 {
    let c_name = candidate_name.map(str::trim).filter(|s| !s.is_empty());
    let t_name = target_name.map(str::trim).filter(|s| !s.is_empty());
    let c_badge = candidate_badge.map(str::trim).filter(|s| !s.is_empty());
    let t_badge = target_badge.map(str::trim).filter(|s| !s.is_empty());
    if t_name.is_none() && t_badge.is_none() {
        return 0;
    }

    let c_sig = extract_edition_signature(c_name, c_badge);
    let t_sig = extract_edition_signature(t_name, t_badge);
    let mut score: i32 = 0;

    if let (Some(cn), Some(tn)) = (c_name, t_name) {
        if cn.eq_ignore_ascii_case(tn) {
            score += 120;
        } else if !c_sig.normalized_name.is_empty()
            && !t_sig.normalized_name.is_empty()
            && c_sig.normalized_name == t_sig.normalized_name
        {
            score += 100;
        }
    }
    if let (Some(cb), Some(tb)) = (c_badge, t_badge) {
        if cb.eq_ignore_ascii_case(tb) {
            score += 60;
        }
    }

    let score_dim = |c_val: Option<&str>,
                     t_val: Option<&str>,
                     match_pts: i32,
                     conflict_pen: i32| match (c_val, t_val) {
        (Some(cv), Some(tv)) => {
            if cv == tv {
                match_pts
            } else {
                -conflict_pen
            }
        }
        _ => 0,
    };
    score += score_dim(c_sig.resolution, t_sig.resolution, 35, 60);
    score += score_dim(c_sig.source, t_sig.source, 25, 45);
    score += score_dim(c_sig.dynamic_range, t_sig.dynamic_range, 20, 30);
    score += score_dim(c_sig.codec, t_sig.codec, 20, 30);

    // Penalize one-sided REMUX mismatch (e.g. BluRay.REMUX vs generic 4K encode).
    if (c_sig.source == Some("remux")) != (t_sig.source == Some("remux"))
        && (c_sig.source.is_none() || t_sig.source.is_none())
    {
        score -= 35;
    }

    if !t_sig.distinct_keywords.is_empty() || !c_sig.distinct_keywords.is_empty() {
        let overlap_kw = t_sig
            .distinct_keywords
            .intersection(&c_sig.distinct_keywords)
            .count() as i32;
        let diff_kw = t_sig
            .distinct_keywords
            .symmetric_difference(&c_sig.distinct_keywords)
            .count() as i32;
        score += overlap_kw * 30 - diff_kw * 25;
    }

    if !t_sig.tokens.is_empty() && !c_sig.tokens.is_empty() {
        let overlap = t_sig.tokens.intersection(&c_sig.tokens).count() as i32;
        score += overlap * 15;
    }

    if score >= 20 {
        score as u32
    } else {
        0
    }
}

fn has_source_memory(rec: &PlaybackTrackMemoryRecord) -> bool {
    rec.media_source_id.is_some()
        || rec.media_source_name.is_some()
        || rec.media_source_badge.is_some()
}

pub(crate) fn pick_remembered_media_source_dto<'a>(
    sources: &'a [MediaSourceDto],
    item_mem: Option<&PlaybackTrackMemoryRecord>,
    series_mem: Option<&PlaybackTrackMemoryRecord>,
) -> Option<&'a MediaSourceDto> {
    let item = item_mem.filter(|m| has_source_memory(m));
    let series = series_mem.filter(|m| has_source_memory(m));
    let series_is_newer = match (item, series) {
        (Some(i), Some(s)) => s.updated_at > i.updated_at,
        (None, Some(_)) => true,
        _ => false,
    };

    let pick_by_hint = |hint: &PlaybackTrackMemoryRecord| -> Option<&'a MediaSourceDto> {
        if hint.media_source_name.is_none() && hint.media_source_badge.is_none() {
            return None;
        }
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
    };

    // Align freshness semantics with Kotlin `getRememberedEditionHint` and audio/subtitle memory:
    // if the user switched edition more recently on another episode of the same series, honor
    // the fresher series-level preference first before falling back to an older item-level pin.
    if series_is_newer {
        if let Some(matched) = series.and_then(pick_by_hint) {
            return Some(matched);
        }
    }
    if let Some(id) = item.and_then(|m| m.media_source_id.as_deref()) {
        if let Some(exact) = sources.iter().find(|s| s.id == id && can_play_source(s)) {
            return Some(exact);
        }
    }
    if let Some(matched) = item.and_then(pick_by_hint) {
        return Some(matched);
    }
    series.and_then(pick_by_hint)
}

pub(crate) fn pick_remembered_media_source_summary<'a>(
    sources: &'a [MediaSourceSummary],
    item_mem: Option<&PlaybackTrackMemoryRecord>,
    series_mem: Option<&PlaybackTrackMemoryRecord>,
) -> Option<&'a MediaSourceSummary> {
    let item = item_mem.filter(|m| has_source_memory(m));
    let series = series_mem.filter(|m| has_source_memory(m));
    let series_is_newer = match (item, series) {
        (Some(i), Some(s)) => s.updated_at > i.updated_at,
        (None, Some(_)) => true,
        _ => false,
    };

    let pick_by_hint = |hint: &PlaybackTrackMemoryRecord| -> Option<&'a MediaSourceSummary> {
        if hint.media_source_name.is_none() && hint.media_source_badge.is_none() {
            return None;
        }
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
    };

    if series_is_newer {
        if let Some(matched) = series.and_then(pick_by_hint) {
            return Some(matched);
        }
    }
    if let Some(id) = item.and_then(|m| m.media_source_id.as_deref()) {
        if let Some(exact) = sources
            .iter()
            .find(|s| s.id == id && (s.supports_direct_play || s.supports_direct_stream))
        {
            return Some(exact);
        }
    }
    if let Some(matched) = item.and_then(pick_by_hint) {
        return Some(matched);
    }
    series.and_then(pick_by_hint)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn priority_override_distinguishes_bluray_remux_from_bdrip_and_handles_hd_and_dv_order() {
        let remux = extract_edition_signature(
            Some("Show.S01E01.2160p.UHD.BluRay.REMUX.DV.HDR10.H.265-Group.mkv"),
            Some("4K · HEVC · 64.2 Mbps"),
        );
        let bdrip = extract_edition_signature(
            Some("Show.S01E01.2160p.UHD.BluRay.x265.HDR10.mkv"),
            Some("4K · HEVC · 18.0 Mbps"),
        );
        assert_eq!(remux.resolution, Some("4k"));
        assert_eq!(remux.source, Some("remux"));
        assert_eq!(remux.dynamic_range, Some("dv"));
        assert_eq!(remux.codec, Some("hevc"));

        assert_eq!(bdrip.source, Some("bluray"));
        assert_eq!(bdrip.dynamic_range, Some("hdr"));

        // Reversed HDR10.DV order must still converge to `dv`, and `HD.1080p` must resolve to `1080p`.
        let reversed = extract_edition_signature(
            Some("Show_S01E02_HD.1080p.WEB-DL.HDR10.DV.H.264.mkv"),
            Some("1080p · H264 · 7.9 Mbps"),
        );
        assert_eq!(reversed.resolution, Some("1080p"));
        assert_eq!(reversed.source, Some("web"));
        assert_eq!(reversed.dynamic_range, Some("dv"));
        assert_eq!(reversed.codec, Some("avc"));
        assert!(!reversed.normalized_name.contains("s01e02"));
    }

    #[test]
    fn underscore_episode_names_and_word_boundary_english_keywords_work() {
        let ep1 = extract_edition_signature(
            Some("Show_S01E01_Elite_Climax_1080p_WEB-DL_H.264.mkv"),
            Some("1080p · H264 · 8.2 Mbps"),
        );
        assert!(ep1.distinct_keywords.is_empty());
        assert!(!ep1.normalized_name.contains("s01e01"));

        let remux_score = score_media_source_hint(
            Some("Show_S01E02_2160p_UHD_BluRay_REMUX_DV_HEVC.mkv"),
            Some("4K · HEVC · 62.0 Mbps"),
            Some("Show_S01E01_2160p_UHD_BluRay_REMUX_DV_HEVC.mkv"),
            Some("4K · HEVC · 65.5 Mbps"),
        );
        let bdrip_score = score_media_source_hint(
            Some("Show_S01E02_2160p_UHD_BluRay_x265_HDR10.mkv"),
            Some("4K · HEVC · 18.0 Mbps"),
            Some("Show_S01E01_2160p_UHD_BluRay_REMUX_DV_HEVC.mkv"),
            Some("4K · HEVC · 65.5 Mbps"),
        );
        assert!(
            remux_score > bdrip_score + 100,
            "remux_score={remux_score}, bdrip_score={bdrip_score}"
        );
    }

    #[test]
    fn cjk_distinct_editions_are_scored_accurately() {
        let jp_score = score_media_source_hint(
            Some("鬼灭之刃 第02集 日语原声版 1080p"),
            Some("1080p · H264 · 8.0 Mbps"),
            Some("鬼灭之刃 第01集 日语原声版 1080p"),
            Some("1080p · H264 · 8.3 Mbps"),
        );
        let cn_score = score_media_source_hint(
            Some("鬼灭之刃 第02集 国语配音版 1080p"),
            Some("1080p · H264 · 8.1 Mbps"),
            Some("鬼灭之刃 第01集 日语原声版 1080p"),
            Some("1080p · H264 · 8.3 Mbps"),
        );
        assert!(jp_score > cn_score + 80, "jp={jp_score}, cn={cn_score}");
    }

    #[test]
    fn newer_series_edition_memory_overrides_older_episode_item_memory() {
        let sources = vec![
            MediaSourceSummary {
                id: "src-ep1-1080p".to_string(),
                name: "Show.S01E01.1080p.WEB-DL.H264.mkv".to_string(),
                container: Some("mkv".to_string()),
                size_bytes: Some(3_000_000_000),
                bitrate: Some(6_000_000),
                video_codec: Some("h264".to_string()),
                audio_summary: None,
                video_badge: Some("1080p · H264 · 6.0 Mbps".to_string()),
                supports_direct_play: true,
                supports_direct_stream: true,
            },
            MediaSourceSummary {
                id: "src-ep1-4k".to_string(),
                name: "Show.S01E01.2160p.UHD.BluRay.REMUX.DV.HEVC.mkv".to_string(),
                container: Some("mkv".to_string()),
                size_bytes: Some(28_000_000_000),
                bitrate: Some(62_000_000),
                video_codec: Some("hevc".to_string()),
                audio_summary: None,
                video_badge: Some("4K · HEVC · 62.0 Mbps".to_string()),
                supports_direct_play: true,
                supports_direct_stream: true,
            },
        ];
        let old_item_mem = PlaybackTrackMemoryRecord {
            server_id: "srv1".to_string(),
            scope_key: "item:ep1".to_string(),
            media_source_id: Some("src-ep1-1080p".to_string()),
            media_source_name: Some("Show.S01E01.1080p.WEB-DL.H264.mkv".to_string()),
            media_source_badge: Some("1080p · H264 · 6.0 Mbps".to_string()),
            audio_language: None,
            audio_label: None,
            audio_codec: None,
            audio_track_index: None,
            subtitle_mode: None,
            subtitle_language: None,
            subtitle_label: None,
            subtitle_codec: None,
            subtitle_track_index: None,
            subtitle_external_id: None,
            updated_at: 1_000,
        };
        let newer_series_mem = PlaybackTrackMemoryRecord {
            scope_key: "series:s1".to_string(),
            media_source_id: None,
            media_source_name: Some("Show.S01E02.2160p.UHD.BluRay.REMUX.DV.HEVC.mkv".to_string()),
            media_source_badge: Some("4K · HEVC · 64.0 Mbps".to_string()),
            updated_at: 2_000,
            ..old_item_mem.clone()
        };
        let picked = pick_remembered_media_source_summary(
            &sources,
            Some(&old_item_mem),
            Some(&newer_series_mem),
        )
        .expect("should pick fresher series 4K REMUX edition");
        assert_eq!(picked.id, "src-ep1-4k");
    }
}
