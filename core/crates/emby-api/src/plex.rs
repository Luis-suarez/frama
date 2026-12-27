use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use rand::RngCore;
use serde::Deserialize;
use sha2::{Digest, Sha256};
use url::Url;

use crate::client::{
    ensure_empty_or_ok_response, parse_json_response, redact_sensitive_text, EmbyClient,
};
use crate::error::ApiError;
use crate::models::{
    ms_to_ticks, strip_same_origin_relative_path_credentials, strip_same_origin_url_credentials,
    ChapterDto, ItemsResponse, MediaItemDto, MediaSourceDto, MediaStreamDto, PersonDto,
    PlaybackInfoResponse, PublicSystemInfo, UserDataDto,
};

const PLEX_LINK_URL: &str = "https://plex.tv/link";

#[derive(Debug, Clone)]
pub struct PlexPinSession {
    pub pin_id: u64,
    pub code: String,
    pub auth_url: String,
    pub expires_in_secs: u64,
}

#[derive(Debug, Clone)]
pub struct PlexAccountUser {
    pub id: String,
    pub username: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PlexDiscoveredServerDto {
    pub name: String,
    pub machine_identifier: String,
    pub preferred_uri: String,
    pub is_local: bool,
}

/// Deterministic 12-hex-char fingerprint for differentiating offline Plex tokens without storing plaintext hashes as secrets.
pub fn plex_token_fingerprint(token: &str) -> String {
    let digest = Sha256::digest(token.trim().as_bytes());
    let mut out = String::with_capacity(12);
    for b in &digest[..6] {
        out.push_str(&format!("{b:02x}"));
    }
    out
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct PlexPinResponse {
    id: u64,
    code: String,
    #[serde(default)]
    auth_token: Option<String>,
    #[serde(default)]
    expires_in: Option<u64>,
}

#[derive(Debug, Deserialize)]
struct PlexUserResponse {
    #[serde(default)]
    id: Option<serde_json::Value>,
    #[serde(default)]
    uuid: Option<String>,
    #[serde(default)]
    username: Option<String>,
    #[serde(default)]
    title: Option<String>,
    #[serde(default)]
    email: Option<String>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct PlexResourceConnectionDto {
    #[serde(default)]
    uri: Option<String>,
    #[serde(default)]
    local: Option<bool>,
    #[serde(default)]
    relay: Option<bool>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct PlexResourceDto {
    #[serde(default)]
    name: Option<String>,
    #[serde(default)]
    client_identifier: Option<String>,
    #[serde(default)]
    access_token: Option<String>,
    #[serde(default)]
    provides: Option<String>,
    #[serde(default)]
    connections: Vec<PlexResourceConnectionDto>,
}

#[derive(Debug, Default, Deserialize)]
struct PlexEnvelope {
    #[serde(rename = "MediaContainer", default)]
    media_container: PlexMediaContainer,
}

#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
struct PlexMediaContainer {
    #[serde(default)]
    friendly_name: Option<String>,
    #[serde(default)]
    machine_identifier: Option<String>,
    #[serde(default)]
    version: Option<String>,
    #[serde(default)]
    total_size: Option<u32>,
    #[serde(default)]
    size: Option<u32>,
    #[serde(rename = "Directory", default)]
    directories: Vec<PlexDirectory>,
    #[serde(rename = "Metadata", default)]
    metadata: Vec<PlexMetadata>,
    #[serde(rename = "Hub", default)]
    hubs: Vec<PlexHub>,
}

#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
struct PlexHub {
    #[serde(rename = "Metadata", default)]
    metadata: Vec<PlexMetadata>,
}

#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
struct PlexDirectory {
    #[serde(default)]
    key: String,
    #[serde(default)]
    title: String,
    #[serde(rename = "type", default)]
    dir_type: String,
    #[serde(default)]
    thumb: Option<String>,
    #[serde(default)]
    art: Option<String>,
}

#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
struct PlexTag {
    #[serde(default)]
    id: Option<serde_json::Value>,
    #[serde(default)]
    tag: String,
    #[serde(default)]
    role: Option<String>,
    #[serde(default)]
    thumb: Option<String>,
}

#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
struct PlexMarker {
    #[serde(rename = "type", default)]
    marker_type: String,
    #[serde(default)]
    start_time_offset: u64,
    #[serde(default)]
    end_time_offset: u64,
}

#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
struct PlexStream {
    #[serde(default)]
    id: Option<serde_json::Value>,
    #[serde(default)]
    stream_type: u32, // 1=video, 2=audio, 3=subtitle
    #[serde(default)]
    codec: Option<String>,
    #[serde(default)]
    language_code: Option<String>,
    #[serde(default)]
    language: Option<String>,
    #[serde(default)]
    display_title: Option<String>,
    #[serde(default)]
    title: Option<String>,
    #[serde(default)]
    channels: Option<u32>,
    #[serde(default)]
    width: Option<u32>,
    #[serde(default)]
    height: Option<u32>,
    #[serde(default)]
    bitrate: Option<u64>,
    #[serde(default)]
    key: Option<String>,
    #[serde(default)]
    default: Option<bool>,
    #[serde(default)]
    forced: Option<bool>,
    #[serde(default)]
    color_trc: Option<String>,
    #[serde(rename = "DOVIPresent", default)]
    dovi_present: Option<bool>,
}

#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
struct PlexPart {
    #[serde(default)]
    id: Option<serde_json::Value>,
    #[serde(default)]
    key: Option<String>,
    #[serde(default)]
    container: Option<String>,
    #[serde(default)]
    size: Option<u64>,
    #[serde(default)]
    duration: Option<u64>,
    #[serde(rename = "Stream", default)]
    streams: Vec<PlexStream>,
}

#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
struct PlexMedia {
    #[serde(default)]
    id: Option<serde_json::Value>,
    #[serde(default)]
    video_resolution: Option<String>,
    #[serde(default)]
    container: Option<String>,
    #[serde(default)]
    bitrate: Option<u64>, // kbps in Plex
    #[serde(default)]
    duration: Option<u64>,
    #[serde(rename = "Part", default)]
    parts: Vec<PlexPart>,
}

#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
struct PlexMetadata {
    #[serde(default)]
    rating_key: String,
    #[serde(default)]
    title: String,
    #[serde(rename = "type", default)]
    item_type: String,
    #[serde(default)]
    summary: Option<String>,
    #[serde(default)]
    content_rating: Option<String>,
    #[serde(default)]
    year: Option<u32>,
    #[serde(default)]
    originally_available_at: Option<String>,
    #[serde(default, deserialize_with = "crate::models::de_opt_f32_flexible")]
    audience_rating: Option<f32>,
    #[serde(default, deserialize_with = "crate::models::de_opt_f32_flexible")]
    rating: Option<f32>,
    #[serde(default)]
    thumb: Option<String>,
    #[serde(default)]
    art: Option<String>,
    #[serde(default)]
    grandparent_title: Option<String>,
    #[serde(default)]
    grandparent_rating_key: Option<String>,
    #[serde(default)]
    parent_rating_key: Option<String>,
    #[serde(default)]
    parent_index: Option<u32>,
    #[serde(default)]
    index: Option<u32>,
    #[serde(default)]
    duration: Option<u64>, // milliseconds
    #[serde(default)]
    view_offset: Option<u64>, // milliseconds
    #[serde(default)]
    view_count: Option<u32>,
    #[serde(rename = "Genre", default)]
    genres: Vec<PlexTag>,
    #[serde(rename = "Role", default)]
    roles: Vec<PlexTag>,
    #[serde(rename = "Director", default)]
    directors: Vec<PlexTag>,
    #[serde(rename = "Media", default)]
    media: Vec<PlexMedia>,
    #[serde(rename = "Marker", default)]
    markers: Vec<PlexMarker>,
}

fn json_val_to_string(v: Option<&serde_json::Value>) -> String {
    match v {
        Some(serde_json::Value::String(s)) => s.clone(),
        Some(serde_json::Value::Number(n)) => n.to_string(),
        _ => String::new(),
    }
}

/// Build a Plex transcoded artwork URL capped to `max_width` so 3 GB TVs never OOM on raw posters.
/// Never appends plaintext `X-Plex-Token` to query strings so tokens never land in Coil DiskCache keys;
/// Android `EmbyOriginSafeHttp` attaches `X-Plex-Token` strictly as a same-origin HTTP header.
pub fn plex_build_image_url(
    base_url: &Url,
    raw_path: Option<&str>,
    _token: &str,
    max_width: u32,
) -> Option<String> {
    let path = raw_path?.trim();
    if path.is_empty() {
        return None;
    }
    let clamped_w = max_width.clamp(120, 1280);
    let clamped_h = if clamped_w <= 480 {
        (clamped_w * 3) / 2
    } else {
        (clamped_w * 9) / 16
    };
    if path.starts_with("http://") || path.starts_with("https://") {
        let mut parsed = Url::parse(path).ok()?;
        strip_same_origin_url_credentials(base_url, &mut parsed);
        if crate::models::is_same_origin(base_url, &parsed) {
            if parsed.path().contains("/photo/:/transcode") {
                let pairs: Vec<(String, String)> = parsed
                    .query_pairs()
                    .filter(|(k, _)| {
                        !k.eq_ignore_ascii_case("width") && !k.eq_ignore_ascii_case("maxwidth")
                    })
                    .map(|(k, v)| (k.into_owned(), v.into_owned()))
                    .collect();
                parsed
                    .query_pairs_mut()
                    .clear()
                    .extend_pairs(pairs)
                    .append_pair("width", &clamped_w.to_string());
                return Some(parsed.to_string());
            } else {
                let mut inner_rel = parsed.path().to_string();
                if let Some(q) = parsed.query().filter(|s| !s.is_empty()) {
                    inner_rel.push('?');
                    inner_rel.push_str(q);
                }
                let mut url = base_url.join("photo/:/transcode").ok()?;
                url.query_pairs_mut()
                    .append_pair("width", &clamped_w.to_string())
                    .append_pair("height", &clamped_h.to_string())
                    .append_pair("minSize", "1")
                    .append_pair("upscale", "1")
                    .append_pair("url", &inner_rel);
                return Some(url.to_string());
            }
        }
        return Some(parsed.to_string());
    }
    // Preserve PMS-relative path semantics (do NOT prepend reverse-proxy subpath from base_url)
    // while stripping single/nested/double-encoded same-origin credentials.
    let clean_path = strip_same_origin_relative_path_credentials(base_url, path);
    let mut url = base_url.join("photo/:/transcode").ok()?;
    url.query_pairs_mut()
        .append_pair("width", &clamped_w.to_string())
        .append_pair("height", &clamped_h.to_string())
        .append_pair("minSize", "1")
        .append_pair("upscale", "1")
        .append_pair("url", &clean_path);
    Some(url.to_string())
}

/// Build a direct-play Plex media part URL without query-string tokens.
/// `EmbyOriginSafeHttp` injects `X-Plex-Token` strictly on same-origin requests and strips it on 302 redirects.
pub fn plex_build_direct_url(base_url: &Url, part_key: &str, _token: &str) -> Option<String> {
    let trimmed = part_key.trim();
    if trimmed.is_empty() {
        return None;
    }
    let mut url = if trimmed.starts_with("http://") || trimmed.starts_with("https://") {
        Url::parse(trimmed).ok()?
    } else {
        base_url.join(trimmed.trim_start_matches('/')).ok()?
    };
    strip_same_origin_url_credentials(base_url, &mut url);
    Some(url.to_string())
}

pub fn plex_decode_source_indices(source_id: Option<&str>) -> (usize, usize) {
    let Some(raw) = source_id.map(str::trim).filter(|s| !s.is_empty()) else {
        return (0, 0);
    };
    if let Some(rest) = raw.strip_prefix("plex-m") {
        let mut parts = rest.splitn(3, '-');
        if let (Some(m_str), Some(p_seg)) = (parts.next(), parts.next()) {
            if let (Ok(m_idx), Some(Ok(p_idx))) = (
                m_str.parse::<usize>(),
                p_seg.strip_prefix('p').map(str::parse::<usize>),
            ) {
                return (m_idx, p_idx);
            }
        }
    }
    if let Some(rest) = raw.strip_prefix("plex-src-") {
        let mut parts = rest.splitn(3, '-');
        if let (Some(m_str), Some(p_str)) = (parts.next(), parts.next()) {
            if let (Ok(m_idx), Ok(p_idx)) = (m_str.parse::<usize>(), p_str.parse::<usize>()) {
                return (m_idx, p_idx);
            }
        }
    }
    (0, 0)
}

/// Build a universal HLS remux/transcode URL for Plex clients without embedding `X-Plex-Token`
/// in the query string (same-origin `frama-proxy` attaches `X-Plex-Token` via HTTP header).
pub fn plex_build_hls_transcode_url(
    base_url: &Url,
    item_id: &str,
    max_bitrate_bps: Option<u64>,
) -> Option<String> {
    plex_build_hls_transcode_url_for_source(base_url, item_id, None, max_bitrate_bps)
}

pub fn plex_build_hls_transcode_url_for_source(
    base_url: &Url,
    item_id: &str,
    media_source_id: Option<&str>,
    max_bitrate_bps: Option<u64>,
) -> Option<String> {
    let clean_id = item_id.trim();
    if clean_id.is_empty() {
        return None;
    }
    let (media_index, part_index) = plex_decode_source_indices(media_source_id);
    let mut url = base_url
        .join("video/:/transcode/universal/start.m3u8")
        .ok()?;
    {
        let mut q = url.query_pairs_mut();
        q.append_pair("path", &format!("/library/metadata/{clean_id}"))
            .append_pair("mediaIndex", &media_index.to_string())
            .append_pair("partIndex", &part_index.to_string())
            .append_pair("protocol", "hls")
            .append_pair("fastSeek", "1")
            .append_pair("directPlay", "0")
            .append_pair("directStream", "1");
        if let Some(bps) = max_bitrate_bps.filter(|&b| b > 0) {
            let kbps = (bps / 1_000).max(320);
            q.append_pair("maxVideoBitrate", &kbps.to_string());
        }
    }
    Some(url.to_string())
}

fn next_plex_session_id(rating_key: &str) -> String {
    let ms = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis())
        .unwrap_or(0);
    let mut bytes = [0u8; 4];
    rand::rngs::OsRng.fill_bytes(&mut bytes);
    let nonce = u32::from_be_bytes(bytes);
    format!("plex-{rating_key}-{ms}-{nonce:08x}")
}

fn map_plex_type(raw: &str) -> String {
    match raw.trim().to_ascii_lowercase().as_str() {
        "movie" => "Movie".to_string(),
        "show" => "Series".to_string(),
        "season" => "Season".to_string(),
        "episode" => "Episode".to_string(),
        "collection" => "BoxSet".to_string(),
        other if !other.is_empty() => other.to_string(),
        _ => "Video".to_string(),
    }
}

fn map_plex_section_type(raw: &str) -> Option<String> {
    match raw.trim().to_ascii_lowercase().as_str() {
        "movie" => Some("movies".to_string()),
        "show" => Some("tvshows".to_string()),
        "photo" | "artist" => None,
        other if !other.is_empty() => Some(other.to_string()),
        _ => Some("movies".to_string()),
    }
}

fn map_plex_metadata_to_dto(base_url: &Url, token: &str, m: PlexMetadata) -> MediaItemDto {
    let duration_ticks = m.duration.filter(|&d| d > 0).map(ms_to_ticks);
    let offset_ticks = m.view_offset.map(ms_to_ticks).unwrap_or(0);
    let played = m.view_count.unwrap_or(0) > 0 && offset_ticks == 0;
    let played_percentage = match (duration_ticks, offset_ticks) {
        (Some(dur), pos) if dur > 0 && pos > 0 => {
            Some((pos as f64 / dur as f64 * 100.0).clamp(0.0, 100.0))
        }
        _ => None,
    };

    let rating = m
        .audience_rating
        .filter(|&r| r.is_finite() && r > 0.0)
        .or_else(|| m.rating.filter(|&r| r.is_finite() && r > 0.0));

    let poster_url = plex_build_image_url(base_url, m.thumb.as_deref(), token, 360);
    let backdrop_url = plex_build_image_url(base_url, m.art.as_deref(), token, 1280);

    let mut media_sources = Vec::new();
    for (media_idx, media) in m.media.into_iter().enumerate() {
        let media_id = json_val_to_string(media.id.as_ref());
        let media_bitrate_bps = media.bitrate.map(|kbps| kbps.saturating_mul(1_000));
        for (part_idx, part) in media.parts.into_iter().enumerate() {
            let part_id = json_val_to_string(part.id.as_ref());
            let base_id = if !part_id.is_empty() {
                part_id
            } else if !media_id.is_empty() {
                format!("{media_id}-{part_idx}")
            } else {
                format!("plex-src-{media_idx}-{part_idx}")
            };
            let source_id = if media_idx == 0 && part_idx == 0 {
                base_id
            } else {
                format!("plex-m{media_idx}-p{part_idx}-{base_id}")
            };
            let direct_stream_url = part
                .key
                .as_deref()
                .and_then(|k| plex_build_direct_url(base_url, k, token));
            let streams: Vec<MediaStreamDto> = part
                .streams
                .into_iter()
                .enumerate()
                .map(|(s_idx, st)| {
                    let st_type = match st.stream_type {
                        1 => "Video",
                        2 => "Audio",
                        3 => "Subtitle",
                        _ => "Data",
                    };
                    let video_range = if st.dovi_present == Some(true) {
                        Some("DOVI".to_string())
                    } else if st
                        .color_trc
                        .as_deref()
                        .is_some_and(|c| c.eq_ignore_ascii_case("smpte2084"))
                    {
                        Some("HDR10".to_string())
                    } else {
                        None
                    };
                    let delivery_url = st
                        .key
                        .as_deref()
                        .and_then(|k| plex_build_direct_url(base_url, k, token));
                    let is_external = st.stream_type == 3 && delivery_url.is_some();
                    let idx_num = json_val_to_string(st.id.as_ref())
                        .parse::<u32>()
                        .unwrap_or(s_idx as u32);
                    MediaStreamDto {
                        index: idx_num,
                        stream_type: st_type.to_string(),
                        codec: st.codec,
                        language: st.language_code.or(st.language),
                        display_title: st.display_title,
                        title: st.title,
                        channels: st.channels,
                        width: st.width,
                        height: st.height,
                        video_range,
                        bit_rate: st.bitrate.map(|kbps| kbps.saturating_mul(1_000)),
                        is_default: st.default.unwrap_or(false),
                        is_forced: st.forced.unwrap_or(false),
                        is_external,
                        delivery_url,
                    }
                })
                .collect();

            let label = media
                .video_resolution
                .as_deref()
                .filter(|s| !s.is_empty())
                .map(|res| {
                    let c = part
                        .container
                        .as_deref()
                        .or(media.container.as_deref())
                        .unwrap_or("video")
                        .to_ascii_uppercase();
                    format!("{res} · {c}")
                })
                .unwrap_or_else(|| format!("源 #{}", media_idx + 1));

            media_sources.push(MediaSourceDto {
                id: source_id,
                name: Some(label),
                container: part.container.or(media.container.clone()),
                size: part.size,
                bitrate: media_bitrate_bps,
                run_time_ticks: part
                    .duration
                    .or(media.duration)
                    .filter(|&d| d > 0)
                    .map(ms_to_ticks)
                    .or(duration_ticks),
                supports_direct_play: direct_stream_url.is_some(),
                supports_direct_stream: direct_stream_url.is_some(),
                direct_stream_url,
                media_streams: streams,
                ..Default::default()
            });
        }
    }

    let mut people = Vec::new();
    for d in m.directors.into_iter().take(3) {
        let raw_id = json_val_to_string(d.id.as_ref());
        let id = if raw_id.is_empty() {
            d.tag.clone()
        } else {
            raw_id
        };
        people.push(PersonDto {
            id,
            name: d.tag,
            role: Some("导演".to_string()),
            person_type: Some("Director".to_string()),
            primary_image_tag: plex_build_image_url(base_url, d.thumb.as_deref(), token, 240),
        });
    }
    for r in m.roles.into_iter().take(10) {
        let raw_id = json_val_to_string(r.id.as_ref());
        let id = if raw_id.is_empty() {
            r.tag.clone()
        } else {
            raw_id
        };
        people.push(PersonDto {
            id,
            name: r.tag,
            role: r.role,
            person_type: Some("Actor".to_string()),
            primary_image_tag: plex_build_image_url(base_url, r.thumb.as_deref(), token, 240),
        });
    }

    let mut chapters = Vec::new();
    for mk in m.markers {
        let lower = mk.marker_type.to_ascii_lowercase();
        if lower == "intro" && mk.end_time_offset > mk.start_time_offset {
            chapters.push(ChapterDto {
                start_position_ticks: ms_to_ticks(mk.start_time_offset),
                name: Some("Intro".to_string()),
            });
            chapters.push(ChapterDto {
                start_position_ticks: ms_to_ticks(mk.end_time_offset),
                name: Some("Main".to_string()),
            });
        } else if lower == "credits" {
            chapters.push(ChapterDto {
                start_position_ticks: ms_to_ticks(mk.start_time_offset),
                name: Some("Credits".to_string()),
            });
        }
    }

    MediaItemDto {
        id: m.rating_key,
        name: m.title,
        item_type: map_plex_type(&m.item_type),
        collection_type: None,
        production_year: m.year,
        premiere_date: m.originally_available_at,
        community_rating: rating,
        critic_rating: None,
        overview: m.summary,
        official_rating: m
            .content_rating
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty()),
        genres: m.genres.into_iter().map(|g| g.tag).collect(),
        series_name: m.grandparent_title,
        series_id: m.grandparent_rating_key,
        season_id: m.parent_rating_key,
        index_number: m.index,
        parent_index_number: m.parent_index,
        run_time_ticks: duration_ticks,
        // Store pre-built absolute image URLs in primary/backdrop tags for unified mapping in emby-core.
        image_tags: poster_url.map(|u| crate::models::ImageTagsDto { primary: Some(u) }),
        backdrop_image_tags: backdrop_url.map(|u| vec![u]),
        user_data: Some(UserDataDto {
            playback_position_ticks: offset_ticks,
            played_percentage,
            played,
            is_favorite: false,
            last_played_date: None,
        }),
        media_sources,
        people,
        chapters,
        ..Default::default()
    }
}

impl EmbyClient {
    fn with_plex_headers(
        &self,
        req: reqwest::RequestBuilder,
        token: Option<&str>,
    ) -> reqwest::RequestBuilder {
        let d = self.device();
        let lower_client = d.client_name.to_ascii_lowercase();
        let platform = if lower_client.contains("macos") {
            "macOS"
        } else if lower_client.contains("ios") {
            "iOS"
        } else if lower_client.contains("tvos") {
            "tvOS"
        } else {
            "Android TV"
        };
        let req = req
            .header("Accept", "application/json")
            .header(
                "X-Plex-Product",
                crate::client::sanitize_header_value(&d.client_name),
            )
            .header(
                "X-Plex-Version",
                crate::client::sanitize_header_value(&d.app_version),
            )
            .header(
                "X-Plex-Client-Identifier",
                crate::client::sanitize_header_value(&d.device_id),
            )
            .header(
                "X-Plex-Device",
                crate::client::sanitize_header_value(&d.device_name),
            )
            .header("X-Plex-Platform", platform);
        if let Some(tok) = token.filter(|t| !t.trim().is_empty()) {
            req.header(
                "X-Plex-Token",
                crate::client::sanitize_header_value(tok.trim()),
            )
        } else {
            req
        }
    }

    pub async fn plex_start_pin(&self) -> Result<PlexPinSession, ApiError> {
        // TV clients use 4-char link codes (`strong=false`) for https://plex.tv/link entry.
        let mut url = self
            .plex_tv_base_url()?
            .join("pins")
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        url.query_pairs_mut().append_pair("strong", "false");
        let resp = self
            .with_plex_headers(self.http().post(url), None)
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
        let pin: PlexPinResponse = parse_json_response("Plex/Pins", resp).await?;
        Ok(PlexPinSession {
            pin_id: pin.id,
            code: pin.code,
            auth_url: PLEX_LINK_URL.to_string(),
            expires_in_secs: pin.expires_in.unwrap_or(900),
        })
    }

    pub async fn plex_poll_pin(&self, pin_id: u64) -> Result<Option<String>, ApiError> {
        let url = self
            .plex_tv_base_url()?
            .join(&format!("pins/{pin_id}"))
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        let resp = self
            .with_plex_headers(self.http().get(url), None)
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
        let pin: PlexPinResponse = parse_json_response("Plex/PinPoll", resp).await?;
        Ok(pin
            .auth_token
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty()))
    }

    pub async fn plex_get_account_user(
        &self,
        account_token: &str,
    ) -> Result<PlexAccountUser, ApiError> {
        let url = self
            .plex_tv_base_url()?
            .join("user")
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        let resp = self
            .with_plex_headers(
                self.http().get(url).timeout(Duration::from_secs(4)),
                Some(account_token),
            )
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
        let user: PlexUserResponse = parse_json_response("Plex/User", resp).await?;
        let raw_id = user
            .id
            .and_then(|v| match v {
                serde_json::Value::Number(n) => Some(n.to_string()),
                serde_json::Value::String(s) if !s.trim().is_empty() => Some(s.trim().to_string()),
                _ => None,
            })
            .or_else(|| {
                user.uuid
                    .map(|s| s.trim().to_string())
                    .filter(|s| !s.is_empty())
            })
            .ok_or_else(|| ApiError::Deserialize("Plex/User: missing account id".to_string()))?;
        let username = user
            .username
            .or(user.title)
            .or(user.email)
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| format!("plex-{raw_id}"));
        Ok(PlexAccountUser {
            id: raw_id,
            username,
        })
    }

