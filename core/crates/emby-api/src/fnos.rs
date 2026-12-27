use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use md5::{Digest as Md5Digest, Md5};
use rand::RngCore;
use serde::{Deserialize, Serialize};
use sha2::Sha256;
use url::Url;

use crate::client::{normalize_base_url, parse_json_response, redact_sensitive_text, EmbyClient};
use crate::error::ApiError;
use crate::models::{
    is_hls_stream_url, ms_to_ticks, strip_same_origin_url_credentials, ImageTagsDto, ItemsResponse,
    MediaItemDto, MediaSourceDto, MediaStreamDto, PersonDto, PlaybackInfoResponse,
    PublicSystemInfo, UserDataDto,
};

// Note: fnOS (Feiniu NAS) does not publish a formal public third-party API spec.
// The constants below are the standard web-client (`trimemedia-web`) protocol identifiers
// and request-signing salt widely documented across open-source fnOS clients (not user credentials).
const FNOS_CLIENT_KIND: &str = "web";
pub const FNOS_CLIENT_VERSION: &str = "640";
const FNOS_DEFAULT_APP_NAME: &str = "trimemedia-web";
const FNOS_DEFAULT_SECRET: &str = "trimemedia-web";
const FNOS_AUTHX_PREFIX: &str = "NDzZTVxnRKP8Z0jXg1VAMonaG8akvh";
const FNOS_AUTHX_API_KEY: &str = "16CCEB3D-AB42-077D-36A1-F355324E4237";

#[derive(Debug, Clone)]
pub struct FnOsLoginResult {
    pub token: String,
    pub user_id: String,
    pub username: String,
    pub secret: String,
    pub server_id: String,
    pub server_name: String,
    pub resolved_base_url: String,
}

#[derive(Debug, Default, Deserialize)]
struct FnOsEnvelope<T> {
    #[serde(default)]
    code: i64,
    #[serde(default)]
    msg: Option<String>,
    #[serde(default)]
    data: Option<T>,
}

#[derive(Debug, Default, Deserialize)]
struct FnOsVersionData {
    #[serde(default)]
    version: Option<String>,
    #[serde(default)]
    server_name: Option<String>,
    #[serde(default)]
    name: Option<String>,
    #[serde(default)]
    guid: Option<String>,
    #[serde(default)]
    machine_id: Option<String>,
}

#[derive(Debug, Default, Deserialize)]
struct FnOsLoginData {
    #[serde(default)]
    token: Option<String>,
    #[serde(default)]
    access_token: Option<String>,
    #[serde(default)]
    secret: Option<String>,
    #[serde(default)]
    user_guid: Option<String>,
    #[serde(default)]
    guid: Option<String>,
    #[serde(default)]
    username: Option<String>,
}

#[derive(Debug, Default, Deserialize)]
struct FnOsUserInfoData {
    #[serde(default)]
    guid: Option<String>,
    #[serde(default)]
    username: Option<String>,
}

#[derive(Debug, Default, Deserialize)]
struct FnOsServerInfoData {
    #[serde(default)]
    guid: Option<String>,
    #[serde(default)]
    name: Option<String>,
}

#[derive(Debug, Default, Deserialize)]
struct FnOsLibraryDto {
    #[serde(default)]
    guid: String,
    #[serde(default)]
    name: String,
    #[serde(default)]
    title: Option<String>,
    #[serde(default)]
    category: Option<String>,
    #[serde(default)]
    poster: Option<String>,
    #[serde(default)]
    posters: Vec<String>,
}

#[derive(Debug, Default, Deserialize)]
struct FnOsPagedList<T> {
    #[serde(default)]
    total: Option<u32>,
    #[serde(default)]
    list: Vec<T>,
}

#[derive(Debug, Default, Deserialize)]
struct FnOsPersonDto {
    #[serde(default)]
    guid: String,
    #[serde(default)]
    person_guid: Option<String>,
    #[serde(default)]
    name: String,
    #[serde(default)]
    role: Option<String>,
    #[serde(default)]
    job: Option<String>,
    #[serde(default)]
    avatar: Option<String>,
    #[serde(default)]
    profile_path: Option<String>,
}

#[derive(Debug, Default, Deserialize)]
struct FnOsItemDto {
    #[serde(default)]
    guid: String,
    #[serde(default)]
    title: String,
    #[serde(default)]
    tv_title: Option<String>,
    #[serde(rename = "type", default)]
    item_type: String,
    #[serde(default)]
    overview: Option<String>,
    #[serde(default)]
    content_rating: Option<String>,
    #[serde(default)]
    official_rating: Option<String>,
    #[serde(default)]
    certification: Option<String>,
    #[serde(default)]
    poster: Option<String>,
    #[serde(default)]
    posters: Option<serde_json::Value>,
    #[serde(default)]
    poster_path: Option<String>,
    #[serde(default)]
    tv_poster: Option<String>,
    #[serde(default)]
    parent_poster: Option<String>,
    #[serde(default)]
    season_poster: Option<String>,
    #[serde(default)]
    episode_poster: Option<String>,
    #[serde(default)]
    cover: Option<String>,
    #[serde(default)]
    thumb: Option<String>,
    #[serde(default)]
    still: Option<String>,
    #[serde(default)]
    still_path: Option<String>,
    #[serde(default)]
    backdrop: Option<String>,
    #[serde(default)]
    backdrops: Option<serde_json::Value>,
    #[serde(default)]
    backdrop_path: Option<String>,
    #[serde(default)]
    vote_average: Option<serde_json::Value>,
    #[serde(default)]
    douban_score: Option<serde_json::Value>,
    #[serde(default)]
    douban_rating: Option<serde_json::Value>,
    #[serde(default)]
    imdb_score: Option<serde_json::Value>,
    #[serde(default)]
    imdb_rating: Option<serde_json::Value>,
    #[serde(default)]
    tmdb_score: Option<serde_json::Value>,
    #[serde(default)]
    tmdb_rating: Option<serde_json::Value>,
    #[serde(default)]
    community_rating: Option<serde_json::Value>,
    #[serde(default)]
    average: Option<serde_json::Value>,
    #[serde(default)]
    vote: Option<serde_json::Value>,
    #[serde(default)]
    rate: Option<serde_json::Value>,
    #[serde(default)]
    score: Option<serde_json::Value>,
    #[serde(default)]
    rating: Option<serde_json::Value>,
    #[serde(default)]
    ratings: Option<serde_json::Value>,
    #[serde(default)]
    release_date: Option<String>,
    #[serde(default)]
    air_date: Option<String>,
    #[serde(default)]
    year: Option<serde_json::Value>,
    #[serde(default)]
    duration: Option<serde_json::Value>, // seconds in fnOS (int, float, or numeric string)
    #[serde(default)]
    runtime: Option<serde_json::Value>, // minutes in fnOS item detail / list
    #[serde(default)]
    ts: Option<serde_json::Value>, // watched seconds in fnOS
    #[serde(default)]
    watched: Option<serde_json::Value>,
    #[serde(default)]
    is_watched: Option<serde_json::Value>,
    #[serde(default)]
    favorite: Option<serde_json::Value>,
    #[serde(default)]
    is_favorite: Option<serde_json::Value>,
    #[serde(default)]
    tv_guid: Option<String>,
    #[serde(default)]
    series_guid: Option<String>,
    #[serde(default)]
    season_guid: Option<String>,
    #[serde(default)]
    ancestor_guid: Option<String>,
    #[serde(default)]
    parent_guid: Option<String>,
    #[serde(default)]
    season_number: Option<serde_json::Value>,
    #[serde(default)]
    episode_number: Option<serde_json::Value>,
    #[serde(default)]
    genres: Option<Vec<serde_json::Value>>,
    #[serde(default)]
    actors: Option<Vec<FnOsPersonDto>>,
    #[serde(default)]
    directors: Option<Vec<FnOsPersonDto>>,
    #[serde(default)]
    media_guid: Option<String>,
}

#[derive(Debug, Default, Deserialize)]
struct FnOsPlayInfoData {
    #[serde(default)]
    guid: Option<String>,
    #[serde(default)]
    media_guid: Option<String>,
    #[serde(default)]
    video_guid: Option<String>,
    #[serde(default)]
    audio_guid: Option<String>,
    #[serde(default)]
    subtitle_guid: Option<String>,
    #[serde(default)]
    play_link: Option<String>,
    #[serde(default)]
    hls_url: Option<String>,
    #[serde(default)]
    m3u8: Option<String>,
    #[serde(default)]
    url: Option<String>,
    #[serde(default)]
    duration: Option<serde_json::Value>,
    #[serde(default)]
    files: Vec<FnOsFileDto>,
    #[serde(default)]
    video_streams: Vec<FnOsStreamDto>,
    #[serde(default)]
    audio_streams: Vec<FnOsStreamDto>,
    #[serde(default)]
    subtitle_streams: Vec<FnOsStreamDto>,
}

#[derive(Debug, Default, Deserialize)]
struct FnOsPlayStreamData {
    #[serde(default)]
    play_link: Option<String>,
    #[serde(default)]
    hls_url: Option<String>,
    #[serde(default)]
    m3u8: Option<String>,
    #[serde(default)]
    stream_url: Option<String>,
    #[serde(default)]
    url: Option<String>,
}

#[derive(Debug, Default, Deserialize)]
struct FnOsStreamListData {
    #[serde(default)]
    files: Vec<FnOsFileDto>,
    #[serde(default)]
    video_streams: Vec<FnOsStreamDto>,
    #[serde(default)]
    audio_streams: Vec<FnOsStreamDto>,
    #[serde(default)]
    subtitle_streams: Vec<FnOsStreamDto>,
}

#[derive(Debug, Default, Deserialize)]
struct FnOsFileDto {
    #[serde(default)]
    guid: String,
    #[serde(default)]
    path: Option<String>,
    #[serde(default)]
    file_name: Option<String>,
    #[serde(default)]
    name: Option<String>,
    #[serde(default)]
    container: Option<String>,
    #[serde(default)]
    format: Option<String>,
    #[serde(default)]
    ext: Option<String>,
    #[serde(default)]
    size: Option<u64>,
}

#[derive(Debug, Default, Deserialize)]
struct FnOsStreamDto {
    #[serde(default)]
    guid: String,
    #[serde(default)]
    media_guid: Option<String>,
    #[serde(default)]
    index: Option<u32>,
    #[serde(default)]
    codec_name: Option<String>,
    #[serde(default)]
    language: Option<String>,
    #[serde(default)]
    title: Option<String>,
    #[serde(default)]
    channels: Option<u32>,
    #[serde(default)]
    width: Option<u32>,
    #[serde(default)]
    height: Option<u32>,
    #[serde(default)]
    bps: Option<u64>,
    #[serde(default)]
    duration: Option<serde_json::Value>,
    #[serde(default)]
    color_range_type: Option<String>,
    #[serde(default)]
    is_default: Option<serde_json::Value>,
    #[serde(default)]
    is_external: Option<serde_json::Value>,
    #[serde(default)]
    format: Option<String>,
}

pub fn fnos_sha256_hex(input: &str) -> String {
    let mut hasher = Sha256::new();
    hasher.update(input.as_bytes());
    let out = hasher.finalize();
    out.iter().map(|b| format!("{b:02x}")).collect()
}

pub fn fnos_md5_hex(input: &str) -> String {
    let mut hasher = Md5::new();
    hasher.update(input.as_bytes());
    let out = hasher.finalize();
    out.iter().map(|b| format!("{b:02x}")).collect()
}

/// Build the fnOS 0.9.x `authx` dynamic request signature header:
/// `nonce={nonce}&timestamp={ts}&sign={md5(prefix_pathname_nonce_ts_md5(payload)_apiKey)}`
/// where `payload` is the sorted query string for GET or the raw JSON body for POST/PUT/DELETE.
pub fn fnos_build_authx_header(
    _secret: &str,
    pathname: &str,
    payload: &str,
    nonce: &str,
    timestamp_ms: u64,
) -> String {
    let payload_hash = fnos_md5_hex(payload);
    let ts_str = timestamp_ms.to_string();
    let material = [
        FNOS_AUTHX_PREFIX,
        pathname,
        nonce,
        &ts_str,
        &payload_hash,
        FNOS_AUTHX_API_KEY,
    ]
    .join("_");
    let sign = fnos_md5_hex(&material);
    format!("nonce={nonce}&timestamp={ts_str}&sign={sign}")
}

pub fn fnos_sorted_query_material(url: &Url) -> String {
    let mut pairs: Vec<(String, String)> = url
        .query_pairs()
        .filter(|(_, v)| v != "undefined" && v != "null")
        .map(|(k, v)| (k.into_owned(), v.into_owned()))
        .collect();
    if pairs.is_empty() {
        return String::new();
    }
    pairs.sort_by(|a, b| a.0.cmp(&b.0));
    pairs
        .into_iter()
        .map(|(k, v)| format!("{k}={v}"))
        .collect::<Vec<_>>()
        .join("&")
}

fn generate_nonce() -> String {
    let mut bytes = [0u8; 4];
    rand::thread_rng().fill_bytes(&mut bytes);
    let val = 100_000 + (u32::from_be_bytes(bytes) % 900_000);
    val.to_string()
}

fn now_epoch_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

fn normalize_fnos_rating(v: f32) -> Option<f32> {
    if !v.is_finite() || v <= 0.0 {
        return None;
    }
    if v > 10.0 && v <= 100.0 {
        Some(v / 10.0)
    } else if v <= 10.0 {
        Some(v)
    } else {
        None
    }
}

fn parse_flexible_f32(val: Option<&serde_json::Value>) -> Option<f32> {
    match val {
        Some(serde_json::Value::Number(n)) => {
            n.as_f64().and_then(|f| normalize_fnos_rating(f as f32))
        }
        Some(serde_json::Value::String(s)) => {
            let cleaned = s.trim().trim_end_matches('分').trim();
            cleaned.parse::<f32>().ok().and_then(normalize_fnos_rating)
        }
        Some(serde_json::Value::Object(map)) => {
            for key in [
                "vote_average",
                "douban",
                "douban_score",
                "tmdb",
                "tmdb_score",
                "imdb",
                "imdb_score",
                "score",
                "rating",
                "value",
            ] {
                if let Some(found) = parse_flexible_f32(map.get(key)) {
                    return Some(found);
                }
            }
            map.values().find_map(|v| parse_flexible_f32(Some(v)))
        }
        _ => None,
    }
}