    pub async fn plex_resolve_server_token(
        &self,
        account_token: &str,
        machine_identifier: &str,
    ) -> Result<Option<String>, ApiError> {
        let target_mid = machine_identifier.trim();
        if target_mid.is_empty() {
            return Ok(None);
        }
        let mut url = self
            .plex_tv_base_url()?
            .join("resources")
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        url.query_pairs_mut()
            .append_pair("includeHttps", "1")
            .append_pair("includeRelay", "1");
        let resp = self
            .with_plex_headers(
                self.http().get(url).timeout(Duration::from_secs(4)),
                Some(account_token),
            )
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
        let resources: Vec<PlexResourceDto> = parse_json_response("Plex/Resources", resp).await?;
        for res in resources {
            let is_server = res
                .provides
                .as_deref()
                .map(|p| p.split(',').any(|part| part.trim() == "server"))
                .unwrap_or(true);
            if !is_server {
                continue;
            }
            if res
                .client_identifier
                .as_deref()
                .is_some_and(|mid| mid.trim() == target_mid)
            {
                if let Some(tok) = res
                    .access_token
                    .map(|s| s.trim().to_string())
                    .filter(|s| !s.is_empty())
                {
                    return Ok(Some(tok));
                }
            }
        }
        Ok(None)
    }

    pub async fn plex_discover_servers(
        &self,
        account_token: &str,
    ) -> Result<Vec<PlexDiscoveredServerDto>, ApiError> {
        let tok = account_token.trim();
        if tok.is_empty() {
            return Ok(Vec::new());
        }
        let mut url = self
            .plex_tv_base_url()?
            .join("resources")
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        url.query_pairs_mut()
            .append_pair("includeHttps", "1")
            .append_pair("includeRelay", "1");
        let resp = self
            .with_plex_headers(
                self.http().get(url).timeout(Duration::from_secs(6)),
                Some(tok),
            )
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
        let resources: Vec<PlexResourceDto> = parse_json_response("Plex/Resources", resp).await?;
        let mut discovered = Vec::new();
        for res in resources {
            let is_server = res
                .provides
                .as_deref()
                .map(|p| p.split(',').any(|part| part.trim() == "server"))
                .unwrap_or(false);
            if !is_server {
                continue;
            }
            let mid = res.client_identifier.unwrap_or_default().trim().to_string();
            let name = res
                .name
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| "Plex Media Server".to_string());

            // Prefer non-relay local connections first, then non-relay remote, then relay
            let best_conn = res
                .connections
                .iter()
                .filter(|c| {
                    c.uri
                        .as_deref()
                        .is_some_and(|u| u.starts_with("http://") || u.starts_with("https://"))
                })
                .max_by_key(|c| {
                    let not_relay = !c.relay.unwrap_or(false);
                    let is_local = c.local.unwrap_or(false);
                    (not_relay, is_local)
                });
            if let Some(conn) = best_conn {
                if let Some(uri) = conn.uri.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
                    discovered.push(PlexDiscoveredServerDto {
                        name,
                        machine_identifier: mid,
                        preferred_uri: uri.to_string(),
                        is_local: conn.local.unwrap_or(false),
                    });
                }
            }
        }
        Ok(discovered)
    }

    pub async fn plex_get_identity(
        &self,
        base_url: &Url,
        token: Option<&str>,
    ) -> Result<PublicSystemInfo, ApiError> {
        let primary_path = if token.is_some_and(|t| !t.trim().is_empty()) {
            ""
        } else {
            "identity"
        };
        let url = base_url
            .join(primary_path)
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        let resp = self
            .with_plex_headers(self.http().get(url), token)
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
        let env: PlexEnvelope = parse_json_response("Plex/Identity", resp).await?;
        let mc = env.media_container;
        Ok(PublicSystemInfo {
            id: mc
                .machine_identifier
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| "plex-server".to_string()),
            server_name: mc
                .friendly_name
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| "Plex Media Server".to_string()),
            version: mc.version.unwrap_or_default(),
        })
    }

    /// Unauthenticated identity & latency probe: NEVER sends X-Plex-Token to unverified routes.
    pub async fn plex_probe_latency(
        &self,
        base_url: &Url,
    ) -> Result<(PublicSystemInfo, u64), ApiError> {
        let url = base_url
            .join("identity")
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        let started = Instant::now();
        let resp = self
            .with_plex_headers(self.http().get(url).timeout(Duration::from_secs(6)), None)
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
        let env: PlexEnvelope = parse_json_response("Plex/Identity", resp).await?;
        let elapsed_ms = started.elapsed().as_millis().max(1) as u64;
        let mc = env.media_container;
        Ok((
            PublicSystemInfo {
                id: mc
                    .machine_identifier
                    .filter(|s| !s.is_empty())
                    .unwrap_or_default(),
                server_name: mc
                    .friendly_name
                    .filter(|s| !s.is_empty())
                    .unwrap_or_else(|| "Plex Media Server".to_string()),
                version: mc.version.unwrap_or_default(),
            },
            elapsed_ms,
        ))
    }

    pub async fn plex_get_sections(
        &self,
        base_url: &Url,
        token: &str,
    ) -> Result<Vec<MediaItemDto>, ApiError> {
        let url = base_url
            .join("library/sections")
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        let resp = self
            .with_plex_headers(self.http().get(url), Some(token))
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
        let env: PlexEnvelope = parse_json_response("Plex/Sections", resp).await?;
        Ok(env
            .media_container
            .directories
            .into_iter()
            .filter_map(|d| {
                let col_type = map_plex_section_type(&d.dir_type)?;
                let poster = plex_build_image_url(
                    base_url,
                    d.art.as_deref().or(d.thumb.as_deref()),
                    token,
                    360,
                );
                Some(MediaItemDto {
                    id: d.key,
                    name: d.title,
                    item_type: "CollectionFolder".to_string(),
                    collection_type: Some(col_type),
                    image_tags: poster.map(|u| crate::models::ImageTagsDto { primary: Some(u) }),
                    ..Default::default()
                })
            })
            .collect())
    }

    pub async fn plex_get_continue_watching(
        &self,
        base_url: &Url,
        token: &str,
        limit: u32,
    ) -> Result<Vec<MediaItemDto>, ApiError> {
        let clamped = limit.clamp(1, 30);
        let mut url = base_url
            .join("hubs/continueWatching")
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        url.query_pairs_mut()
            .append_pair("X-Plex-Container-Start", "0")
            .append_pair("X-Plex-Container-Size", &clamped.to_string());
        let resp = self
            .with_plex_headers(self.http().get(url), Some(token))
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;

        let items = if resp.status().is_success() {
            let env: PlexEnvelope = parse_json_response("Plex/ContinueWatching", resp).await?;
            let mut list = env.media_container.metadata;
            if list.is_empty() {
                for hub in env.media_container.hubs {
                    list.extend(hub.metadata);
                }
            }
            list
        } else {
            let mut fallback = base_url
                .join("library/onDeck")
                .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
            fallback
                .query_pairs_mut()
                .append_pair("X-Plex-Container-Start", "0")
                .append_pair("X-Plex-Container-Size", &clamped.to_string());
            let fb_resp = self
                .with_plex_headers(self.http().get(fallback), Some(token))
                .send()
                .await
                .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
            let env: PlexEnvelope = parse_json_response("Plex/OnDeck", fb_resp).await?;
            env.media_container.metadata
        };

        Ok(items
            .into_iter()
            .take(clamped as usize)
            .map(|m| map_plex_metadata_to_dto(base_url, token, m))
            .collect())
    }

    pub async fn plex_get_section_recent(
        &self,
        base_url: &Url,
        token: &str,
        section_key: &str,
        limit: u32,
    ) -> Result<Vec<MediaItemDto>, ApiError> {
        let clamped = limit.clamp(1, 40);
        let mut url = base_url
            .join(&format!("library/sections/{section_key}/recentlyAdded"))
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        url.query_pairs_mut()
            .append_pair("X-Plex-Container-Start", "0")
            .append_pair("X-Plex-Container-Size", &clamped.to_string());
        let resp = self
            .with_plex_headers(self.http().get(url), Some(token))
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
        let env: PlexEnvelope = parse_json_response("Plex/RecentlyAdded", resp).await?;
        Ok(env
            .media_container
            .metadata
            .into_iter()
            .map(|m| map_plex_metadata_to_dto(base_url, token, m))
            .collect())
    }

    #[allow(clippy::too_many_arguments)]
    pub async fn plex_get_section_items(
        &self,
        base_url: &Url,
        token: &str,
        section_key: &str,
        start_index: u32,
        limit: u32,
        sort_by: Option<&str>,
        sort_order: Option<&str>,
        filters: Option<&str>,
        min_year: Option<u32>,
        max_year: Option<u32>,
    ) -> Result<ItemsResponse, ApiError> {
        let clamped = limit.clamp(1, 60);
        let mut url = base_url
            .join(&format!("library/sections/{section_key}/all"))
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        let plex_sort_field = match sort_by.unwrap_or("") {
            s if s.contains("CommunityRating") => "audienceRating",
            s if s.contains("ProductionYear") => "year",
            s if s.contains("DatePlayed") => "lastViewedAt",
            s if s.starts_with("SortName") => "titleSort",
            _ => "addedAt",
        };
        let plex_dir = if sort_order.is_some_and(|o| o.eq_ignore_ascii_case("Ascending")) {
            "asc"
        } else {
            "desc"
        };
        {
            let mut q = url.query_pairs_mut();
            q.append_pair("X-Plex-Container-Start", &start_index.to_string())
                .append_pair("X-Plex-Container-Size", &clamped.to_string())
                .append_pair("sort", &format!("{plex_sort_field}:{plex_dir}"));
            if let Some(f) = filters {
                if f.contains("IsUnplayed") {
                    q.append_pair("unwatched", "1");
                }
            }
        }
        // Append PMS comparison operators unescaped (`year>=` / `year<=`) for broad PMS compatibility.
        let mut extra_filters = Vec::new();
        if let Some(y) = min_year {
            extra_filters.push(format!("year>={y}"));
        }
        if let Some(y) = max_year {
            extra_filters.push(format!("year<={y}"));
        }
        if !extra_filters.is_empty() {
            let joined = match url.query() {
                Some(existing) if !existing.is_empty() => {
                    format!("{existing}&{}", extra_filters.join("&"))
                }
                _ => extra_filters.join("&"),
            };
            url.set_query(Some(&joined));
        }
        let resp = self
            .with_plex_headers(self.http().get(url), Some(token))
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
        let env: PlexEnvelope = parse_json_response("Plex/SectionItems", resp).await?;
        let total = env
            .media_container
            .total_size
            .or(env.media_container.size)
            .unwrap_or(env.media_container.metadata.len() as u32);
        let items = env
            .media_container
            .metadata
            .into_iter()
            .map(|m| map_plex_metadata_to_dto(base_url, token, m))
            .collect();
        Ok(ItemsResponse {
            items,
            total_record_count: total,
        })
    }

    pub async fn plex_get_metadata(
        &self,
        base_url: &Url,
        token: &str,
        rating_key: &str,
    ) -> Result<MediaItemDto, ApiError> {
        let mut url = base_url
            .join(&format!("library/metadata/{rating_key}"))
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        url.query_pairs_mut()
            .append_pair("includeMarkers", "1")
            .append_pair("includeChapters", "1");
        let resp = self
            .with_plex_headers(self.http().get(url), Some(token))
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
        let env: PlexEnvelope = parse_json_response("Plex/Metadata", resp).await?;
        let first = env
            .media_container
            .metadata
            .into_iter()
            .next()
            .ok_or_else(|| ApiError::Deserialize("Plex metadata not found".to_string()))?;
        Ok(map_plex_metadata_to_dto(base_url, token, first))
    }

    pub async fn plex_get_children(
        &self,
        base_url: &Url,
        token: &str,
        rating_key: &str,
    ) -> Result<Vec<MediaItemDto>, ApiError> {
        let url = base_url
            .join(&format!("library/metadata/{rating_key}/children"))
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        let resp = self
            .with_plex_headers(self.http().get(url), Some(token))
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
        let env: PlexEnvelope = parse_json_response("Plex/Children", resp).await?;
        Ok(env
            .media_container
            .metadata
            .into_iter()
            .map(|m| map_plex_metadata_to_dto(base_url, token, m))
            .collect())
    }

    pub async fn plex_search(
        &self,
        base_url: &Url,
        token: &str,
        keyword: &str,
        limit: u32,
        include_item_types: Option<&str>,
    ) -> Result<Vec<MediaItemDto>, ApiError> {
        let trimmed = keyword.trim();
        if trimmed.is_empty() {
            return Ok(Vec::new());
        }
        let clamped = limit.clamp(1, 40);
        let mut url = base_url
            .join("hubs/search")
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        url.query_pairs_mut()
            .append_pair("query", trimmed)
            .append_pair("limit", &clamped.to_string());
        let resp = self
            .with_plex_headers(self.http().get(url), Some(token))
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
        let env: PlexEnvelope = parse_json_response("Plex/Search", resp).await?;
        let want_movies = include_item_types.is_none_or(|t| t.contains("Movie"));
        let want_series = include_item_types.is_none_or(|t| t.contains("Series"));
        let mut out = Vec::new();
        for hub in env.media_container.hubs {
            for meta in hub.metadata {
                let kind = meta.item_type.to_ascii_lowercase();
                if (kind == "movie" && want_movies) || (kind == "show" && want_series) {
                    out.push(map_plex_metadata_to_dto(base_url, token, meta));
                }
            }
        }
        out.truncate(clamped as usize);
        Ok(out)
    }

    pub async fn plex_resolve_playback(
        &self,
        base_url: &Url,
        token: &str,
        rating_key: &str,
    ) -> Result<(MediaItemDto, PlaybackInfoResponse), ApiError> {
        let detail = self.plex_get_metadata(base_url, token, rating_key).await?;
        let pb = PlaybackInfoResponse {
            play_session_id: next_plex_session_id(rating_key),
            media_sources: detail.media_sources.clone(),
        };
        Ok((detail, pb))
    }

    pub async fn plex_report_timeline(
        &self,
        base_url: &Url,
        token: &str,
        rating_key: &str,
        state: &str,
        position_ms: u64,
        duration_ms: Option<u64>,
    ) -> Result<(), ApiError> {
        let mut url = base_url
            .join(":/timeline")
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        {
            let mut q = url.query_pairs_mut();
            q.append_pair("ratingKey", rating_key)
                .append_pair("key", &format!("/library/metadata/{rating_key}"))
                .append_pair("state", state)
                .append_pair("time", &position_ms.to_string());
            if let Some(dur) = duration_ms.filter(|&d| d > 0) {
                q.append_pair("duration", &dur.to_string());
            }
        }
        let resp = self
            .with_plex_headers(self.http().get(url), Some(token))
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
        ensure_empty_or_ok_response(resp).await
    }

    pub async fn plex_set_played(
        &self,
        base_url: &Url,
        token: &str,
        rating_key: &str,
        played: bool,
    ) -> Result<(), ApiError> {
        let endpoint = if played { ":/scrobble" } else { ":/unscrobble" };
        let mut url = base_url
            .join(endpoint)
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        url.query_pairs_mut()
            .append_pair("identifier", "com.plexapp.plugins.library")
            .append_pair("key", rating_key);
        let resp = self
            .with_plex_headers(self.http().get(url), Some(token))
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
        ensure_empty_or_ok_response(resp).await
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::client::{normalize_base_url, DeviceHeaderInfo};
    use axum::{
        extract::RawQuery,
        http::{HeaderMap, StatusCode},
        routing::get,
        Json, Router,
    };
    use tokio::net::TcpListener;

    fn sample_device() -> DeviceHeaderInfo {
        DeviceHeaderInfo {
            client_name: "Frama".into(),
            device_name: "Sony 75X9500H".into(),
            device_id: "sony-plex-1".into(),
            app_version: "1.0.0".into(),
        }
    }

    #[tokio::test]
    async fn plex_full_browse_playback_and_timeline_flow() {
        let app = Router::new()
            .without_v07_checks()
            .route(
                "/",
                get(|headers: HeaderMap| async move {
                    assert_eq!(
                        headers.get("X-Plex-Token").and_then(|v| v.to_str().ok()),
                        Some("plex-tok-123")
                    );
                    Json(serde_json::json!({
                        "MediaContainer": {
                            "friendlyName": "LivingRoom Plex",
                            "machineIdentifier": "plex-mid-99",
                            "version": "1.41.3"
                        }
                    }))
                }),
            )
            .route(
                "/library/sections",
                get(|| async {
                    Json(serde_json::json!({
                        "MediaContainer": {
                            "Directory": [
                                { "key": "1", "title": "4K Movies", "type": "movie", "art": "/library/sections/1/art" },
                                { "key": "2", "title": "TV Shows", "type": "show" }
                            ]
                        }
                    }))
                }),
            )
            .route(
                "/hubs/continueWatching",
                get(|| async {
                    Json(serde_json::json!({
                        "MediaContainer": {
                            "Hub": [{
                                "hubIdentifier": "continueWatching",
                                "Metadata": [{
                                    "ratingKey": "501",
                                    "title": "Dune: Part Two",
                                    "type": "movie",
                                    "year": 2024,
                                    "audienceRating": 8.8,
                                    "duration": 6000000,
                                    "viewOffset": 1200000,
                                    "thumb": "/library/metadata/501/thumb/1"
                                }]
                            }]
                        }
                    }))
                }),
            )
            .route(
                "/library/sections/1/all",
                get(|RawQuery(q): RawQuery| async move {
                    let query = q.unwrap_or_default();
                    assert!(query.contains("sort=audienceRating%3Adesc") || query.contains("sort=audienceRating:desc"));
                    assert!(query.contains("unwatched=1"));
                    Json(serde_json::json!({
                        "MediaContainer": {
                            "totalSize": 1,
                            "Metadata": [{
                                "ratingKey": "501",
                                "title": "Dune: Part Two",
                                "type": "movie",
                                "year": 2024,
                                "audienceRating": 8.8,
                                "thumb": "/library/metadata/501/thumb/1"
                            }]
                        }
                    }))
                }),
            )
            .route(
                "/library/metadata/501",
                get(|| async {
                    Json(serde_json::json!({
                        "MediaContainer": {
                            "Metadata": [{
                                "ratingKey": "501",
                                "title": "Dune: Part Two",
                                "type": "movie",
                                "year": 2024,
                                "audienceRating": 8.8,
                                "duration": 6000000,
                                "viewOffset": 1200000,
                                "Marker": [
                                    { "type": "intro", "startTimeOffset": 30000, "endTimeOffset": 110000 }
                                ],
                                "Media": [{
                                    "id": 900,
                                    "videoResolution": "4k",
                                    "container": "mkv",
                                    "bitrate": 52000,
                                    "duration": 6000000,
                                    "Part": [{
                                        "id": 901,
                                        "key": "/library/parts/901/file.mkv",
                                        "container": "mkv",
                                        "Stream": [
                                            { "id": 1, "streamType": 1, "codec": "hevc", "width": 3840, "height": 2160, "DOVIPresent": true },
                                            { "id": 2, "streamType": 2, "codec": "truehd", "languageCode": "eng", "channels": 8, "default": true },
                                            { "id": 3, "streamType": 3, "codec": "srt", "languageCode": "zho", "displayTitle": "简体中文", "key": "/library/streams/3" }
                                        ]
                                    }]
                                }]
                            }]
                        }
                    }))
                }),
            )
            .route(
                "/:/timeline",
                get(|RawQuery(q): RawQuery| async move {
                    let query = q.unwrap_or_default();
                    assert!(query.contains("ratingKey=501"));
                    assert!(query.contains("state=stopped"));
                    assert!(query.contains("time=2400000"));
                    StatusCode::OK
                }),
            );

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });

        let client = EmbyClient::new(sample_device()).unwrap();
        let base = normalize_base_url(&format!("http://{addr}")).unwrap();

        let id = client
            .plex_get_identity(&base, Some("plex-tok-123"))
            .await
            .unwrap();
        assert_eq!(id.server_name, "LivingRoom Plex");
        assert_eq!(id.id, "plex-mid-99");

        let sections = client
            .plex_get_sections(&base, "plex-tok-123")
            .await
            .unwrap();
        assert_eq!(sections.len(), 2);

        let cw = client
            .plex_get_continue_watching(&base, "plex-tok-123", 10)
            .await
            .unwrap();
        assert_eq!(cw.len(), 1);
        assert_eq!(cw[0].community_rating, Some(8.8));
        let cw_img = cw[0]
            .image_tags
            .as_ref()
            .unwrap()
            .primary
            .as_deref()
            .unwrap();
        assert!(cw_img.contains("width=360"));
        assert!(
            !cw_img.contains("plex-tok-123"),
            "Plex artwork URL MUST NOT embed plaintext X-Plex-Token in query"
        );

        let paged = client
            .plex_get_section_items(
                &base,
                "plex-tok-123",
                "1",
                0,
                36,
                Some("CommunityRating"),
                Some("Descending"),
                Some("IsUnplayed"),
                Some(2020),
                Some(2025),
            )
            .await
            .unwrap();
        assert_eq!(paged.total_record_count, 1);

        let (detail, pb) = client
            .plex_resolve_playback(&base, "plex-tok-123", "501")
            .await
            .unwrap();
        let (_, pb_second) = client
            .plex_resolve_playback(&base, "plex-tok-123", "501")
            .await
            .unwrap();
        assert_ne!(
            pb.play_session_id, pb_second.play_session_id,
            "Each Plex playback resolution must allocate a unique play_session_id"
        );
        assert_eq!(detail.chapters.len(), 2);
        assert_eq!(pb.media_sources.len(), 1);
        let stream_url = pb.media_sources[0].direct_stream_url.as_deref().unwrap();
        assert!(stream_url.contains("/library/parts/901/file.mkv"));
        assert!(
            !stream_url.contains("plex-tok-123"),
            "Plex direct URL MUST NOT embed plaintext X-Plex-Token in query"
        );
        assert!(pb.media_sources[0].media_streams[2].is_external);

        client
            .plex_report_timeline(
                &base,
                "plex-tok-123",
                "501",
                "stopped",
                2_400_000,
                Some(6_000_000),
            )
            .await
            .unwrap();
    }

    #[tokio::test]
    async fn plex_pin_uses_4_char_mode_probe_is_tokenless_and_discovers_user_and_server_token() {
        use std::sync::atomic::{AtomicBool, Ordering};
        use std::sync::Arc;

        let saw_token_on_probe = Arc::new(AtomicBool::new(false));
        let probe_flag = Arc::clone(&saw_token_on_probe);
        let saw_strong_false = Arc::new(AtomicBool::new(false));
        let strong_flag = Arc::clone(&saw_strong_false);

        let plex_tv_app = Router::new()
            .route(
                "/api/v2/pins",
                axum::routing::post(move |axum::extract::RawQuery(q): axum::extract::RawQuery| {
                    let f = Arc::clone(&strong_flag);
                    async move {
                        if q.as_deref().unwrap_or("").contains("strong=false") {
                            f.store(true, Ordering::SeqCst);
                        }
                        Json(serde_json::json!({
                            "id": 778899,
                            "code": "ABCD",
                            "expiresIn": 900
                        }))
                    }
                }),
            )
            .route(
                "/api/v2/user",
                get(|headers: HeaderMap| async move {
                    assert_eq!(
                        headers.get("x-plex-token").and_then(|v| v.to_str().ok()),
                        Some("acct-tok-1")
                    );
                    Json(serde_json::json!({
                        "id": 424242,
                        "username": "cinema_owner"
                    }))
                }),
            )
            .route(
                "/api/v2/resources",
                get(|headers: HeaderMap| async move {
                    assert_eq!(
                        headers.get("x-plex-token").and_then(|v| v.to_str().ok()),
                        Some("acct-tok-1")
                    );
                    Json(serde_json::json!([
                        {
                            "clientIdentifier": "other-mid",
                            "accessToken": "other-server-tok",
                            "provides": "server"
                        },
                        {
                            "clientIdentifier": "pms-mid-target",
                            "accessToken": "pms-scoped-secret-tok",
                            "provides": "server"
                        }
                    ]))
                }),
            );

        let pms_app = Router::new().route(
            "/identity",
            get(move |headers: HeaderMap| {
                let f = Arc::clone(&probe_flag);
                async move {
                    if headers.contains_key("x-plex-token") {
                        f.store(true, Ordering::SeqCst);
                    }
                    Json(serde_json::json!({
                        "MediaContainer": {
                            "machineIdentifier": "pms-mid-target",
                            "friendlyName": "LivingRoom Plex",
                            "version": "1.41.0"
                        }
                    }))
                }
            }),
        );

        let l_tv = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr_tv = l_tv.local_addr().unwrap();
        tokio::spawn(async move { axum::serve(l_tv, plex_tv_app).await.unwrap() });

        let l_pms = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr_pms = l_pms.local_addr().unwrap();
        tokio::spawn(async move { axum::serve(l_pms, pms_app).await.unwrap() });

        let tv_base = Url::parse(&format!("http://{addr_tv}/api/v2/")).unwrap();
        let client = EmbyClient::new(sample_device())
            .unwrap()
            .with_plex_tv_base(tv_base);

        let pin = client.plex_start_pin().await.unwrap();
        assert!(saw_strong_false.load(Ordering::SeqCst));
        assert_eq!(pin.code, "ABCD");
        assert_eq!(pin.auth_url, "https://plex.tv/link");

        let pms_base = normalize_base_url(&format!("http://{addr_pms}")).unwrap();
        let (info, rtt) = client.plex_probe_latency(&pms_base).await.unwrap();
        assert!(!saw_token_on_probe.load(Ordering::SeqCst));
        assert_eq!(info.id, "pms-mid-target");
        assert!(rtt >= 1);

        let user = client.plex_get_account_user("acct-tok-1").await.unwrap();
        assert_eq!(user.id, "424242");
        assert_eq!(user.username, "cinema_owner");

        let scoped_tok = client
            .plex_resolve_server_token("acct-tok-1", "pms-mid-target")
            .await
            .unwrap();
        assert_eq!(scoped_tok.as_deref(), Some("pms-scoped-secret-tok"));
        assert_ne!(
            plex_token_fingerprint("tok-a"),
            plex_token_fingerprint("tok-b")
        );
    }

    #[test]
    fn plex_url_builders_strip_same_origin_tokens_and_preserve_cross_origin() {
        let base = Url::parse("http://pms.local:32400/").unwrap();
        let sub = plex_build_direct_url(
            &base,
            "/library/streams/3?X-Plex-Token=SECRET_TOK&keep=1",
            "SECRET_TOK",
        )
        .unwrap();
        assert!(!sub.contains("SECRET_TOK"));
        assert!(!sub.to_ascii_lowercase().contains("x-plex-token"));
        assert!(sub.contains("keep=1"));

        let img = plex_build_image_url(
            &base,
            Some("/library/metadata/9/thumb/1?X-Plex-Token=SECRET_TOK&t=99"),
            "SECRET_TOK",
            360,
        )
        .unwrap();
        assert!(!img.contains("SECRET_TOK"));
        assert!(!img.to_ascii_lowercase().contains("x-plex-token"));
        assert!(img.contains("width=360"));

        // Cross-origin pre-signed CDN URL must retain its own query parameters.
        let cdn = plex_build_direct_url(
            &base,
            "https://cdn.example.invalid/file.mkv?X-Plex-Token=CDN_PRESIGNED",
            "SECRET_TOK",
        )
        .unwrap();
        assert!(cdn.contains("CDN_PRESIGNED"));

        // Reverse-proxy subpath deployment: `/plex/` must stay on outer transcode endpoint ONLY
        // and NEVER be prepended onto the inner PMS `url=` parameter.
        let proxy_base = Url::parse("https://example.invalid/plex/").unwrap();
        let proxied_img = plex_build_image_url(
            &proxy_base,
            Some("/library/metadata/9/thumb/1?X-Plex-Token=SECRET_TOK&t=42"),
            "SECRET_TOK",
            360,
        )
        .unwrap();
        let parsed_proxied = Url::parse(&proxied_img).unwrap();
        assert_eq!(parsed_proxied.path(), "/plex/photo/:/transcode");
        let inner_url = parsed_proxied
            .query_pairs()
            .find(|(k, _)| k == "url")
            .map(|(_, v)| v.into_owned())
            .unwrap();
        assert_eq!(inner_url, "/library/metadata/9/thumb/1?t=42");

        // Nested `/photo/:/transcode?url=...` carrying an encoded token must be stripped too.
        let nested_img = plex_build_image_url(
            &proxy_base,
            Some(
                "/photo/:/transcode?url=%2Flibrary%2Fthumb%3FX-Plex-Token%3DSECRET_NESTED%26t%3D5",
            ),
            "SECRET_NESTED",
            360,
        )
        .unwrap();
        assert!(!nested_img.contains("SECRET_NESTED"));
        let parsed_nested = Url::parse(&nested_img).unwrap();
        let decoded_outer_url = parsed_nested
            .query_pairs()
            .find(|(k, _)| k == "url")
            .map(|(_, v)| v.into_owned())
            .unwrap();
        assert!(!decoded_outer_url.contains("SECRET_NESTED"));
        assert!(decoded_outer_url.starts_with("/photo/:/transcode?url="));
    }
}