fn parse_flexible_bool(val: Option<&serde_json::Value>) -> bool {
    match val {
        Some(serde_json::Value::Bool(b)) => *b,
        Some(serde_json::Value::Number(n)) => n.as_i64().unwrap_or(0) != 0,
        Some(serde_json::Value::String(s)) => {
            matches!(s.trim().to_ascii_lowercase().as_str(), "1" | "true")
        }
        _ => false,
    }
}

pub fn fnos_build_image_url(base_url: &Url, path: Option<&str>, max_width: u32) -> Option<String> {
    let trimmed = path?.trim();
    if trimmed.is_empty() {
        return None;
    }
    let clamped = max_width.clamp(120, 1280);
    if trimmed.starts_with("http://") || trimmed.starts_with("https://") {
        let mut parsed = Url::parse(trimmed).ok()?;
        strip_same_origin_url_credentials(base_url, &mut parsed);
        if crate::models::is_same_origin(base_url, &parsed) {
            let existing_pairs: Vec<(String, String)> = parsed
                .query_pairs()
                .filter(|(k, _)| {
                    !k.eq_ignore_ascii_case("w") && !k.eq_ignore_ascii_case("maxwidth")
                })
                .map(|(k, v)| (k.into_owned(), v.into_owned()))
                .collect();
            parsed
                .query_pairs_mut()
                .clear()
                .extend_pairs(existing_pairs)
                .append_pair("w", &clamped.to_string());
        }
        return Some(parsed.to_string());
    }
    let clean_rel = trimmed.trim_start_matches('/');
    let rel = if clean_rel.starts_with("v/api/") {
        clean_rel.to_string()
    } else if clean_rel.starts_with("sys/img/") {
        format!("v/api/v1/{clean_rel}")
    } else {
        format!("v/api/v1/sys/img/{clean_rel}")
    };
    let mut url = base_url.join(&rel).ok()?;
    strip_same_origin_url_credentials(base_url, &mut url);
    let existing_pairs: Vec<(String, String)> = url
        .query_pairs()
        .filter(|(k, _)| !k.eq_ignore_ascii_case("w") && !k.eq_ignore_ascii_case("maxwidth"))
        .map(|(k, v)| (k.into_owned(), v.into_owned()))
        .collect();
    url.query_pairs_mut()
        .clear()
        .extend_pairs(existing_pairs)
        .append_pair("w", &clamped.to_string());
    Some(url.to_string())
}

fn map_fnos_type(raw: &str) -> String {
    match raw.trim().to_ascii_lowercase().as_str() {
        "movie" => "Movie".to_string(),
        "tv" | "series" => "Series".to_string(),
        "season" => "Season".to_string(),
        "episode" => "Episode".to_string(),
        "video" => "Video".to_string(),
        other if !other.is_empty() => other.to_string(),
        _ => "Movie".to_string(),
    }
}

fn infer_container_from_file(file: &FnOsFileDto) -> Option<String> {
    for explicit in [
        file.container.as_deref(),
        file.format.as_deref(),
        file.ext.as_deref(),
    ]
    .into_iter()
    .flatten()
    {
        let clean = explicit.trim().trim_start_matches('.').to_ascii_lowercase();
        if !clean.is_empty() {
            return Some(clean);
        }
    }
    for name in [
        file.file_name.as_deref(),
        file.name.as_deref(),
        file.path.as_deref(),
    ]
    .into_iter()
    .flatten()
    {
        let base = name.trim().rsplit(['/', '\\']).next().unwrap_or("");
        if let Some((_, ext)) = base.rsplit_once('.') {
            let clean = ext.trim().to_ascii_lowercase();
            if !clean.is_empty()
                && clean.len() <= 8
                && clean.chars().all(|c| c.is_ascii_alphanumeric())
            {
                return Some(clean);
            }
        }
    }
    None
}

fn is_fnos_iso_file(file: &FnOsFileDto) -> bool {
    if infer_container_from_file(file)
        .as_deref()
        .is_some_and(|c| matches!(c, "iso" | "bluray" | "bdmv" | "dvd"))
    {
        return true;
    }
    [
        file.file_name.as_deref(),
        file.name.as_deref(),
        file.path.as_deref(),
    ]
    .into_iter()
    .flatten()
    .any(|s| s.trim().to_ascii_lowercase().ends_with(".iso"))
}

fn resolve_fnos_stream_url(base_url: &Url, raw_link: &str) -> Option<String> {
    let trimmed = raw_link.trim();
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

/// Build an fnOS external subtitle download URL strictly validating `raw_guid` as a single path
/// segment (rejecting path traversal, query injection, fragments, or control characters) and
/// passing the resulting URL through same-origin credential stripping.
fn build_fnos_subtitle_url(base_url: &Url, raw_guid: &str) -> Option<String> {
    let guid = raw_guid.trim();
    if guid.is_empty()
        || guid == "."
        || guid == ".."
        || guid
            .chars()
            .any(|c| c.is_control() || matches!(c, '/' | '\\' | '?' | '#' | '%'))
    {
        return None;
    }
    let mut url = base_url.join("v/api/v1/subtitle/dl/").ok()?;
    {
        let mut segments = url.path_segments_mut().ok()?;
        segments.pop_if_empty().push(guid);
    }
    strip_same_origin_url_credentials(base_url, &mut url);
    Some(url.to_string())
}

fn parse_flexible_u64(v: Option<&serde_json::Value>) -> Option<u64> {
    match v {
        Some(serde_json::Value::Number(n)) => n.as_u64().or_else(|| {
            n.as_f64()
                .filter(|f| f.is_finite() && *f >= 0.0)
                .map(|f| f.round() as u64)
        }),
        Some(serde_json::Value::String(s)) => s
            .trim()
            .parse::<f64>()
            .ok()
            .filter(|f| f.is_finite() && *f >= 0.0)
            .map(|f| f.round() as u64),
        _ => None,
    }
}

fn parse_flexible_u32(v: Option<&serde_json::Value>) -> Option<u32> {
    parse_flexible_u64(v).and_then(|n| u32::try_from(n).ok())
}

fn sort_fnos_dtos(items: &mut [MediaItemDto], sort_by: Option<&str>, ascending: bool) {
    let key = sort_by.unwrap_or("");
    items.sort_by(|a, b| {
        let ord = if key.contains("CommunityRating") {
            let ra = a.community_rating.unwrap_or(-1.0);
            let rb = b.community_rating.unwrap_or(-1.0);
            ra.total_cmp(&rb)
        } else if key.contains("ProductionYear") || key.contains("PremiereDate") {
            let ya = a.production_year.unwrap_or(0);
            let yb = b.production_year.unwrap_or(0);
            ya.cmp(&yb)
                .then_with(|| a.premiere_date.cmp(&b.premiere_date))
        } else if key.contains("DatePlayed") {
            let pa = a
                .user_data
                .as_ref()
                .map(|u| {
                    (
                        u.playback_position_ticks > 0 || u.played,
                        u.playback_position_ticks,
                    )
                })
                .unwrap_or((false, 0));
            let pb = b
                .user_data
                .as_ref()
                .map(|u| {
                    (
                        u.playback_position_ticks > 0 || u.played,
                        u.playback_position_ticks,
                    )
                })
                .unwrap_or((false, 0));
            pa.cmp(&pb)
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

fn next_fnos_session_id(guid: &str) -> String {
    let mut bytes = [0u8; 4];
    rand::rngs::OsRng.fill_bytes(&mut bytes);
    let nonce = u32::from_be_bytes(bytes);
    format!("fnos-{guid}-{}-{nonce:08x}", now_epoch_ms())
}

fn extract_first_image_path(val: Option<&serde_json::Value>) -> Option<String> {
    match val {
        Some(serde_json::Value::String(s)) if !s.trim().is_empty() => Some(s.trim().to_string()),
        Some(serde_json::Value::Array(arr)) => arr
            .iter()
            .find_map(|item| extract_first_image_path(Some(item))),
        Some(serde_json::Value::Object(map)) => {
            for key in ["path", "url", "src", "poster", "backdrop", "still", "img"] {
                if let Some(found) = extract_first_image_path(map.get(key)) {
                    return Some(found);
                }
            }
            None
        }
        _ => None,
    }
}

fn map_fnos_genre(val: &serde_json::Value) -> Option<String> {
    match val {
        serde_json::Value::String(s) => {
            let trimmed = s.trim();
            if trimmed.is_empty() {
                None
            } else if let Ok(id) = trimmed.parse::<u64>() {
                map_fnos_genre_id(id).map(str::to_string)
            } else {
                Some(trimmed.to_string())
            }
        }
        serde_json::Value::Number(n) => n.as_u64().and_then(map_fnos_genre_id).map(str::to_string),
        _ => None,
    }
}

fn map_fnos_genre_id(id: u64) -> Option<&'static str> {
    match id {
        1 => Some("动作"),
        2 => Some("冒险"),
        3 => Some("动画"),
        4 => Some("喜剧"),
        5 => Some("犯罪"),
        6 => Some("纪录片"),
        7 => Some("剧情"),
        8 => Some("家庭"),
        9 => Some("科幻奇幻"),
        10 => Some("历史"),
        11 => Some("恐怖"),
        12 => Some("音乐"),
        13 => Some("悬疑"),
        14 => Some("爱情"),
        15 => Some("科幻"),
        16 => Some("电视电影"),
        17 => Some("惊悚"),
        18 => Some("战争"),
        19 => Some("西部"),
        20 => Some("真人秀"),
        _ => None,
    }
}

fn map_fnos_person_to_dto(
    base_url: &Url,
    p: FnOsPersonDto,
    default_type: &str,
) -> Option<PersonDto> {
    let name = p.name.trim().to_string();
    if name.is_empty() {
        return None;
    }
    let pid = p
        .person_guid
        .filter(|s| !s.trim().is_empty())
        .or_else(|| (!p.guid.trim().is_empty()).then_some(p.guid))
        .unwrap_or_else(|| name.clone());
    let is_director = default_type.eq_ignore_ascii_case("Director")
        || p.job
            .as_deref()
            .is_some_and(|j| j.eq_ignore_ascii_case("Director"));
    let person_type = if is_director {
        "Director".to_string()
    } else {
        "Actor".to_string()
    };
    let role = p.role.filter(|s| !s.trim().is_empty()).or_else(|| {
        if is_director {
            Some("导演".to_string())
        } else {
            p.job.filter(|s| !s.trim().is_empty())
        }
    });
    let avatar_path = p
        .avatar
        .filter(|s| !s.trim().is_empty())
        .or_else(|| p.profile_path.filter(|s| !s.trim().is_empty()));
    Some(PersonDto {
        id: pid,
        name,
        role,
        person_type: Some(person_type),
        primary_image_tag: fnos_build_image_url(base_url, avatar_path.as_deref(), 240),
    })
}

fn map_fnos_item_to_dto(base_url: &Url, it: FnOsItemDto) -> MediaItemDto {
    let duration_ticks = parse_flexible_u64(it.duration.as_ref())
        .filter(|&s| s > 0)
        .map(|s| ms_to_ticks(s.saturating_mul(1000)))
        .or_else(|| {
            parse_flexible_u64(it.runtime.as_ref())
                .filter(|&mins| mins > 0)
                .map(|mins| ms_to_ticks(mins.saturating_mul(60_000)))
        });
    let pos_ticks = parse_flexible_u64(it.ts.as_ref())
        .filter(|&s| s > 0)
        .map(|s| ms_to_ticks(s.saturating_mul(1000)))
        .unwrap_or(0);
    let played =
        parse_flexible_bool(it.is_watched.as_ref()) || parse_flexible_bool(it.watched.as_ref());
    let is_favorite =
        parse_flexible_bool(it.is_favorite.as_ref()) || parse_flexible_bool(it.favorite.as_ref());
    let played_percentage = match (duration_ticks, pos_ticks) {
        (Some(dur), pos) if dur > 0 && pos > 0 => {
            Some((pos as f64 / dur as f64 * 100.0).clamp(0.0, 100.0))
        }
        _ => None,
    };

    let first_non_empty = |opt: Option<&str>| {
        opt.map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string)
    };
    let poster_raw = first_non_empty(it.poster.as_deref())
        .or_else(|| extract_first_image_path(it.posters.as_ref()))
        .or_else(|| first_non_empty(it.poster_path.as_deref()))
        .or_else(|| first_non_empty(it.cover.as_deref()))
        .or_else(|| first_non_empty(it.tv_poster.as_deref()))
        .or_else(|| first_non_empty(it.parent_poster.as_deref()))
        .or_else(|| first_non_empty(it.season_poster.as_deref()))
        .or_else(|| first_non_empty(it.episode_poster.as_deref()))
        .or_else(|| first_non_empty(it.thumb.as_deref()))
        .or_else(|| first_non_empty(it.still.as_deref()))
        .or_else(|| first_non_empty(it.still_path.as_deref()));
    let backdrop_raw = first_non_empty(it.backdrop.as_deref())
        .or_else(|| extract_first_image_path(it.backdrops.as_ref()))
        .or_else(|| first_non_empty(it.backdrop_path.as_deref()))
        .or_else(|| first_non_empty(it.still.as_deref()))
        .or_else(|| first_non_empty(it.still_path.as_deref()))
        .or_else(|| first_non_empty(it.thumb.as_deref()));
    let poster_url = fnos_build_image_url(base_url, poster_raw.as_deref(), 360);
    let backdrop_url = fnos_build_image_url(base_url, backdrop_raw.as_deref(), 1280);
    let premiere = it.release_date.or(it.air_date);

    let mut people = Vec::new();
    if let Some(dirs) = it.directors {
        for d in dirs.into_iter().take(3) {
            if let Some(dto) = map_fnos_person_to_dto(base_url, d, "Director") {
                people.push(dto);
            }
        }
    }
    if let Some(acts) = it.actors {
        for a in acts.into_iter().take(10) {
            if let Some(dto) = map_fnos_person_to_dto(base_url, a, "Actor") {
                people.push(dto);
            }
        }
    }

    let media_sources = it
        .media_guid
        .filter(|s| !s.is_empty())
        .map(|mg| {
            vec![MediaSourceDto {
                id: mg,
                name: Some("飞牛原画直连".to_string()),
                supports_direct_play: true,
                supports_direct_stream: true,
                run_time_ticks: duration_ticks,
                ..Default::default()
            }]
        })
        .unwrap_or_default();

    let year_val = parse_flexible_u32(it.year.as_ref()).or_else(|| {
        premiere
            .as_deref()
            .and_then(|s| s.get(0..4))
            .and_then(|y| y.parse::<u32>().ok())
            .filter(|&y| (1900..=2100).contains(&y))
    });
    let ep_num = parse_flexible_u32(it.episode_number.as_ref()).filter(|&n| n > 0);
    let season_num = parse_flexible_u32(it.season_number.as_ref()).filter(|&n| n > 0);

    let resolved_rating = [
        it.vote_average.as_ref(),
        it.douban_score.as_ref(),
        it.douban_rating.as_ref(),
        it.imdb_score.as_ref(),
        it.imdb_rating.as_ref(),
        it.tmdb_score.as_ref(),
        it.tmdb_rating.as_ref(),
        it.community_rating.as_ref(),
        it.score.as_ref(),
        it.rating.as_ref(),
        it.average.as_ref(),
        it.vote.as_ref(),
        it.rate.as_ref(),
        it.ratings.as_ref(),
    ]
    .into_iter()
    .find_map(|raw| parse_flexible_f32(raw).filter(|&v| v.is_finite() && v > 0.0));

    let genres = it
        .genres
        .unwrap_or_default()
        .iter()
        .filter_map(map_fnos_genre)
        .collect();

    let mapped_type = map_fnos_type(&it.item_type);
    let clean_guid = |opt: Option<String>, self_guid: &str| {
        opt.map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty() && s != self_guid)
    };
    let tv_guid = clean_guid(it.tv_guid, &it.guid);
    let series_guid = clean_guid(it.series_guid, &it.guid);
    let season_guid = clean_guid(it.season_guid, &it.guid);
    let parent_guid = clean_guid(it.parent_guid, &it.guid);
    let ancestor_guid = clean_guid(it.ancestor_guid, &it.guid);

    let library_ancestor = ancestor_guid.clone();
    // Map series_id / season_id strictly by item_type:
    // - Movie/Video/Series: NEVER populate series_id from ancestor_guid (which is the media library GUID!).
    // - Season: parent_guid / tv_guid points to parent TV; its own guid is season_id.
    // - Episode: parent_guid / season_guid points to Season; tv_guid / series_guid / ancestor_guid points to TV.
    let (series_id, season_id) = match mapped_type.as_str() {
        "Episode" => {
            let sid = tv_guid
                .or(series_guid)
                .or_else(|| ancestor_guid.filter(|a| parent_guid.as_deref() != Some(a.as_str())));
            let sea_id = season_guid.or(parent_guid);
            (sid, sea_id)
        }
        "Season" => {
            let sid = tv_guid.or(series_guid).or(parent_guid).or(ancestor_guid);
            (sid, Some(it.guid.clone()))
        }
        _ => (None, None),
    };

    let official_rating = first_non_empty(it.official_rating.as_deref())
        .or_else(|| first_non_empty(it.content_rating.as_deref()))
        .or_else(|| first_non_empty(it.certification.as_deref()));

    MediaItemDto {
        id: it.guid,
        name: it.title,
        item_type: mapped_type,
        collection_type: None,
        production_year: year_val,
        premiere_date: premiere,
        community_rating: resolved_rating,
        critic_rating: None,
        overview: it.overview,
        official_rating,
        genres,
        series_name: it.tv_title.filter(|s| !s.trim().is_empty()),
        parent_id: library_ancestor,
        series_id,
        season_id,
        index_number: ep_num.or(season_num),
        parent_index_number: season_num,
        run_time_ticks: duration_ticks,
        image_tags: poster_url.map(|u| ImageTagsDto { primary: Some(u) }),
        backdrop_image_tags: backdrop_url.map(|u| vec![u]),
        user_data: Some(UserDataDto {
            playback_position_ticks: pos_ticks,
            played_percentage,
            played,
            is_favorite,
            last_played_date: None,
        }),
        media_sources,
        people,
        chapters: Vec::new(),
        ..Default::default()
    }
}

fn unwrap_fnos_data<T>(endpoint: &str, env: FnOsEnvelope<T>) -> Result<T, ApiError> {
    if env.code != 0 {
        let detail = redact_sensitive_text(env.msg.as_deref().unwrap_or("fnOS API error"));
        if env.code == 401 || env.code == 403 || env.code == 40100 {
            return Err(ApiError::AuthFailed {
                status: 401,
                message: format!("{endpoint}: {detail}"),
            });
        }
        return Err(ApiError::HttpStatus {
            status: 400,
            message: format!("{endpoint} (code={}): {detail}", env.code),
        });
    }
    env.data
        .ok_or_else(|| ApiError::Deserialize(format!("{endpoint}: missing data field")))
}

impl EmbyClient {
    fn with_fnos_headers(
        &self,
        req: reqwest::RequestBuilder,
        token: Option<&str>,
        secret: &str,
        pathname: &str,
        body: &str,
    ) -> reqwest::RequestBuilder {
        let nonce = generate_nonce();
        let authx = fnos_build_authx_header(secret, pathname, body, &nonce, now_epoch_ms());
        let req = req
            .header("X-Trim-Client", FNOS_CLIENT_KIND)
            .header("X-Trim-Client-Version", FNOS_CLIENT_VERSION)
            .header("authx", authx);
        if let Some(tok) = token.filter(|t| !t.trim().is_empty()) {
            req.header("Authorization", tok.trim())
        } else {
            req
        }
    }

    async fn fnos_resolve_effective_base_url(&self, base_url: &Url) -> Url {
        let probe_path = "/v/api/v1/sys/version";
        let Ok(probe_url) = base_url.join(probe_path.trim_start_matches('/')) else {
            return base_url.clone();
        };
        let Ok(resp) = self
            .with_fnos_headers(self.probe_http().get(probe_url), None, "", probe_path, "")
            .send()
            .await
        else {
            return base_url.clone();
        };
        let status = resp.status().as_u16();
        if !matches!(status, 301 | 302 | 307 | 308) {
            return base_url.clone();
        }
        let Some(loc) = resp
            .headers()
            .get(reqwest::header::LOCATION)
            .and_then(|v| v.to_str().ok())
            .map(str::trim)
            .filter(|s| !s.is_empty())
        else {
            return base_url.clone();
        };
        let Ok(target) = base_url.join(loc) else {
            return base_url.clone();
        };
        if !matches!(target.scheme(), "http" | "https") {
            return base_url.clone();
        }
        let same_host = base_url
            .host_str()
            .zip(target.host_str())
            .is_some_and(|(a, b)| a.eq_ignore_ascii_case(b));
        if !same_host {
            // Never auto-follow cross-host redirects.
            return base_url.clone();
        }
        let mut resolved = target.clone();
        let stripped = resolved
            .path()
            .strip_suffix(probe_path)
            .unwrap_or_else(|| resolved.path().trim_end_matches('/'));
        let prefix = if stripped.is_empty() {
            "/".to_string()
        } else {
            format!("{}/", stripped.trim_end_matches('/'))
        };
        resolved.set_path(&prefix);
        resolved.set_query(None);
        resolved.set_fragment(None);
        normalize_base_url(resolved.as_str()).unwrap_or_else(|_| base_url.clone())
    }

    pub async fn fnos_get_version_with_redirect(
        &self,
        base_url: &Url,
    ) -> Result<(PublicSystemInfo, Url), ApiError> {
        let effective = self.fnos_resolve_effective_base_url(base_url).await;
        let info = self.fnos_get_version(&effective).await?;
        Ok((info, effective))
    }

    pub async fn fnos_get_version(&self, base_url: &Url) -> Result<PublicSystemInfo, ApiError> {
        let pathname = "/v/api/v1/sys/version";
        let url = base_url
            .join(pathname.trim_start_matches('/'))
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        let resp = self
            .with_fnos_headers(self.http().get(url), None, "", pathname, "")
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
        let env: FnOsEnvelope<FnOsVersionData> = parse_json_response("fnOS/Version", resp).await?;
        let data = unwrap_fnos_data("fnOS/Version", env)?;
        Ok(PublicSystemInfo {
            id: data
                .machine_id
                .or(data.guid)
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| format!("fnos-{}", base_url.host_str().unwrap_or("nas"))),
            server_name: data
                .server_name
                .or(data.name)
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| "飞牛私有云影视".to_string()),
            version: data.version.unwrap_or_default(),
        })
    }

    pub async fn fnos_probe_latency(
        &self,
        base_url: &Url,
    ) -> Result<(PublicSystemInfo, u64), ApiError> {
        let effective = self.fnos_resolve_effective_base_url(base_url).await;
        let pathname = "/v/api/v1/sys/version";
        let url = effective
            .join(pathname.trim_start_matches('/'))
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        let started = Instant::now();
        let resp = self
            .with_fnos_headers(
                self.http().get(url).timeout(Duration::from_secs(6)),
                None,
                "",
                pathname,
                "",
            )
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
        let env: FnOsEnvelope<FnOsVersionData> = parse_json_response("fnOS/Version", resp).await?;
        let data = unwrap_fnos_data("fnOS/Version", env)?;
        let elapsed = started.elapsed().as_millis().max(1) as u64;
        Ok((
            PublicSystemInfo {
                id: data
                    .machine_id
                    .or(data.guid)
                    .filter(|s| !s.is_empty())
                    .unwrap_or_else(|| format!("fnos-{}", effective.host_str().unwrap_or("nas"))),
                server_name: data
                    .server_name
                    .or(data.name)
                    .filter(|s| !s.is_empty())
                    .unwrap_or_else(|| "飞牛私有云影视".to_string()),
                version: data.version.unwrap_or_default(),
            },
            elapsed,
        ))
    }

    async fn fnos_get_user_info(
        &self,
        base_url: &Url,
        token: &str,
        secret: &str,
    ) -> Result<FnOsUserInfoData, ApiError> {
        let pathname = "/v/api/v1/user/info";
        let url = base_url
            .join(pathname.trim_start_matches('/'))
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        let resp = self
            .with_fnos_headers(self.http().get(url), Some(token), secret, pathname, "")
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
        let env: FnOsEnvelope<FnOsUserInfoData> =
            parse_json_response("fnOS/UserInfo", resp).await?;
        unwrap_fnos_data("fnOS/UserInfo", env)
    }

    async fn fnos_get_server_info(
        &self,
        base_url: &Url,
        token: &str,
        secret: &str,
    ) -> Result<FnOsServerInfoData, ApiError> {
        let pathname = "/v/api/v1/server/info";
        let url = base_url
            .join(pathname.trim_start_matches('/'))
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        let resp = self
            .with_fnos_headers(self.http().get(url), Some(token), secret, pathname, "")
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
        let env: FnOsEnvelope<FnOsServerInfoData> =
            parse_json_response("fnOS/ServerInfo", resp).await?;
        unwrap_fnos_data("fnOS/ServerInfo", env)
    }

    pub async fn fnos_login(
        &self,
        base_url: &Url,
        username: &str,
        password: &str,
    ) -> Result<FnOsLoginResult, ApiError> {
        let effective_base = self.fnos_resolve_effective_base_url(base_url).await;
        let version_info = self.fnos_get_version(&effective_base).await.ok();

        #[derive(Serialize)]
        struct LoginBody<'a> {
            username: &'a str,
            password: String,
            app_name: &'static str,
        }

        let v2_body = serde_json::to_string(&LoginBody {
            username,
            password: fnos_sha256_hex(password),
            app_name: FNOS_DEFAULT_APP_NAME,
        })
        .map_err(|e| ApiError::Deserialize(e.to_string()))?;

        // Modern fnOS 0.9+ password login lives on `/v/api/v2/user/loginByPassword` (SHA-256 password);
        // fall back to legacy `/v/api/v1/login` (plain password) only if v2 returns 404.
        let v2_path = "/v/api/v2/user/loginByPassword";
        let v2_url = effective_base
            .join(v2_path.trim_start_matches('/'))
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;

        let v2_resp = self
            .with_fnos_headers(
                self.http()
                    .post(v2_url)
                    .header("Content-Type", "application/json")
                    .body(v2_body.clone()),
                None,
                "",
                v2_path,
                &v2_body,
            )
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;

        let resp = if v2_resp.status().as_u16() == 404 {
            let legacy_body = serde_json::to_string(&LoginBody {
                username,
                password: password.to_string(),
                app_name: FNOS_DEFAULT_APP_NAME,
            })
            .map_err(|e| ApiError::Deserialize(e.to_string()))?;
            let legacy_path = "/v/api/v1/login";
            let legacy_url = effective_base
                .join(legacy_path.trim_start_matches('/'))
                .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
            self.with_fnos_headers(
                self.http()
                    .post(legacy_url)
                    .header("Content-Type", "application/json")
                    .body(legacy_body.clone()),
                None,
                "",
                legacy_path,
                &legacy_body,
            )
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?
        } else {
            v2_resp
        };

        let env: FnOsEnvelope<FnOsLoginData> = parse_json_response("fnOS/Login", resp).await?;
        let data = unwrap_fnos_data("fnOS/Login", env)?;
        let token = data
            .token
            .or(data.access_token)
            .filter(|s| !s.trim().is_empty())
            .ok_or_else(|| ApiError::AuthFailed {
                status: 401,
                message: "飞牛登录未返回有效 Token".to_string(),
            })?;
        let secret = data
            .secret
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| FNOS_DEFAULT_SECRET.to_string());

        // fnOS 0.9+ login returns `{ token }` only; fetch immutable user/server metadata right after login.
        let user_info = self
            .fnos_get_user_info(&effective_base, &token, &secret)
            .await
            .ok();
        let server_info = self
            .fnos_get_server_info(&effective_base, &token, &secret)
            .await
            .ok();

        let user_id = user_info
            .as_ref()
            .and_then(|u| u.guid.clone())
            .or(data.user_guid)
            .or(data.guid)
            .filter(|s| !s.trim().is_empty())
            .unwrap_or_else(|| username.to_string());
        let resolved_username = user_info
            .and_then(|u| u.username)
            .or(data.username)
            .filter(|s| !s.trim().is_empty())
            .unwrap_or_else(|| username.to_string());
        let server_id = server_info
            .as_ref()
            .and_then(|s| s.guid.clone())
            .filter(|s| !s.trim().is_empty())
            .or_else(|| version_info.as_ref().map(|v| v.id.clone()))
            .unwrap_or_else(|| format!("fnos-{}", effective_base.host_str().unwrap_or("nas")));
        let server_name = server_info
            .and_then(|s| s.name)
            .filter(|s| !s.trim().is_empty())
            .or_else(|| version_info.map(|v| v.server_name))
            .unwrap_or_else(|| "飞牛私有云影视".to_string());

        Ok(FnOsLoginResult {
            token,
            user_id,
            username: resolved_username,
            secret,
            server_id,
            server_name,
            resolved_base_url: effective_base.to_string(),
        })
    }

    pub async fn fnos_get_libraries(
        &self,
        base_url: &Url,
        token: &str,
        secret: &str,
    ) -> Result<Vec<MediaItemDto>, ApiError> {
        let primary = "/v/api/v1/mediadb/list";
        let url = base_url
            .join(primary.trim_start_matches('/'))
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        let resp = self
            .with_fnos_headers(self.http().get(url), Some(token), secret, primary, "")
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;

        let resp = if resp.status().as_u16() == 404 {
            let fallback = "/v/api/v1/mdb/list";
            let fb_url = base_url
                .join(fallback.trim_start_matches('/'))
                .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
            self.with_fnos_headers(self.http().get(fb_url), Some(token), secret, fallback, "")
                .send()
                .await
                .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?
        } else {
            resp
        };

        let env: FnOsEnvelope<Vec<FnOsLibraryDto>> =
            parse_json_response("fnOS/MediaDbList", resp).await?;
        let libs = unwrap_fnos_data("fnOS/MediaDbList", env)?;
        Ok(libs
            .into_iter()
            .map(|lib| {
                let col_type = match lib
                    .category
                    .as_deref()
                    .unwrap_or("")
                    .trim()
                    .to_ascii_lowercase()
                    .as_str()
                {
                    "tv" | "series" | "tvshow" | "tvshows" | "drama" | "anime" => {
                        Some("tvshows".to_string())
                    }
                    "movie" | "movies" | "film" => Some("movies".to_string()),
                    _ => None,
                };
                let poster_raw = lib
                    .poster
                    .as_deref()
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .or_else(|| {
                        lib.posters
                            .iter()
                            .map(String::as_str)
                            .map(str::trim)
                            .find(|s| !s.is_empty())
                    });
                let poster = fnos_build_image_url(base_url, poster_raw, 360);
                MediaItemDto {
                    id: lib.guid,
                    name: if !lib.name.is_empty() {
                        lib.name
                    } else {
                        lib.title.unwrap_or_else(|| "媒体库".to_string())
                    },
                    item_type: "CollectionFolder".to_string(),
                    collection_type: col_type,
                    image_tags: poster.map(|u| ImageTagsDto { primary: Some(u) }),
                    ..Default::default()
                }
            })
            .collect())
    }

    pub async fn fnos_get_favorites(
        &self,
        base_url: &Url,
        token: &str,
        secret: &str,
        limit: u32,
    ) -> Result<Vec<MediaItemDto>, ApiError> {
        let body_str = serde_json::json!({
            "page": 1,
            "page_size": limit.clamp(1, 200),
        })
        .to_string();
        let pathname = "/v/api/v1/favorite/list";
        let url = base_url
            .join(pathname.trim_start_matches('/'))
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        let resp = self
            .with_fnos_headers(
                self.http()
                    .post(url)
                    .header("Content-Type", "application/json")
                    .body(body_str.clone()),
                Some(token),
                secret,
                pathname,
                &body_str,
            )
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
        let env: FnOsEnvelope<FnOsPagedList<FnOsItemDto>> =
            parse_json_response("fnOS/FavoriteList", resp).await?;
        let data = unwrap_fnos_data("fnOS/FavoriteList", env)?;
        Ok(data
            .list
            .into_iter()
            .map(|it| map_fnos_item_to_dto(base_url, it))
            .collect())
    }

    pub async fn fnos_get_continue_watching(
        &self,
        base_url: &Url,
        token: &str,
        secret: &str,
        limit: u32,
    ) -> Result<Vec<MediaItemDto>, ApiError> {
        let pathname = "/v/api/v1/play/list";
        let url = base_url
            .join(pathname.trim_start_matches('/'))
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        let resp = self
            .with_fnos_headers(self.http().get(url), Some(token), secret, pathname, "")
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
        let env: FnOsEnvelope<serde_json::Value> =
            parse_json_response("fnOS/PlayList", resp).await?;
        let raw_data = unwrap_fnos_data("fnOS/PlayList", env)?;
        let items: Vec<FnOsItemDto> = if raw_data.is_array() {
            serde_json::from_value(raw_data)
                .map_err(|e| ApiError::Deserialize(format!("fnOS/PlayList: {e}")))?
        } else {
            serde_json::from_value::<FnOsPagedList<FnOsItemDto>>(raw_data)
                .map_err(|e| ApiError::Deserialize(format!("fnOS/PlayList: {e}")))?
                .list
        };
        Ok(items
            .into_iter()
            .take(limit.clamp(1, 30) as usize)
            .map(|it| map_fnos_item_to_dto(base_url, it))
            .collect())
    }

    async fn fnos_post_item_list(
        &self,
        base_url: &Url,
        token: &str,
        secret: &str,
        body_json: &serde_json::Value,
    ) -> Result<FnOsPagedList<FnOsItemDto>, ApiError> {
        let body_str = body_json.to_string();
        let pathname = "/v/api/v1/item/list";
        let url = base_url
            .join(pathname.trim_start_matches('/'))
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        let resp = self
            .with_fnos_headers(
                self.http()
                    .post(url)
                    .header("Content-Type", "application/json")
                    .body(body_str.clone()),
                Some(token),
                secret,
                pathname,
                &body_str,
            )
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
        let env: FnOsEnvelope<FnOsPagedList<FnOsItemDto>> =
            parse_json_response("fnOS/ItemList", resp).await?;
        unwrap_fnos_data("fnOS/ItemList", env)
    }

    #[allow(clippy::too_many_arguments)]
    pub async fn fnos_get_items(
        &self,
        base_url: &Url,
        token: &str,
        secret: &str,
        ancestor_guid: &str,
        start_index: u32,
        limit: u32,
        sort_by: Option<&str>,
        sort_order: Option<&str>,
        include_item_types: Option<&str>,
        filters: Option<&str>,
        min_year: Option<u32>,
        max_year: Option<u32>,
    ) -> Result<ItemsResponse, ApiError> {
        let clamped = limit.clamp(1, 60);
        let want_favorite = filters.is_some_and(|f| f.contains("IsFavorite"));
        let want_unplayed = filters.is_some_and(|f| f.contains("IsUnplayed"));
        let want_date_played = sort_by.is_some_and(|s| s.contains("DatePlayed"));
        let ascending = sort_order.is_some_and(|o| o.eq_ignore_ascii_case("Ascending"));

        let matches_type = |dto: &MediaItemDto| -> bool {
            match include_item_types.map(str::trim).filter(|s| !s.is_empty()) {
                Some(types) => types
                    .split(',')
                    .map(str::trim)
                    .any(|t| dto.item_type.eq_ignore_ascii_case(t)),
                None => {
                    !dto.item_type.eq_ignore_ascii_case("Episode")
                        && !dto.item_type.eq_ignore_ascii_case("Season")
                }
            }
        };
        let matches_year = |dto: &MediaItemDto| -> bool {
            if min_year.is_none() && max_year.is_none() {
                return true;
            }
            let year = dto.production_year.or_else(|| {
                dto.premiere_date
                    .as_deref()
                    .and_then(|s| s.trim().get(..4))
                    .and_then(|y| y.parse::<u32>().ok())
            });
            match year {
                Some(y) => min_year.is_none_or(|lo| y >= lo) && max_year.is_none_or(|hi| y <= hi),
                None => false,
            }
        };

        // Dedicated favorite endpoint: fnOS `/v/api/v1/item/list` often ignores `tags.favorite=1`.
        // Querying `/v/api/v1/favorite/list` and filtering by library/type/year guarantees truthful results.
        if want_favorite {
            if let Ok(mut favs) = self.fnos_get_favorites(base_url, token, secret, 200).await {
                let any_has_ancestor = favs
                    .iter()
                    .any(|d| d.parent_id.as_deref().is_some_and(|p| !p.trim().is_empty()));
                favs.retain(|dto| {
                    let lib_ok = !any_has_ancestor
                        || ancestor_guid.trim().is_empty()
                        || dto.parent_id.as_deref() == Some(ancestor_guid);
                    let unplayed_ok =
                        !want_unplayed || !dto.user_data.as_ref().is_some_and(|u| u.played);
                    lib_ok && matches_type(dto) && matches_year(dto) && unplayed_ok
                });
                sort_fnos_dtos(&mut favs, sort_by, ascending);
                let total = favs.len() as u32;
                let page_items = favs
                    .into_iter()
                    .skip(start_index as usize)
                    .take(clamped as usize)
                    .collect();
                return Ok(ItemsResponse {
                    items: page_items,
                    total_record_count: total,
                });
            }
        }

        // fnOS 0.9+ `/v/api/v1/item/list` strictly accepts `tags.type` and returns `code=-4: Internal Error`
        // for unknown keys like `watched`, `favorite`, `min_year`, or `max_year`.
        // Apply unplayed/year filtering cleanly in Rust with bounded page fetching (<= 4 pages) so
        // every filter works reliably without triggering server errors or full-library scans.
        let sort_col = match sort_by.unwrap_or("") {
            s if s.contains("CommunityRating") => "vote_average",
            s if s.contains("ProductionYear") || s.contains("PremiereDate") => "release_date",
            s if s.contains("DatePlayed") => "play_time",
            s if s.starts_with("SortName") => "title",
            _ => "create_time",
        };
        let sort_dir = if ascending { "ASC" } else { "DESC" };
        let needs_client_filter = want_unplayed || min_year.is_some() || max_year.is_some();
        let mut tags = serde_json::Map::new();
        let type_filter_values: Vec<&'static str> = match include_item_types {
            Some("Movie") => vec!["Movie"],
            Some("Series") => vec!["TV"],
            _ => vec!["Movie", "TV", "Video"],
        };
        tags.insert("type".to_string(), serde_json::json!(type_filter_values));

        let fetch_page_size = if needs_client_filter { 60 } else { clamped };
        let start_page = if needs_client_filter || start_index == 0 {
            1
        } else {
            start_index.div_ceil(clamped) + 1
        };

        let fetch_fnos_page = |p: u32| {
            let tags_for_req = tags.clone();
            async move {
                let body_json = serde_json::json!({
                    "ancestor_guid": ancestor_guid,
                    "exclude_grouped_video": 1,
                    "page": p,
                    "page_size": fetch_page_size,
                    "sort_column": sort_col,
                    "sort_type": sort_dir,
                    "tags": tags_for_req,
                });
                match self
                    .fnos_post_item_list(base_url, token, secret, &body_json)
                    .await
                {
                    Ok(d) => Ok(d),
                    Err(ApiError::HttpStatus { status: 400, .. }) => {
                        let fallback_sort = if sort_col == "play_time" {
                            "create_time"
                        } else {
                            sort_col
                        };
                        let fallback_body = serde_json::json!({
                            "ancestor_guid": ancestor_guid,
                            "exclude_grouped_video": 1,
                            "page": p,
                            "page_size": fetch_page_size,
                            "sort_column": fallback_sort,
                            "sort_type": sort_dir,
                            "tags": serde_json::Map::new(),
                        });
                        self.fnos_post_item_list(base_url, token, secret, &fallback_body)
                            .await
                    }
                    Err(e) => Err(e),
                }
            }
        };

        let first_data = fetch_fnos_page(start_page).await?;
        let mut raw_total = first_data.total.unwrap_or(first_data.list.len() as u32);
        let mut mapped: Vec<MediaItemDto> = first_data
            .list
            .into_iter()
            .map(|it| map_fnos_item_to_dto(base_url, it))
            .collect();
        if needs_client_filter && mapped.len() < raw_total as usize {
            let max_pages: u32 = 4;
            let needed = (start_index as usize) + (clamped as usize);
            let mut cur_page = start_page;
            while cur_page < max_pages && mapped.len() < raw_total as usize {
                let matched_so_far = mapped
                    .iter()
                    .filter(|dto| {
                        let unplayed_ok =
                            !want_unplayed || !dto.user_data.as_ref().is_some_and(|u| u.played);
                        unplayed_ok && matches_year(dto)
                    })
                    .count();
                if matched_so_far >= needed {
                    break;
                }
                cur_page += 1;
                match fetch_fnos_page(cur_page).await {
                    Ok(next_data) if !next_data.list.is_empty() => {
                        if let Some(t) = next_data.total {
                            raw_total = raw_total.max(t);
                        }
                        mapped.extend(
                            next_data
                                .list
                                .into_iter()
                                .map(|it| map_fnos_item_to_dto(base_url, it)),
                        );
                    }
                    _ => break,
                }
            }
        }
        let raw_list_len = mapped.len();

        // Defensive top-level guard: never leak individual Episodes onto Home/Library shelves
        // (some fnOS servers ignore `exclude_grouped_video` when sorting by `create_time`).
        let top_level: Vec<MediaItemDto> = mapped
            .iter()
            .filter(|dto| {
                !dto.item_type.eq_ignore_ascii_case("Episode")
                    && !dto.item_type.eq_ignore_ascii_case("Season")
            })
            .cloned()
            .collect();

        let mut items = if !top_level.is_empty() {
            top_level
        } else {
            // If a TV library only emitted Season cards (no TV roots), preserve Seasons cleanly;
            // if it emitted only Episodes, collapse by parent series/season GUID to avoid episode spam.
            let seasons_only: Vec<MediaItemDto> = mapped
                .iter()
                .filter(|dto| dto.item_type.eq_ignore_ascii_case("Season"))
                .cloned()
                .collect();
            if !seasons_only.is_empty() {
                seasons_only
            } else {
                let mut seen_parents = std::collections::HashSet::new();
                let mut collapsed = Vec::new();
                for dto in mapped {
                    if dto.item_type.eq_ignore_ascii_case("Episode") {
                        let parent_id = dto
                            .series_id
                            .clone()
                            .filter(|s| s != ancestor_guid)
                            .or_else(|| dto.season_id.clone().filter(|s| s != ancestor_guid));
                        if let Some(pid) = parent_id {
                            if seen_parents.insert(pid.clone()) {
                                let is_series = dto.series_id.as_deref() == Some(pid.as_str());
                                collapsed.push(MediaItemDto {
                                    id: pid,
                                    name: dto.series_name.clone().unwrap_or(dto.name),
                                    item_type: if is_series {
                                        "Series".to_string()
                                    } else {
                                        "Season".to_string()
                                    },
                                    production_year: dto.production_year,
                                    premiere_date: dto.premiere_date,
                                    community_rating: dto.community_rating,
                                    critic_rating: dto.critic_rating,
                                    image_tags: dto.image_tags,
                                    backdrop_image_tags: dto.backdrop_image_tags,
                                    ..Default::default()
                                });
                            }
                        }
                    } else {
                        collapsed.push(dto);
                    }
                }
                collapsed
            }
        };

        // Defensive client-side verification when fnOS ignores watched / year / favorite tags.
        let before_filter_len = items.len();
        items.retain(|dto| {
            let unplayed_ok = !want_unplayed || !dto.user_data.as_ref().is_some_and(|u| u.played);
            let fav_ok = !want_favorite || dto.user_data.as_ref().is_some_and(|u| u.is_favorite);
            unplayed_ok && fav_ok && matches_year(dto)
        });
        let filtered_client_side = needs_client_filter || items.len() < before_filter_len;
        let client_filtered_total = items.len() as u32;
        if needs_client_filter {
            items = items
                .into_iter()
                .skip(start_index as usize)
                .take(clamped as usize)
                .collect();
        }

        // When sorting by "最近观看" on page 0, merge fnOS `/v/api/v1/play/list` (recent watch history)
        // to the top so recently watched movies/series always appear first even if fnOS ignores `play_time`.
        if want_date_played && start_index == 0 {
            if let Ok(recent_list) = self
                .fnos_get_continue_watching(base_url, token, secret, 30)
                .await
            {
                let mut recent_candidates: Vec<MediaItemDto> = Vec::new();
                let mut seen_ids = std::collections::HashSet::new();
                let any_has_ancestor = recent_list
                    .iter()
                    .any(|d| d.parent_id.as_deref().is_some_and(|p| !p.trim().is_empty()));
                for dto in recent_list {
                    let lib_ok = !any_has_ancestor
                        || ancestor_guid.trim().is_empty()
                        || dto.parent_id.as_deref() == Some(ancestor_guid);
                    if !lib_ok {
                        continue;
                    }
                    // Collapse episodes to their parent series when browsing a Series library.
                    let candidate = if dto.item_type.eq_ignore_ascii_case("Episode") {
                        if let Some(sid) = dto
                            .series_id
                            .clone()
                            .filter(|s| !s.is_empty() && s != ancestor_guid)
                        {
                            MediaItemDto {
                                id: sid,
                                name: dto.series_name.clone().unwrap_or(dto.name),
                                item_type: "Series".to_string(),
                                production_year: dto.production_year,
                                premiere_date: dto.premiere_date,
                                community_rating: dto.community_rating,
                                critic_rating: dto.critic_rating,
                                image_tags: dto.image_tags,
                                backdrop_image_tags: dto.backdrop_image_tags,
                                user_data: dto.user_data,
                                parent_id: dto.parent_id,
                                ..Default::default()
                            }
                        } else {
                            continue;
                        }
                    } else {
                        dto
                    };
                    let unplayed_ok =
                        !want_unplayed || !candidate.user_data.as_ref().is_some_and(|u| u.played);
                    if matches_type(&candidate)
                        && matches_year(&candidate)
                        && unplayed_ok
                        && seen_ids.insert(candidate.id.clone())
                    {
                        recent_candidates.push(candidate);
                    }
                }
                if ascending {
                    recent_candidates.reverse();
                }
                if !recent_candidates.is_empty() {
                    let existing_rest: Vec<MediaItemDto> = items
                        .into_iter()
                        .filter(|d| seen_ids.insert(d.id.clone()))
                        .collect();
                    recent_candidates.extend(existing_rest);
                    recent_candidates.truncate(clamped as usize);
                    items = recent_candidates;
                }
            }
        }

        let total = if filtered_client_side {
            client_filtered_total
        } else if items.len() < raw_list_len && raw_total == raw_list_len as u32 {
            items.len() as u32
        } else {
            raw_total
        };
        Ok(ItemsResponse {
            items,
            total_record_count: total,
        })
    }

    async fn fnos_get_item_people(
        &self,
        base_url: &Url,
        token: &str,
        secret: &str,
        guid: &str,
    ) -> Vec<PersonDto> {
        let pathname = format!("/v/api/v1/person/list/{guid}");
        let Ok(url) = base_url.join(pathname.trim_start_matches('/')) else {
            return Vec::new();
        };
        let body_str = serde_json::json!({ "page": 1, "page_size": 12 }).to_string();
        let Ok(resp) = self
            .with_fnos_headers(
                self.http()
                    .post(url)
                    .header("Content-Type", "application/json")
                    .body(body_str.clone()),
                Some(token),
                secret,
                &pathname,
                &body_str,
            )
            .send()
            .await
        else {
            return Vec::new();
        };
        if !resp.status().is_success() {
            return Vec::new();
        }
        let Ok(env) = parse_json_response::<FnOsEnvelope<FnOsPagedList<FnOsPersonDto>>>(
            "fnOS/PersonList",
            resp,
        )
        .await
        else {
            return Vec::new();
        };
        let Ok(data) = unwrap_fnos_data("fnOS/PersonList", env) else {
            return Vec::new();
        };
        data.list
            .into_iter()
            .filter_map(|p| map_fnos_person_to_dto(base_url, p, "Actor"))
            .collect()
    }

    pub async fn fnos_get_item_detail(
        &self,
        base_url: &Url,
        token: &str,
        secret: &str,
        guid: &str,
    ) -> Result<MediaItemDto, ApiError> {
        let pathname = format!("/v/api/v1/item/{guid}");
        let url = base_url
            .join(pathname.trim_start_matches('/'))
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        let resp = self
            .with_fnos_headers(self.http().get(url), Some(token), secret, &pathname, "")
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
        let env: FnOsEnvelope<FnOsItemDto> = parse_json_response("fnOS/ItemDetail", resp).await?;
        let data = unwrap_fnos_data("fnOS/ItemDetail", env)?;
        let mut dto = map_fnos_item_to_dto(base_url, data);
        if dto.people.is_empty() {
            dto.people = self
                .fnos_get_item_people(base_url, token, secret, guid)
                .await;
        }
        Ok(dto)
    }

    pub async fn fnos_get_children(
        &self,
        base_url: &Url,
        token: &str,
        secret: &str,
        parent_guid: &str,
        child_kind: &str, // "season" | "episode"
    ) -> Result<Vec<MediaItemDto>, ApiError> {
        let pathname = if child_kind == "season" {
            format!("/v/api/v1/season/list/{parent_guid}")
        } else {
            format!("/v/api/v1/episode/list/{parent_guid}")
        };
        let url = base_url
            .join(pathname.trim_start_matches('/'))
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        let resp = self
            .with_fnos_headers(self.http().get(url), Some(token), secret, &pathname, "")
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;

        if resp.status().is_success() {
            if let Ok(env) =
                parse_json_response::<FnOsEnvelope<serde_json::Value>>("fnOS/Children", resp).await
            {
                if let Ok(raw_data) = unwrap_fnos_data("fnOS/Children", env) {
                    let parsed: Result<Vec<FnOsItemDto>, _> = if raw_data.is_array() {
                        serde_json::from_value(raw_data)
                    } else {
                        serde_json::from_value::<FnOsPagedList<FnOsItemDto>>(raw_data)
                            .map(|p| p.list)
                    };
                    if let Ok(list) = parsed {
                        if !list.is_empty() {
                            return Ok(list
                                .into_iter()
                                .map(|it| map_fnos_item_to_dto(base_url, it))
                                .collect());
                        }
                    }
                }
            }
        }

        // Fallback to raw `/v/api/v1/item/list` (without `exclude_grouped_video` / Movie+TV filter)
        // when dedicated `/season/list` or `/episode/list` route is absent or returns empty.
        let fallback_body = serde_json::json!({
            "ancestor_guid": parent_guid,
            "parent_guid": parent_guid,
            "page": 1,
            "page_size": 200,
            "sort_column": "title",
            "sort_type": "ASC",
            "tags": {},
        });
        let data = self
            .fnos_post_item_list(base_url, token, secret, &fallback_body)
            .await?;
        let mapped: Vec<MediaItemDto> = data
            .list
            .into_iter()
            .map(|it| map_fnos_item_to_dto(base_url, it))
            .collect();
        let filtered: Vec<MediaItemDto> = if child_kind == "season" {
            mapped
                .into_iter()
                .filter(|dto| dto.item_type.eq_ignore_ascii_case("Season"))
                .collect()
        } else {
            mapped
                .into_iter()
                .filter(|dto| {
                    dto.item_type.eq_ignore_ascii_case("Episode")
                        || dto.item_type.eq_ignore_ascii_case("Video")
                })
                .collect()
        };
        Ok(filtered)
    }

    #[allow(clippy::too_many_arguments)]
    async fn fnos_request_play_stream(
        &self,
        base_url: &Url,
        token: &str,
        secret: &str,
        item_guid: &str,
        media_guid: &str,
        video_guid: Option<&str>,
        audio_guid: Option<&str>,
        subtitle_guid: Option<&str>,
    ) -> Option<String> {
        let mut payload = serde_json::Map::new();
        payload.insert("item_guid".to_string(), serde_json::json!(item_guid));
        payload.insert("media_guid".to_string(), serde_json::json!(media_guid));
        if let Some(vg) = video_guid.map(str::trim).filter(|s| !s.is_empty()) {
            payload.insert("video_guid".to_string(), serde_json::json!(vg));
        }
        if let Some(ag) = audio_guid.map(str::trim).filter(|s| !s.is_empty()) {
            payload.insert("audio_guid".to_string(), serde_json::json!(ag));
        }
        if let Some(sg) = subtitle_guid.map(str::trim).filter(|s| !s.is_empty()) {
            payload.insert("subtitle_guid".to_string(), serde_json::json!(sg));
        }
        let body_str = serde_json::Value::Object(payload).to_string();
        let pathname = "/v/api/v1/play/play";
        let url = base_url.join(pathname.trim_start_matches('/')).ok()?;
        let resp = self
            .with_fnos_headers(
                self.http()
                    .post(url)
                    .header("Content-Type", "application/json")
                    .body(body_str.clone()),
                Some(token),
                secret,
                pathname,
                &body_str,
            )
            .send()
            .await
            .ok()?;
        if !resp.status().is_success() {
            return None;
        }
        let env: FnOsEnvelope<FnOsPlayStreamData> =
            parse_json_response("fnOS/PlayStream", resp).await.ok()?;
        let data = unwrap_fnos_data("fnOS/PlayStream", env).ok()?;
        let raw_link = data
            .play_link
            .or(data.hls_url)
            .or(data.m3u8)
            .or(data.stream_url)
            .or(data.url)?;
        resolve_fnos_stream_url(base_url, &raw_link)
    }

    async fn fnos_get_stream_list(
        &self,
        base_url: &Url,
        token: &str,
        secret: &str,
        guid: &str,
    ) -> Option<FnOsStreamListData> {
        let pathname = format!("/v/api/v1/stream/list/{guid}");
        let url = base_url.join(pathname.trim_start_matches('/')).ok()?;
        let resp = self
            .with_fnos_headers(self.http().get(url), Some(token), secret, &pathname, "")
            .send()
            .await
            .ok()?;
        if !resp.status().is_success() {
            return None;
        }
        let env: FnOsEnvelope<FnOsStreamListData> =
            parse_json_response("fnOS/StreamList", resp).await.ok()?;
        unwrap_fnos_data("fnOS/StreamList", env).ok()
    }

    pub async fn fnos_negotiate_hls_stream(
        &self,
        base_url: &Url,
        token: &str,
        secret: &str,
        item_guid: &str,
        media_guid: &str,
    ) -> Option<String> {
        self.fnos_request_play_stream(
            base_url, token, secret, item_guid, media_guid, None, None, None,
        )
        .await
        .filter(|u| is_hls_stream_url(u))
    }

    pub async fn fnos_resolve_playback(
        &self,
        base_url: &Url,
        token: &str,
        secret: &str,
        guid: &str,
    ) -> Result<(MediaItemDto, PlaybackInfoResponse), ApiError> {
        let body_str = serde_json::json!({ "item_guid": guid }).to_string();
        let play_info_path = "/v/api/v1/play/info";
        let play_info_url = base_url
            .join(play_info_path.trim_start_matches('/'))
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;

        let detail = self
            .fnos_get_item_detail(base_url, token, secret, guid)
            .await?;
        let resp = {
            let resp = self
                .with_fnos_headers(
                    self.http()
                        .post(play_info_url)
                        .header("Content-Type", "application/json")
                        .body(body_str.clone()),
                    Some(token),
                    secret,
                    play_info_path,
                    &body_str,
                )
                .send()
                .await
                .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;

            if resp.status().as_u16() == 404 {
                let alt_path = "/v/api/v1/play/play";
                let alt_url = base_url
                    .join(alt_path.trim_start_matches('/'))
                    .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
                self.with_fnos_headers(
                    self.http()
                        .post(alt_url)
                        .header("Content-Type", "application/json")
                        .body(body_str.clone()),
                    Some(token),
                    secret,
                    alt_path,
                    &body_str,
                )
                .send()
                .await
                .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?
            } else {
                resp
            }
        };
        let stream_list = self
            .fnos_get_stream_list(base_url, token, secret, guid)
            .await;
        let env: FnOsEnvelope<FnOsPlayInfoData> =
            parse_json_response("fnOS/PlayInfo", resp).await?;
        let data = unwrap_fnos_data("fnOS/PlayInfo", env)?;

        let map_streams = |videos: &[FnOsStreamDto],
                           audios: &[FnOsStreamDto],
                           subtitles: &[FnOsStreamDto],
                           filter_media_guid: Option<&str>|
         -> Vec<MediaStreamDto> {
            let matches_media =
                |s: &FnOsStreamDto| match (filter_media_guid, s.media_guid.as_deref()) {
                    (Some(target), Some(mg)) if !mg.is_empty() => mg == target,
                    _ => true,
                };
            let mut out = Vec::new();
            for (idx, v) in videos.iter().filter(|s| matches_media(s)).enumerate() {
                out.push(MediaStreamDto {
                    index: v.index.unwrap_or(idx as u32),
                    stream_type: "Video".to_string(),
                    codec: v.codec_name.clone(),
                    width: v.width,
                    height: v.height,
                    bit_rate: v.bps,
                    video_range: v.color_range_type.clone(),
                    ..Default::default()
                });
            }
            for (idx, a) in audios.iter().filter(|s| matches_media(s)).enumerate() {
                let is_def = a
                    .is_default
                    .as_ref()
                    .map(|v| parse_flexible_bool(Some(v)))
                    .unwrap_or(idx == 0);
                out.push(MediaStreamDto {
                    index: a.index.unwrap_or(10 + idx as u32),
                    stream_type: "Audio".to_string(),
                    codec: a.codec_name.clone(),
                    language: a.language.clone(),
                    title: a.title.clone(),
                    channels: a.channels,
                    bit_rate: a.bps,
                    is_default: is_def,
                    ..Default::default()
                });
            }
            for (idx, s) in subtitles.iter().filter(|s| matches_media(s)).enumerate() {
                let is_ext = parse_flexible_bool(s.is_external.as_ref());
                let ext_url = if is_ext {
                    let Some(valid_url) = build_fnos_subtitle_url(base_url, &s.guid) else {
                        // Declared external subtitle failed single-segment validation: drop it
                        // completely so it is never misclassified as an embedded subtitle track.
                        continue;
                    };
                    Some(valid_url)
                } else {
                    None
                };
                out.push(MediaStreamDto {
                    index: s.index.unwrap_or(20 + idx as u32),
                    stream_type: "Subtitle".to_string(),
                    codec: s.format.clone().or_else(|| s.codec_name.clone()),
                    language: s.language.clone(),
                    title: s.title.clone(),
                    is_default: parse_flexible_bool(s.is_default.as_ref()),
                    is_external: ext_url.is_some(),
                    delivery_url: ext_url,
                    ..Default::default()
                });
            }
            out
        };

        let preferred_media_guid = data.media_guid.clone().filter(|s| !s.trim().is_empty());

        let (files, videos, audios, subtitles) = match stream_list {
            Some(sl)
                if !sl.files.is_empty()
                    || !sl.video_streams.is_empty()
                    || !sl.audio_streams.is_empty()
                    || !sl.subtitle_streams.is_empty() =>
            {
                (
                    if !sl.files.is_empty() {
                        sl.files
                    } else {
                        data.files
                    },
                    if !sl.video_streams.is_empty() {
                        sl.video_streams
                    } else {
                        data.video_streams
                    },
                    if !sl.audio_streams.is_empty() {
                        sl.audio_streams
                    } else {
                        data.audio_streams
                    },
                    if !sl.subtitle_streams.is_empty() {
                        sl.subtitle_streams
                    } else {
                        data.subtitle_streams
                    },
                )
            }
            _ => (
                data.files,
                data.video_streams,
                data.audio_streams,
                data.subtitle_streams,
            ),
        };

        let explicit_play_link = data
            .play_link
            .or(data.hls_url)
            .or(data.m3u8)
            .or(data.url)
            .filter(|s| !s.trim().is_empty());
        let base_duration_ticks = parse_flexible_u64(data.duration.as_ref())
            .filter(|&s| s > 0)
            .map(|s| ms_to_ticks(s.saturating_mul(1000)));
        let fallback_video_guid = data
            .video_guid
            .clone()
            .filter(|s| !s.trim().is_empty())
            .or_else(|| {
                videos
                    .first()
                    .map(|v| v.guid.clone())
                    .filter(|s| !s.trim().is_empty())
            });
        let fallback_audio_guid = data
            .audio_guid
            .clone()
            .filter(|s| !s.trim().is_empty())
            .or_else(|| {
                audios
                    .iter()
                    .find(|a| parse_flexible_bool(a.is_default.as_ref()))
                    .or_else(|| audios.first())
                    .map(|a| a.guid.clone())
                    .filter(|s| !s.trim().is_empty())
            });
        let fallback_sub_guid = data.subtitle_guid.clone().filter(|s| !s.trim().is_empty());

        let mut media_sources = Vec::new();
        if !files.is_empty() {
            for f in &files {
                let mg = if !f.guid.trim().is_empty() {
                    f.guid.clone()
                } else {
                    preferred_media_guid
                        .clone()
                        .unwrap_or_else(|| guid.to_string())
                };
                let container = infer_container_from_file(f);
                let is_iso = is_fnos_iso_file(f);
                let use_explicit =
                    files.len() == 1 || preferred_media_guid.as_deref() == Some(mg.as_str());
                let explicit_resolved = if use_explicit {
                    explicit_play_link
                        .as_deref()
                        .and_then(|l| resolve_fnos_stream_url(base_url, l))
                } else {
                    None
                };

                let filter = if files.len() > 1 {
                    Some(mg.as_str())
                } else {
                    None
                };
                let streams = map_streams(&videos, &audios, &subtitles, filter);
                let video_dur_ticks = videos
                    .iter()
                    .find(|v| filter.is_none() || v.media_guid.as_deref() == filter)
                    .and_then(|v| parse_flexible_u64(v.duration.as_ref()))
                    .filter(|&s| s > 0)
                    .map(|s| ms_to_ticks(s.saturating_mul(1000)));
                let source_name = f
                    .file_name
                    .clone()
                    .or_else(|| f.name.clone())
                    .or_else(|| f.path.clone())
                    .filter(|s| !s.trim().is_empty())
                    .unwrap_or_else(|| "飞牛原画直连".to_string());

                let (direct_url, transcode_url, supports_direct, supports_transcode) = if is_iso {
                    // Disc images (`.iso`) cannot be demuxed as raw HTTP byte ranges by Media3;
                    // prefer an explicit HLS stream or negotiate `/v/api/v1/play/play` for server HLS/remux.
                    let explicit_hls = explicit_resolved
                        .filter(|u| is_hls_stream_url(u) || !u.contains("/media/range/"));
                    let candidate_hls = if explicit_hls.is_some() {
                        explicit_hls
                    } else {
                        let vid_for_file = videos
                            .iter()
                            .find(|v| filter.is_none() || v.media_guid.as_deref() == filter)
                            .map(|v| v.guid.as_str())
                            .filter(|s| !s.trim().is_empty())
                            .or(fallback_video_guid.as_deref());
                        let aud_for_file = audios
                            .iter()
                            .find(|a| {
                                (filter.is_none() || a.media_guid.as_deref() == filter)
                                    && parse_flexible_bool(a.is_default.as_ref())
                            })
                            .or_else(|| {
                                audios
                                    .iter()
                                    .find(|a| filter.is_none() || a.media_guid.as_deref() == filter)
                            })
                            .map(|a| a.guid.as_str())
                            .filter(|s| !s.trim().is_empty())
                            .or(fallback_audio_guid.as_deref());
                        let sub_for_file = fallback_sub_guid.as_deref();
                        self.fnos_request_play_stream(
                            base_url,
                            token,
                            secret,
                            guid,
                            &mg,
                            vid_for_file,
                            aud_for_file,
                            sub_for_file,
                        )
                        .await
                        .filter(|u| is_hls_stream_url(u) || !u.contains("/media/range/"))
                    };
                    let has_hls = candidate_hls.is_some();
                    (None, candidate_hls, false, has_hls)
                } else {
                    let resolved = explicit_resolved.or_else(|| {
                        resolve_fnos_stream_url(base_url, &format!("/v/api/v1/media/range/{mg}"))
                    });
                    let ok = resolved.is_some();
                    (resolved, None, ok, false)
                };

                let computed_bitrate = {
                    let sum: u64 = streams
                        .iter()
                        .filter(|s| {
                            s.stream_type == "Video" || (s.stream_type == "Audio" && s.is_default)
                        })
                        .filter_map(|s| s.bit_rate)
                        .fold(0u64, |acc, b| acc.saturating_add(b));
                    (sum > 0).then_some(sum)
                };
                media_sources.push(MediaSourceDto {
                    id: mg,
                    name: Some(source_name),
                    path: f.path.clone(),
                    container,
                    video_type: is_iso.then(|| "Iso".to_string()),
                    size: f.size,
                    bitrate: computed_bitrate,
                    run_time_ticks: video_dur_ticks
                        .or(base_duration_ticks)
                        .or(detail.run_time_ticks),
                    supports_direct_play: supports_direct,
                    supports_direct_stream: supports_direct,
                    supports_transcoding: supports_transcode,
                    direct_stream_url: direct_url,
                    transcoding_url: transcode_url,
                    transcoding_sub_protocol: supports_transcode.then(|| "hls".to_string()),
                    media_streams: streams,
                    ..Default::default()
                });
            }
            if let Some(pref) = preferred_media_guid.as_deref() {
                if let Some(pos) = media_sources.iter().position(|s| s.id == pref) {
                    if pos > 0 {
                        let item = media_sources.remove(pos);
                        media_sources.insert(0, item);
                    }
                }
            }
        } else {
            let media_guid = preferred_media_guid
                .or(data.guid)
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| guid.to_string());
            let raw_link =
                explicit_play_link.unwrap_or_else(|| format!("/v/api/v1/media/range/{media_guid}"));
            let resolved_stream_url = resolve_fnos_stream_url(base_url, &raw_link);
            let video_dur_ticks = videos
                .first()
                .and_then(|v| parse_flexible_u64(v.duration.as_ref()))
                .filter(|&s| s > 0)
                .map(|s| ms_to_ticks(s.saturating_mul(1000)));
            let is_hls = resolved_stream_url
                .as_deref()
                .is_some_and(is_hls_stream_url);
            let fallback_streams = map_streams(&videos, &audios, &subtitles, None);
            let fallback_bitrate = {
                let sum: u64 = fallback_streams
                    .iter()
                    .filter(|s| {
                        s.stream_type == "Video" || (s.stream_type == "Audio" && s.is_default)
                    })
                    .filter_map(|s| s.bit_rate)
                    .fold(0u64, |acc, b| acc.saturating_add(b));
                (sum > 0).then_some(sum)
            };
            media_sources.push(MediaSourceDto {
                id: media_guid,
                name: Some("飞牛原画直连".to_string()),
                size: None,
                bitrate: fallback_bitrate,
                run_time_ticks: video_dur_ticks
                    .or(base_duration_ticks)
                    .or(detail.run_time_ticks),
                supports_direct_play: resolved_stream_url.is_some() && !is_hls,
                supports_direct_stream: resolved_stream_url.is_some() && !is_hls,
                supports_transcoding: is_hls,
                direct_stream_url: if is_hls {
                    None
                } else {
                    resolved_stream_url.clone()
                },
                transcoding_url: if is_hls { resolved_stream_url } else { None },
                transcoding_sub_protocol: is_hls.then(|| "hls".to_string()),
                media_streams: fallback_streams,
                ..Default::default()
            });
        }

        let pb = PlaybackInfoResponse {
            play_session_id: next_fnos_session_id(guid),
            media_sources,
        };

        Ok((detail, pb))
    }

    pub async fn fnos_report_progress(
        &self,
        base_url: &Url,
        token: &str,
        secret: &str,
        item_guid: &str,
        media_guid: &str,
        position_ms: u64,
    ) -> Result<(), ApiError> {
        let ts_secs = position_ms / 1000;
        let body_str = serde_json::json!({
            "item_guid": item_guid,
            "media_guid": media_guid,
            "ts": ts_secs,
        })
        .to_string();
        let pathname = "/v/api/v1/play/record";
        let url = base_url
            .join(pathname.trim_start_matches('/'))
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        let resp = self
            .with_fnos_headers(
                self.http()
                    .post(url)
                    .header("Content-Type", "application/json")
                    .body(body_str.clone()),
                Some(token),
                secret,
                pathname,
                &body_str,
            )
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
        let env: FnOsEnvelope<serde_json::Value> =
            parse_json_response("fnOS/PlayRecord", resp).await?;
        if env.code != 0 {
            return Err(ApiError::HttpStatus {
                status: 400,
                message: redact_sensitive_text(env.msg.as_deref().unwrap_or("record failed")),
            });
        }
        Ok(())
    }

    pub async fn fnos_set_flag(
        &self,
        base_url: &Url,
        token: &str,
        secret: &str,
        item_guid: &str,
        flag_kind: &str, // "watched" | "favorite"
        enabled: bool,
    ) -> Result<(), ApiError> {
        let pathname = if flag_kind == "favorite" {
            "/v/api/v1/item/favorite"
        } else {
            "/v/api/v1/item/watched"
        };
        let body_str = serde_json::json!({ "item_guid": item_guid }).to_string();
        let url = base_url
            .join(pathname.trim_start_matches('/'))
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        let req_builder = match (flag_kind, enabled) {
            ("favorite", true) => self.http().put(url),
            (_, false) => self.http().delete(url),
            (_, true) => self.http().post(url),
        };
        let resp = self
            .with_fnos_headers(
                req_builder
                    .header("Content-Type", "application/json")
                    .body(body_str.clone()),
                Some(token),
                secret,
                pathname,
                &body_str,
            )
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
        let env: FnOsEnvelope<serde_json::Value> =
            parse_json_response("fnOS/SetFlag", resp).await?;
        if env.code != 0 {
            return Err(ApiError::HttpStatus {
                status: 400,
                message: redact_sensitive_text(env.msg.as_deref().unwrap_or("flag update failed")),
            });
        }
        Ok(())
    }

    pub async fn fnos_search(
        &self,
        base_url: &Url,
        token: &str,
        secret: &str,
        keyword: &str,
        limit: u32,
        include_item_types: Option<&str>,
    ) -> Result<Vec<MediaItemDto>, ApiError> {
        let trimmed = keyword.trim();
        if trimmed.is_empty() {
            return Ok(Vec::new());
        }
        let pathname = "/v/api/v1/search/list";
        let mut url = base_url
            .join(pathname.trim_start_matches('/'))
            .map_err(|e| ApiError::InvalidUrl(e.to_string()))?;
        url.query_pairs_mut().append_pair("q", trimmed);
        let query_material = fnos_sorted_query_material(&url);
        let resp = self
            .with_fnos_headers(
                self.http().get(url),
                Some(token),
                secret,
                pathname,
                &query_material,
            )
            .send()
            .await
            .map_err(|e| ApiError::Network(redact_sensitive_text(&e.to_string())))?;
        let env: FnOsEnvelope<serde_json::Value> = parse_json_response("fnOS/Search", resp).await?;
        let raw_data = unwrap_fnos_data("fnOS/Search", env)?;
        let raw_items: Vec<FnOsItemDto> = if raw_data.is_array() {
            serde_json::from_value(raw_data)
                .map_err(|e| ApiError::Deserialize(format!("fnOS/Search: {e}")))?
        } else {
            serde_json::from_value::<FnOsPagedList<FnOsItemDto>>(raw_data)
                .map_err(|e| ApiError::Deserialize(format!("fnOS/Search: {e}")))?
                .list
        };
        let want_movies = include_item_types.is_none_or(|t| t.contains("Movie"));
        let want_series = include_item_types.is_none_or(|t| t.contains("Series"));
        Ok(raw_items
            .into_iter()
            .map(|it| map_fnos_item_to_dto(base_url, it))
            .filter(|dto| {
                include_item_types.is_none()
                    || (dto.item_type.eq_ignore_ascii_case("Movie") && want_movies)
                    || (dto.item_type.eq_ignore_ascii_case("Series") && want_series)
            })
            .take(limit.clamp(1, 40) as usize)
            .collect())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::client::{normalize_base_url, DeviceHeaderInfo};
    use axum::{
        http::HeaderMap,
        routing::{get, post},
        Json, Router,
    };
    use tokio::net::TcpListener;

    fn sample_device() -> DeviceHeaderInfo {
        DeviceHeaderInfo {
            client_name: "Frama".into(),
            device_name: "TCL 85T7K".into(),
            device_id: "tcl-fnos-1".into(),
            app_version: "1.0.0".into(),
        }
    }

    #[test]
    fn computes_deterministic_authx_md5_and_sha256_digests() {
        assert_eq!(
            fnos_sha256_hex("123456"),
            "8d969eef6ecad3c29a3a629280e686cf0c3f5d5a86aff3ca12020c923adc6c92"
        );
        let hdr_empty =
            fnos_build_authx_header("sec1", "/v/api/v1/item/list", "", "123456", 1700000000000);
        assert_eq!(
            hdr_empty,
            "nonce=123456&timestamp=1700000000000&sign=029eae79fa1754e7ea1bfa632589d219"
        );
        let hdr_query = fnos_build_authx_header(
            "sec1",
            "/v/api/v1/sys/img/ab.webp",
            "w=360",
            "123456",
            1700000000000,
        );
        assert_eq!(
            hdr_query,
            "nonce=123456&timestamp=1700000000000&sign=ae745f7ab54cf7873cbe91e4d5409eb4"
        );
    }

    #[tokio::test]
    async fn fnos_full_login_browse_playback_and_progress_flow() {
        let app = Router::new()
            .route(
                "/v/api/v1/sys/version",
                get(|headers: HeaderMap| async move {
                    assert!(headers.contains_key("authx"));
                    assert_eq!(
                        headers.get("X-Trim-Client").and_then(|v| v.to_str().ok()),
                        Some("web")
                    );
                    Json(serde_json::json!({
                        "code": 0,
                        "data": { "version": "0.8.42", "server_name": "客厅飞牛 NAS", "machine_id": "fn-nas-01" }
                    }))
                }),
            )
            .route(
                "/v/api/v2/user/loginByPassword",
                post(|headers: HeaderMap, Json(body): Json<serde_json::Value>| async move {
                    assert!(headers.contains_key("authx"));
                    assert_eq!(body["username"], "admin");
                    assert_eq!(body["password"], fnos_sha256_hex("pass123"));
                    Json(serde_json::json!({
                        "code": 0,
                        "data": {
                            "token": "fnos-tok-999",
                            "secret": "fnos-sec-888",
                            "user_guid": "u-fn-1",
                            "username": "admin"
                        }
                    }))
                }),
            )
            .route(
                "/v/api/v1/mediadb/list",
                get(|headers: HeaderMap| async move {
                    assert_eq!(
                        headers.get("Authorization").and_then(|v| v.to_str().ok()),
                        Some("fnos-tok-999")
                    );
                    Json(serde_json::json!({
                        "code": 0,
                        "data": [
                            { "guid": "mdb-1", "name": "飞牛 4K 电影", "category": "movie", "poster": "ab/cd/p.jpg" }
                        ]
                    }))
                }),
            )
            .route(
                "/v/api/v1/item/list",
                post(|| async {
                    Json(serde_json::json!({
                        "code": 0,
                        "data": {
                            "total": 1,
                            "list": [{
                                "guid": "fn-m1",
                                "title": "流浪地球 2",
                                "type": "Movie",
                                "vote_average": "8.3",
                                "release_date": "2023-01-22",
                                "poster": "aa/bb/wandering.jpg",
                                "duration": 10380,
                                "ts": 600
                            }]
                        }
                    }))
                }),
            )
            .route(
                "/v/api/v1/item/fn-m1",
                get(|| async {
                    Json(serde_json::json!({
                        "code": 0,
                        "data": {
                            "guid": "fn-m1",
                            "title": "流浪地球 2",
                            "type": "Movie",
                            "vote_average": 8.3,
                            "release_date": "2023-01-22",
                            "overview": "太阳危机下的行星发动机计划。",
                            "duration": 10380,
                            "ts": 600,
                            "media_guid": "mg-1"
                        }
                    }))
                }),
            )
            .route(
                "/v/api/v1/play/info",
                post(|| async {
                    Json(serde_json::json!({
                        "code": 0,
                        "data": {
                            "media_guid": "mg-1",
                            "play_link": "/v/api/v1/media/range/mg-1",
                            "duration": 10380,
                            "video_streams": [{ "index": 0, "codec_name": "hevc", "width": 3840, "height": 2160, "color_range_type": "HDR10" }],
                            "audio_streams": [{ "index": 1, "codec_name": "eac3", "language": "chi", "channels": 6, "is_default": true }],
                            "subtitle_streams": [{ "guid": "sub-1", "index": 2, "format": "srt", "language": "chi", "is_external": true }]
                        }
                    }))
                }),
            )
            .route(
                "/v/api/v1/play/record",
                post(|Json(body): Json<serde_json::Value>| async move {
                    assert_eq!(body["item_guid"], "fn-m1");
                    assert_eq!(body["ts"], 1200);
                    Json(serde_json::json!({ "code": 0, "data": {} }))
                }),
            );

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });

        let client = EmbyClient::new(sample_device()).unwrap();
        let base = normalize_base_url(&format!("http://{addr}")).unwrap();

        let login = client.fnos_login(&base, "admin", "pass123").await.unwrap();
        assert_eq!(login.server_name, "客厅飞牛 NAS");
        assert_eq!(login.token, "fnos-tok-999");

        let libs = client
            .fnos_get_libraries(&base, &login.token, &login.secret)
            .await
            .unwrap();
        assert_eq!(libs.len(), 1);
        assert!(libs[0]
            .image_tags
            .as_ref()
            .unwrap()
            .primary
            .as_deref()
            .unwrap()
            .contains("w=360"));

        let paged = client
            .fnos_get_items(
                &base,
                &login.token,
                &login.secret,
                "mdb-1",
                0,
                36,
                Some("CommunityRating"),
                Some("Descending"),
                None,
                None,
                None,
                None,
            )
            .await
            .unwrap();
        assert_eq!(paged.total_record_count, 1);
        assert_eq!(paged.items[0].community_rating, Some(8.3));

        let (_, pb) = client
            .fnos_resolve_playback(&base, &login.token, &login.secret, "fn-m1")
            .await
            .unwrap();
        assert!(pb.media_sources[0]
            .direct_stream_url
            .as_deref()
            .unwrap()
            .contains("/v/api/v1/media/range/mg-1"));

        client
            .fnos_report_progress(
                &base,
                &login.token,
                &login.secret,
                "fn-m1",
                "mg-1",
                1_200_000,
            )
            .await
            .unwrap();
    }

    #[tokio::test]
    async fn fnos_0_9_real_protocol_v2_login_redirect_stream_list_and_tolerant_fields() {
        let target_app = Router::new()
            .route(
                "/v/api/v1/sys/version",
                get(|| async {
                    Json(serde_json::json!({
                        "code": 0,
                        "data": { "version": "0.9.9", "mediasrvVersion": "0.8.46" }
                    }))
                }),
            )
            .route(
                "/v/api/v2/user/loginByPassword",
                post(|headers: HeaderMap, Json(body): Json<serde_json::Value>| async move {
                    let authx = headers
                        .get("authx")
                        .and_then(|v| v.to_str().ok())
                        .unwrap_or("");
                    assert!(authx.contains("sign="));
                    assert_eq!(
                        headers
                            .get("X-Trim-Client-Version")
                            .and_then(|v| v.to_str().ok()),
                        Some("640")
                    );
                    assert_eq!(body["username"], "media");
                    assert_eq!(body["password"], fnos_sha256_hex("pw123"));
                    Json(serde_json::json!({
                        "code": 0,
                        "data": { "token": "tok-real-099" }
                    }))
                }),
            )
            .route(
                "/v/api/v1/user/info",
                get(|| async {
                    Json(serde_json::json!({
                        "code": 0,
                        "data": { "guid": "u-guid-099", "username": "media" }
                    }))
                }),
            )
            .route(
                "/v/api/v1/server/info",
                get(|| async {
                    Json(serde_json::json!({
                        "code": 0,
                        "data": { "guid": "srv-guid-099", "name": "客厅飞牛媒体库" }
                    }))
                }),
            )
            .route(
                "/v/api/v1/item/mov-099",
                get(|| async {
                    Json(serde_json::json!({
                        "code": 0,
                        "data": {
                            "guid": "mov-099",
                            "title": "星际样本",
                            "type": "Movie",
                            "posters": "/7f/01/p.webp",
                            "backdrops": "/bf/08/b.webp",
                            "genres": [14, 3],
                            "runtime": 119,
                            "vote_average": "7.5",
                            "is_favorite": 1,
                            "is_watched": 0
                        }
                    }))
                }),
            )
            .route(
                "/v/api/v1/play/info",
                post(|| async {
                    Json(serde_json::json!({
                        "code": 0,
                        "data": {
                            "guid": "mov-099",
                            "media_guid": "mg-099",
                            "ts": 120
                        }
                    }))
                }),
            )
            .route(
                "/v/api/v1/stream/list/mov-099",
                get(|| async {
                    Json(serde_json::json!({
                        "code": 0,
                        "data": {
                            "files": [{ "guid": "mg-099", "file_name": "Sample.2160p.mkv", "size": 4471596340u64 }],
                            "video_streams": [{ "media_guid": "mg-099", "index": 0, "codec_name": "hevc", "width": 3840, "height": 1608, "duration": 7121, "bps": 4574792 }],
                            "audio_streams": [{ "media_guid": "mg-099", "index": 2, "codec_name": "eac3", "language": "chi", "channels": 6, "is_default": 1 }],
                            "subtitle_streams": [{ "media_guid": "mg-099", "guid": "sub-099", "index": 3, "format": "srt", "language": "chi", "is_default": 1, "is_external": 1 }]
                        }
                    }))
                }),
            )
            .route(
                "/v/api/v1/search/list",
                get(|uri: axum::http::Uri| async move {
                    let parsed =
                        Url::parse(&format!("http://localhost{uri}")).expect("valid test uri");
                    let q = parsed
                        .query_pairs()
                        .find(|(k, _)| k == "q")
                        .map(|(_, v)| v.into_owned());
                    assert_eq!(q.as_deref(), Some("星际"));
                    Json(serde_json::json!({
                        "code": 0,
                        "data": [{ "guid": "mov-099", "title": "星际样本", "type": "Movie", "genres": [3, 9], "poster": "/7f/01/p.webp" }]
                    }))
                }),
            );

        let target_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let target_addr = target_listener.local_addr().unwrap();
        tokio::spawn(async move { axum::serve(target_listener, target_app).await.unwrap() });

        // Simulate fnOS port 80 -> port 5666 same-host 302 redirect.
        let redir_target = format!("http://{target_addr}");
        let redir_app = Router::new().fallback(move |uri: axum::http::Uri| {
            let base = redir_target.clone();
            async move {
                (
                    axum::http::StatusCode::FOUND,
                    [(axum::http::header::LOCATION, format!("{base}{uri}"))],
                )
            }
        });
        let redir_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let redir_addr = redir_listener.local_addr().unwrap();
        tokio::spawn(async move { axum::serve(redir_listener, redir_app).await.unwrap() });

        let client = EmbyClient::new(sample_device()).unwrap();
        let entry_base = normalize_base_url(&format!("http://{redir_addr}")).unwrap();

        let login = client
            .fnos_login(&entry_base, "media", "pw123")
            .await
            .unwrap();
        assert_eq!(login.server_id, "srv-guid-099");
        assert_eq!(login.server_name, "客厅飞牛媒体库");
        assert_eq!(login.user_id, "u-guid-099");

        let resolved_base = normalize_base_url(&format!("http://{target_addr}")).unwrap();
        let (detail, pb) = client
            .fnos_resolve_playback(&resolved_base, &login.token, &login.secret, "mov-099")
            .await
            .unwrap();
        assert_eq!(detail.genres, vec!["爱情", "动画"]);
        assert!(detail
            .image_tags
            .as_ref()
            .and_then(|t| t.primary.as_deref())
            .is_some());
        assert!(detail
            .backdrop_image_tags
            .as_ref()
            .is_some_and(|v| !v.is_empty()));
        assert_eq!(
            pb.media_sources[0].name.as_deref(),
            Some("Sample.2160p.mkv")
        );
        assert!(pb.media_sources[0]
            .media_streams
            .iter()
            .any(|s| s.stream_type == "Audio" && s.is_default));
        assert!(pb.media_sources[0]
            .media_streams
            .iter()
            .any(|s| s.stream_type == "Subtitle" && s.is_external));

        let found = client
            .fnos_search(
                &resolved_base,
                &login.token,
                &login.secret,
                "星际",
                10,
                None,
            )
            .await
            .unwrap();
        assert_eq!(found.len(), 1);
        assert_eq!(found[0].id, "mov-099");
    }

    #[tokio::test]
    async fn fnos_item_list_excludes_episodes_parses_multi_ratings_and_negotiates_iso_hls() {
        use std::sync::{
            atomic::{AtomicU32, Ordering},
            Arc, Mutex,
        };

        let captured_list_body = Arc::new(Mutex::new(serde_json::Value::Null));
        let list_body_r = captured_list_body.clone();
        let play_stream_hits = Arc::new(AtomicU32::new(0));
        let play_stream_hits_r = play_stream_hits.clone();

        let app = Router::new()
            .route(
                "/v/api/v1/item/list",
                post(move |Json(body): Json<serde_json::Value>| {
                    let store = list_body_r.clone();
                    async move {
                        *store.lock().unwrap() = body;
                        Json(serde_json::json!({
                            "code": 0,
                            "data": {
                                "total": 3,
                                "list": [
                                    {
                                        "guid": "tv-1",
                                        "ancestor_guid": "mdb-tv",
                                        "title": "三体",
                                        "type": "TV",
                                        "douban_rating": "8.7",
                                        "tv_poster": "/img/3body.webp"
                                    },
                                    {
                                        "guid": "ep-leaked-1",
                                        "ancestor_guid": "mdb-tv",
                                        "tv_guid": "tv-1",
                                        "parent_guid": "sea-1",
                                        "title": "第 1 集",
                                        "type": "Episode",
                                        "still_path": "/img/ep1_still.webp",
                                        "ratings": { "douban": 8.9 }
                                    },
                                    {
                                        "guid": "tv-2",
                                        "ancestor_guid": "mdb-tv",
                                        "title": "漫长的季节",
                                        "type": "TV",
                                        "tmdb_score": 94,
                                        "poster": "/img/long_season.webp"
                                    }
                                ]
                            }
                        }))
                    }
                }),
            )
            .route(
                "/v/api/v1/item/iso-item-1",
                get(|| async {
                    Json(serde_json::json!({
                        "code": 0,
                        "data": {
                            "guid": "iso-item-1",
                            "ancestor_guid": "mdb-movie",
                            "title": "阿凡达 原盘",
                            "type": "Movie",
                            "ratings": { "tmdb": "7.9" },
                            "duration": 9720
                        }
                    }))
                }),
            )
            .route(
                "/v/api/v1/play/info",
                post(|| async {
                    Json(serde_json::json!({
                        "code": 0,
                        "data": {
                            "guid": "iso-item-1",
                            "media_guid": "mg-iso-1",
                            "duration": 9720
                        }
                    }))
                }),
            )
            .route(
                "/v/api/v1/stream/list/iso-item-1",
                get(|| async {
                    Json(serde_json::json!({
                        "code": 0,
                        "data": {
                            "files": [{
                                "guid": "mg-iso-1",
                                "file_name": "Avatar.2009.BluRay.ISO",
                                "path": "/vol1/movies/Avatar.2009.BluRay.ISO",
                                "size": 46_000_000_000u64
                            }],
                            "video_streams": [{ "guid": "vid-iso-1", "media_guid": "mg-iso-1", "index": 0, "codec_name": "h264", "width": 1920, "height": 1080 }],
                            "audio_streams": [{ "guid": "aud-iso-1", "media_guid": "mg-iso-1", "index": 1, "codec_name": "dts", "language": "eng", "is_default": 1 }],
                            "subtitle_streams": []
                        }
                    }))
                }),
            )
            .route(
                "/v/api/v1/play/play",
                post(move |Json(body): Json<serde_json::Value>| {
                    let hits = play_stream_hits_r.clone();
                    async move {
                        hits.fetch_add(1, Ordering::SeqCst);
                        assert_eq!(body["item_guid"], "iso-item-1");
                        assert_eq!(body["media_guid"], "mg-iso-1");
                        Json(serde_json::json!({
                            "code": 0,
                            "data": {
                                "play_link": "/v/media/mg-iso-1/preset.m3u8"
                            }
                        }))
                    }
                }),
            );

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });

        let client = EmbyClient::new(sample_device()).unwrap();
        let base = normalize_base_url(&format!("http://{addr}")).unwrap();

        let paged = client
            .fnos_get_items(
                &base,
                "tok",
                "sec",
                "mdb-tv",
                0,
                20,
                None,
                None,
                Some("Series"),
                None,
                None,
                None,
            )
            .await
            .unwrap();

        let sent = captured_list_body.lock().unwrap().clone();
        assert_eq!(sent["exclude_grouped_video"], 1);
        assert_eq!(sent["tags"]["type"], serde_json::json!(["TV"]));

        // Leaked Episode item must be filtered out of the series shelf list.
        assert_eq!(paged.items.len(), 2);
        assert!(paged.items.iter().all(|it| it.item_type == "Series"));
        assert_eq!(paged.items[0].community_rating, Some(8.7));
        assert!(paged.items[0].series_id.is_none());
        assert!(paged.items[0]
            .image_tags
            .as_ref()
            .and_then(|t| t.primary.as_deref())
            .is_some_and(|u| u.contains("/img/3body.webp")));
        // 94 -> normalized to 9.4 on 10-point scale
        assert_eq!(paged.items[1].community_rating, Some(9.4));

        let (iso_detail, iso_pb) = client
            .fnos_resolve_playback(&base, "tok", "sec", "iso-item-1")
            .await
            .unwrap();
        assert_eq!(iso_detail.community_rating, Some(7.9));
        assert!(iso_detail.series_id.is_none());
        assert_eq!(play_stream_hits.load(Ordering::SeqCst), 1);
        let src = &iso_pb.media_sources[0];
        assert!(!src.supports_direct_play);
        assert!(src.supports_transcoding);
        assert!(src
            .transcoding_url
            .as_deref()
            .is_some_and(|u| u.ends_with("/v/media/mg-iso-1/preset.m3u8")));
    }

    #[test]
    fn fnos_subtitle_url_rejects_query_and_traversal_and_stream_url_strips_same_origin_tokens() {
        let base = Url::parse("http://192.168.1.10:5666/").unwrap();
        assert_eq!(
            build_fnos_subtitle_url(&base, "sub-099_zh.srt").as_deref(),
            Some("http://192.168.1.10:5666/v/api/v1/subtitle/dl/sub-099_zh.srt")
        );
        // Reject query injection, path traversal, fragments, or encoded bypasses
        assert!(build_fnos_subtitle_url(&base, "sub-099?token=SECRET").is_none());
        assert!(build_fnos_subtitle_url(&base, "../admin?api_key=SECRET").is_none());
        assert!(build_fnos_subtitle_url(&base, "sub-099#frag").is_none());
        assert!(build_fnos_subtitle_url(&base, "sub%3Ftoken%3DSECRET").is_none());
        assert!(build_fnos_subtitle_url(&base, "..").is_none());

        // Stream URL strips same-origin credentials while preserving cross-origin pre-signed URLs
        let cleaned = resolve_fnos_stream_url(
            &base,
            "/v/api/v1/media/range/mg-1?authx=SEC_A&token=SEC_B&keep=1",
        )
        .unwrap();
        assert!(!cleaned.contains("SEC_A"));
        assert!(!cleaned.contains("SEC_B"));
        assert!(cleaned.contains("keep=1"));

        let cdn = resolve_fnos_stream_url(
            &base,
            "https://cdn.example.invalid/video.mkv?token=CDN_SIG_KEEP",
        )
        .unwrap();
        assert!(cdn.contains("CDN_SIG_KEEP"));
    }

    #[tokio::test]
    async fn fnos_get_items_favorite_uses_favorite_list_and_date_played_promotes_play_list() {
        use axum::routing::{get, post};
        use axum::{Json, Router};
        use tokio::net::TcpListener;

        let app = Router::new()
            .route(
                "/v/api/v1/favorite/list",
                post(|| async {
                    Json(serde_json::json!({
                        "code": 0,
                        "data": {
                            "list": [
                                {
                                    "guid": "fav-mov-2025",
                                    "title": "飞牛收藏新片",
                                    "type": "Movie",
                                    "ancestor_guid": "mdb-movie",
                                    "release_date": "2025-05-01",
                                    "vote_average": "8.8",
                                    "is_favorite": 1
                                },
                                {
                                    "guid": "fav-mov-2010",
                                    "title": "飞牛收藏老片",
                                    "type": "Movie",
                                    "ancestor_guid": "mdb-movie",
                                    "release_date": "2010-01-01",
                                    "vote_average": "9.1",
                                    "is_favorite": 1
                                }
                            ],
                            "total": 2
                        }
                    }))
                }),
            )
            .route(
                "/v/api/v1/play/list",
                get(|| async {
                    Json(serde_json::json!({
                        "code": 0,
                        "data": [
                            {
                                "guid": "ep-recent-1",
                                "tv_guid": "tv-recent-parent",
                                "tv_title": "雪中悍刀行",
                                "title": "第 5 集",
                                "type": "Episode",
                                "ancestor_guid": "mdb-tv",
                                "ts": 1200,
                                "duration": 2700,
                                "release_date": "2021-12-15"
                            }
                        ]
                    }))
                }),
            )
            .route(
                "/v/api/v1/item/list",
                post(|Json(body): Json<serde_json::Value>| async move {
                    // Simulate fnOS rejecting `sort_column: "play_time"` with code != 0
                    if body["sort_column"] == "play_time" {
                        return Json(serde_json::json!({
                            "code": 40001,
                            "msg": "invalid sort_column"
                        }));
                    }
                    Json(serde_json::json!({
                        "code": 0,
                        "data": {
                            "list": [
                                {
                                    "guid": "tv-unplayed-2026",
                                    "title": "未看新剧",
                                    "type": "TV",
                                    "ancestor_guid": "mdb-tv",
                                    "release_date": "2026-01-01",
                                    "watched": 0
                                }
                            ],
                            "total": 1
                        }
                    }))
                }),
            );

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });

        let client = EmbyClient::new(sample_device()).unwrap();
        let base = normalize_base_url(&format!("http://{addr}")).unwrap();

        // 1) Favorite + year bucket 2024+ -> queries favorite/list and filters accurately.
        let fav_resp = client
            .fnos_get_items(
                &base,
                "tok",
                "sec",
                "mdb-movie",
                0,
                42,
                Some("CommunityRating,SortName"),
                Some("Descending"),
                Some("Movie"),
                Some("IsFavorite"),
                Some(2024),
                None,
            )
            .await
            .unwrap();
        assert_eq!(fav_resp.total_record_count, 1);
        assert_eq!(fav_resp.items.len(), 1);
        assert_eq!(fav_resp.items[0].id, "fav-mov-2025");

        // 2) DatePlayed falls back when play_time fails and folds Episode into parent Series at front.
        let played_resp = client
            .fnos_get_items(
                &base,
                "tok",
                "sec",
                "mdb-tv",
                0,
                42,
                Some("DatePlayed,SortName"),
                Some("Descending"),
                Some("Series"),
                None,
                None,
                None,
            )
            .await
            .unwrap();
        assert_eq!(played_resp.items[0].id, "tv-recent-parent");
        assert_eq!(played_resp.items[0].name, "雪中悍刀行");
        assert_eq!(played_resp.items[0].item_type, "Series");
        assert_eq!(played_resp.items[1].id, "tv-unplayed-2026");
    }

    #[tokio::test]
    async fn fnos_get_items_never_sends_invalid_tags_and_filters_unplayed_and_year_cleanly() {
        use axum::routing::post;
        use axum::{Json, Router};
        use tokio::net::TcpListener;

        let app = Router::new().route(
            "/v/api/v1/item/list",
            post(|Json(body): Json<serde_json::Value>| async move {
                // Mirror real fnOS 0.9+ behavior: fail with code=-4 if unknown tag keys are passed!
                if let Some(tags) = body.get("tags").and_then(|v| v.as_object()) {
                    if tags.contains_key("watched")
                        || tags.contains_key("min_year")
                        || tags.contains_key("max_year")
                        || tags.contains_key("favorite")
                    {
                        return Json(serde_json::json!({
                            "code": -4,
                            "msg": "Internal Error"
                        }));
                    }
                }
                Json(serde_json::json!({
                    "code": 0,
                    "data": {
                        "list": [
                            {
                                "guid": "tv-2025-unwatched",
                                "title": "未看2025",
                                "type": "TV",
                                "release_date": "2025-02-01",
                                "watched": 0
                            },
                            {
                                "guid": "tv-2025-watched",
                                "title": "已看2025",
                                "type": "TV",
                                "release_date": "2025-03-01",
                                "watched": 1
                            },
                            {
                                "guid": "tv-2019-unwatched",
                                "title": "未看2019",
                                "type": "TV",
                                "release_date": "2019-06-01",
                                "watched": 0
                            }
                        ],
                        "total": 3
                    }
                }))
            }),
        );

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });

        let client = EmbyClient::new(sample_device()).unwrap();
        let base = normalize_base_url(&format!("http://{addr}")).unwrap();

        let resp = client
            .fnos_get_items(
                &base,
                "tok",
                "sec",
                "mdb-tv",
                0,
                42,
                Some("DateCreated,SortName"),
                Some("Descending"),
                Some("Series"),
                Some("IsUnplayed"),
                Some(2024),
                None,
            )
            .await
            .unwrap();
        assert_eq!(resp.total_record_count, 1);
        assert_eq!(resp.items.len(), 1);
        assert_eq!(resp.items[0].id, "tv-2025-unwatched");
    }
}
