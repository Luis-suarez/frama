use serde::de::{self, DeserializeOwned, Deserializer, MapAccess, SeqAccess, Visitor};
use serde::{Deserialize, Serialize};
use std::fmt;
use url::Url;

pub const TICKS_PER_MS: u64 = 10_000;

pub fn ticks_to_ms(ticks: u64) -> u64 {
    ticks / TICKS_PER_MS
}

pub fn ms_to_ticks(ms: u64) -> u64 {
    ms.saturating_mul(TICKS_PER_MS)
}

// --- Defensive serde deserializers for real-world Emby / Cuvee / reverse-proxy quirks ---

fn de_null_default<'de, D, T>(deserializer: D) -> Result<T, D::Error>
where
    D: Deserializer<'de>,
    T: DeserializeOwned + Default,
{
    Ok(Option::<T>::deserialize(deserializer)?.unwrap_or_default())
}

fn de_string_or_num_default<'de, D>(deserializer: D) -> Result<String, D::Error>
where
    D: Deserializer<'de>,
{
    struct StringOrNumVisitor;
    impl<'de> Visitor<'de> for StringOrNumVisitor {
        type Value = String;
        fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
            f.write_str("a string, number, or null")
        }
        fn visit_none<E: de::Error>(self) -> Result<Self::Value, E> {
            Ok(String::new())
        }
        fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> {
            Ok(String::new())
        }
        fn visit_str<E: de::Error>(self, v: &str) -> Result<Self::Value, E> {
            Ok(v.to_string())
        }
        fn visit_string<E: de::Error>(self, v: String) -> Result<Self::Value, E> {
            Ok(v)
        }
        fn visit_i64<E: de::Error>(self, v: i64) -> Result<Self::Value, E> {
            Ok(v.to_string())
        }
        fn visit_u64<E: de::Error>(self, v: u64) -> Result<Self::Value, E> {
            Ok(v.to_string())
        }
        fn visit_f64<E: de::Error>(self, v: f64) -> Result<Self::Value, E> {
            Ok(v.to_string())
        }
        fn visit_bool<E: de::Error>(self, v: bool) -> Result<Self::Value, E> {
            Ok(v.to_string())
        }
    }
    deserializer.deserialize_any(StringOrNumVisitor)
}

fn de_opt_string_flexible<'de, D>(deserializer: D) -> Result<Option<String>, D::Error>
where
    D: Deserializer<'de>,
{
    let s = de_string_or_num_default(deserializer)?;
    if s.is_empty() {
        Ok(None)
    } else {
        Ok(Some(s))
    }
}

fn de_bool_flexible<'de, D>(deserializer: D) -> Result<bool, D::Error>
where
    D: Deserializer<'de>,
{
    struct BoolVisitor;
    impl<'de> Visitor<'de> for BoolVisitor {
        type Value = bool;
        fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
            f.write_str("a bool, integer 0/1, string, or null")
        }
        fn visit_none<E: de::Error>(self) -> Result<Self::Value, E> {
            Ok(false)
        }
        fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> {
            Ok(false)
        }
        fn visit_bool<E: de::Error>(self, v: bool) -> Result<Self::Value, E> {
            Ok(v)
        }
        fn visit_i64<E: de::Error>(self, v: i64) -> Result<Self::Value, E> {
            Ok(v != 0)
        }
        fn visit_u64<E: de::Error>(self, v: u64) -> Result<Self::Value, E> {
            Ok(v != 0)
        }
        fn visit_str<E: de::Error>(self, v: &str) -> Result<Self::Value, E> {
            Ok(matches!(
                v.trim().to_ascii_lowercase().as_str(),
                "true" | "1"
            ))
        }
    }
    deserializer.deserialize_any(BoolVisitor)
}

fn de_opt_u64_flexible<'de, D>(deserializer: D) -> Result<Option<u64>, D::Error>
where
    D: Deserializer<'de>,
{
    struct OptU64Visitor;
    impl<'de> Visitor<'de> for OptU64Visitor {
        type Value = Option<u64>;
        fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
            f.write_str("an unsigned integer, float, numeric string, or null")
        }
        fn visit_none<E: de::Error>(self) -> Result<Self::Value, E> {
            Ok(None)
        }
        fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> {
            Ok(None)
        }
        fn visit_u64<E: de::Error>(self, v: u64) -> Result<Self::Value, E> {
            Ok(Some(v))
        }
        fn visit_i64<E: de::Error>(self, v: i64) -> Result<Self::Value, E> {
            Ok(u64::try_from(v).ok())
        }
        fn visit_f64<E: de::Error>(self, v: f64) -> Result<Self::Value, E> {
            if v.is_finite() && v >= 0.0 {
                Ok(Some(v as u64))
            } else {
                Ok(None)
            }
        }
        fn visit_str<E: de::Error>(self, v: &str) -> Result<Self::Value, E> {
            let trimmed = v.trim();
            if trimmed.is_empty() {
                return Ok(None);
            }
            if let Ok(u) = trimmed.parse::<u64>() {
                return Ok(Some(u));
            }
            if let Ok(f) = trimmed.parse::<f64>() {
                if f.is_finite() && f >= 0.0 {
                    return Ok(Some(f as u64));
                }
            }
            Ok(None)
        }
    }
    deserializer.deserialize_any(OptU64Visitor)
}

fn de_u64_flexible<'de, D>(deserializer: D) -> Result<u64, D::Error>
where
    D: Deserializer<'de>,
{
    Ok(de_opt_u64_flexible(deserializer)?.unwrap_or(0))
}

fn de_opt_u32_flexible<'de, D>(deserializer: D) -> Result<Option<u32>, D::Error>
where
    D: Deserializer<'de>,
{
    Ok(de_opt_u64_flexible(deserializer)?.and_then(|v| u32::try_from(v).ok()))
}

fn de_u32_flexible<'de, D>(deserializer: D) -> Result<u32, D::Error>
where
    D: Deserializer<'de>,
{
    Ok(de_opt_u32_flexible(deserializer)?.unwrap_or(0))
}

fn de_opt_f64_flexible<'de, D>(deserializer: D) -> Result<Option<f64>, D::Error>
where
    D: Deserializer<'de>,
{
    struct OptF64Visitor;
    impl<'de> Visitor<'de> for OptF64Visitor {
        type Value = Option<f64>;
        fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
            f.write_str("a float, integer, numeric string, or null")
        }
        fn visit_none<E: de::Error>(self) -> Result<Self::Value, E> {
            Ok(None)
        }
        fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> {
            Ok(None)
        }
        fn visit_f64<E: de::Error>(self, v: f64) -> Result<Self::Value, E> {
            Ok(v.is_finite().then_some(v))
        }
        fn visit_i64<E: de::Error>(self, v: i64) -> Result<Self::Value, E> {
            Ok(Some(v as f64))
        }
        fn visit_u64<E: de::Error>(self, v: u64) -> Result<Self::Value, E> {
            Ok(Some(v as f64))
        }
        fn visit_str<E: de::Error>(self, v: &str) -> Result<Self::Value, E> {
            Ok(v.trim().parse::<f64>().ok().filter(|f| f.is_finite()))
        }
    }
    deserializer.deserialize_any(OptF64Visitor)
}

pub(crate) fn de_opt_f32_flexible<'de, D>(deserializer: D) -> Result<Option<f32>, D::Error>
where
    D: Deserializer<'de>,
{
    Ok(de_opt_f64_flexible(deserializer)?.map(|v| v as f32))
}

/// Deserialize an object that some Emby-compatible gateways encode as `null` or `[]` when empty.
fn de_opt_object_or_empty_seq<'de, D, T>(deserializer: D) -> Result<Option<T>, D::Error>
where
    D: Deserializer<'de>,
    T: DeserializeOwned,
{
    struct ObjOrEmptySeqVisitor<T>(std::marker::PhantomData<T>);
    impl<'de, T: DeserializeOwned> Visitor<'de> for ObjOrEmptySeqVisitor<T> {
        type Value = Option<T>;
        fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
            f.write_str("a JSON object, null, or empty array")
        }
        fn visit_none<E: de::Error>(self) -> Result<Self::Value, E> {
            Ok(None)
        }
        fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> {
            Ok(None)
        }
        fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<Self::Value, A::Error> {
            while seq.next_element::<de::IgnoredAny>()?.is_some() {}
            Ok(None)
        }
        fn visit_map<A: MapAccess<'de>>(self, map: A) -> Result<Self::Value, A::Error> {
            T::deserialize(de::value::MapAccessDeserializer::new(map)).map(Some)
        }
    }
    deserializer.deserialize_any(ObjOrEmptySeqVisitor(std::marker::PhantomData))
}

#[derive(Debug, Clone, Deserialize, Serialize)]
#[serde(rename_all = "PascalCase")]
pub struct PublicSystemInfo {
    #[serde(default, deserialize_with = "de_string_or_num_default")]
    pub id: String,
    #[serde(default, deserialize_with = "de_string_or_num_default")]
    pub server_name: String,
    #[serde(default, deserialize_with = "de_string_or_num_default")]
    pub version: String,
}

#[derive(Debug, Clone, Deserialize, Serialize)]
#[serde(rename_all = "PascalCase")]
pub struct AuthResponse {
    pub user: AuthUser,
    #[serde(default, deserialize_with = "de_string_or_num_default")]
    pub access_token: String,
    #[serde(default, deserialize_with = "de_string_or_num_default")]
    pub server_id: String,
}

#[derive(Debug, Clone, Deserialize, Serialize)]
#[serde(rename_all = "PascalCase")]
pub struct AuthUser {
    #[serde(default, deserialize_with = "de_string_or_num_default")]
    pub id: String,
    #[serde(default, deserialize_with = "de_string_or_num_default")]
    pub name: String,
}

#[derive(Debug, Clone, Default, Deserialize, Serialize)]
#[serde(rename_all = "PascalCase")]
pub struct ItemsResponse {
    #[serde(default, deserialize_with = "de_null_default")]
    pub items: Vec<MediaItemDto>,
    #[serde(default, deserialize_with = "de_u32_flexible")]
    pub total_record_count: u32,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(untagged)]
pub enum LatestItemsResponse {
    Array(Vec<MediaItemDto>),
    Wrapped(ItemsResponse),
}

impl LatestItemsResponse {
    pub fn into_items(self) -> Vec<MediaItemDto> {
        match self {
            Self::Array(items) => items,
            Self::Wrapped(resp) => resp.items,
        }
    }
}

#[derive(Debug, Clone, Default, Deserialize, Serialize)]
#[serde(rename_all = "PascalCase")]
pub struct MediaItemDto {
    #[serde(default, deserialize_with = "de_string_or_num_default")]
    pub id: String,
    #[serde(default, deserialize_with = "de_string_or_num_default")]
    pub name: String,
    #[serde(
        rename = "Type",
        default,
        deserialize_with = "de_string_or_num_default"
    )]
    pub item_type: String,
    #[serde(default, deserialize_with = "de_opt_string_flexible")]
    pub collection_type: Option<String>,
    #[serde(default, deserialize_with = "de_opt_u32_flexible")]
    pub production_year: Option<u32>,
    #[serde(default, deserialize_with = "de_opt_string_flexible")]
    pub premiere_date: Option<String>,
    #[serde(
        default,
        alias = "communityRating",
        alias = "VoteAverage",
        alias = "vote_average",
        alias = "Rating",
        alias = "rating",
        alias = "Score",
        alias = "score",
        alias = "DoubanRating",
        deserialize_with = "de_opt_f32_flexible"
    )]
    pub community_rating: Option<f32>,
    #[serde(
        default,
        alias = "criticRating",
        deserialize_with = "de_opt_f32_flexible"
    )]
    pub critic_rating: Option<f32>,
    #[serde(default, deserialize_with = "de_opt_string_flexible")]
    pub overview: Option<String>,
    #[serde(
        default,
        alias = "officialRating",
        alias = "contentRating",
        alias = "ContentRating",
        deserialize_with = "de_opt_string_flexible"
    )]
    pub official_rating: Option<String>,
    #[serde(default, deserialize_with = "de_null_default")]
    pub genres: Vec<String>,
    #[serde(default, deserialize_with = "de_opt_string_flexible")]
    pub series_name: Option<String>,
    #[serde(default, deserialize_with = "de_opt_string_flexible")]
    pub parent_id: Option<String>,
    #[serde(default, deserialize_with = "de_opt_string_flexible")]
    pub series_id: Option<String>,
    #[serde(default, deserialize_with = "de_opt_string_flexible")]
    pub season_id: Option<String>,
    #[serde(default, deserialize_with = "de_opt_u32_flexible")]
    pub index_number: Option<u32>,
    #[serde(default, deserialize_with = "de_opt_u32_flexible")]
    pub parent_index_number: Option<u32>,
    #[serde(default, deserialize_with = "de_opt_u64_flexible")]
    pub run_time_ticks: Option<u64>,
    #[serde(default, deserialize_with = "de_opt_object_or_empty_seq")]
    pub image_tags: Option<ImageTagsDto>,
    #[serde(default, deserialize_with = "de_null_default")]
    pub backdrop_image_tags: Option<Vec<String>>,
    #[serde(default, deserialize_with = "de_opt_string_flexible")]
    pub parent_backdrop_item_id: Option<String>,
    #[serde(default, deserialize_with = "de_null_default")]
    pub parent_backdrop_image_tags: Option<Vec<String>>,
    #[serde(default, deserialize_with = "de_opt_string_flexible")]
    pub series_primary_image_tag: Option<String>,
    #[serde(default, deserialize_with = "de_opt_object_or_empty_seq")]
    pub user_data: Option<UserDataDto>,
    #[serde(default, deserialize_with = "de_null_default")]
    pub media_sources: Vec<MediaSourceDto>,
    #[serde(default, deserialize_with = "de_null_default")]
    pub people: Vec<PersonDto>,
    #[serde(default, deserialize_with = "de_null_default")]
    pub chapters: Vec<ChapterDto>,
}

#[derive(Debug, Clone, Default, Deserialize, Serialize)]
#[serde(rename_all = "PascalCase")]
pub struct PersonDto {
    #[serde(default, deserialize_with = "de_string_or_num_default")]
    pub id: String,
    #[serde(default, deserialize_with = "de_string_or_num_default")]
    pub name: String,
    #[serde(default, deserialize_with = "de_opt_string_flexible")]
    pub role: Option<String>,
    #[serde(rename = "Type", default, deserialize_with = "de_opt_string_flexible")]
    pub person_type: Option<String>,
    #[serde(default, deserialize_with = "de_opt_string_flexible")]
    pub primary_image_tag: Option<String>,
}

#[derive(Debug, Clone, Default, Deserialize, Serialize)]
#[serde(rename_all = "PascalCase")]
pub struct ChapterDto {
    #[serde(default, deserialize_with = "de_u64_flexible")]
    pub start_position_ticks: u64,
    #[serde(default, deserialize_with = "de_opt_string_flexible")]
    pub name: Option<String>,
}

#[derive(Debug, Clone, Default, Deserialize)]
pub struct GithubReleaseAssetDto {
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub browser_download_url: String,
    #[serde(default, deserialize_with = "de_u64_flexible")]
    pub size: u64,
    #[serde(default)]
    pub sha256: Option<String>,
}

#[derive(Debug, Clone, Default, Deserialize)]
pub struct GithubReleaseDto {
    #[serde(default)]
    pub tag_name: String,
    #[serde(default)]
    pub html_url: String,
    #[serde(default)]
    pub body: Option<String>,
    #[serde(default, deserialize_with = "de_null_default")]
    pub assets: Vec<GithubReleaseAssetDto>,
    // Optional direct LAN / custom OTA manifest fields:
    #[serde(default)]
    pub version: Option<String>,
    #[serde(default)]
    pub apk_url: Option<String>,
    #[serde(default)]
    pub sha256: Option<String>,
    #[serde(default, deserialize_with = "de_opt_u64_flexible")]
    pub size_bytes: Option<u64>,
    #[serde(default)]
    pub notes: Option<String>,
}

#[derive(Debug, Clone, Default, Deserialize, Serialize)]
#[serde(rename_all = "PascalCase")]
pub struct ImageTagsDto {
    #[serde(default, deserialize_with = "de_opt_string_flexible")]
    pub primary: Option<String>,
}

#[derive(Debug, Clone, Default, Deserialize, Serialize)]
#[serde(rename_all = "PascalCase")]
pub struct UserDataDto {
    #[serde(default, deserialize_with = "de_u64_flexible")]
    pub playback_position_ticks: u64,
    #[serde(default, deserialize_with = "de_opt_f64_flexible")]
    pub played_percentage: Option<f64>,
    #[serde(default, deserialize_with = "de_bool_flexible")]
    pub played: bool,
    #[serde(default, deserialize_with = "de_bool_flexible")]
    pub is_favorite: bool,
    #[serde(default, deserialize_with = "de_opt_string_flexible")]
    pub last_played_date: Option<String>,
}

#[derive(Debug, Clone, Default, Deserialize, Serialize)]
#[serde(rename_all = "PascalCase")]
pub struct MediaSourceDto {
    #[serde(default, deserialize_with = "de_string_or_num_default")]
    pub id: String,
    #[serde(default, deserialize_with = "de_opt_string_flexible")]
    pub name: Option<String>,
    #[serde(default, deserialize_with = "de_opt_string_flexible")]
    pub path: Option<String>,
    #[serde(default, deserialize_with = "de_opt_string_flexible")]
    pub container: Option<String>,
    #[serde(default, deserialize_with = "de_opt_string_flexible")]
    pub video_type: Option<String>,
    #[serde(default, deserialize_with = "de_opt_string_flexible")]
    pub iso_type: Option<String>,
    #[serde(default, deserialize_with = "de_opt_u64_flexible")]
    pub size: Option<u64>,
    #[serde(default, deserialize_with = "de_opt_u64_flexible")]
    pub bitrate: Option<u64>,
    #[serde(default, deserialize_with = "de_opt_u64_flexible")]
    pub run_time_ticks: Option<u64>,
    #[serde(default, deserialize_with = "de_bool_flexible")]
    pub supports_direct_play: bool,
    #[serde(default, deserialize_with = "de_bool_flexible")]
    pub supports_direct_stream: bool,
    #[serde(default, deserialize_with = "de_bool_flexible")]
    pub supports_transcoding: bool,
    #[serde(default, deserialize_with = "de_opt_string_flexible")]
    pub direct_stream_url: Option<String>,
    #[serde(default, deserialize_with = "de_opt_string_flexible")]
    pub transcoding_url: Option<String>,
    #[serde(default, deserialize_with = "de_opt_string_flexible")]
    pub transcoding_sub_protocol: Option<String>,
    #[serde(default, deserialize_with = "de_opt_string_flexible")]
    pub transcoding_container: Option<String>,
    #[serde(default, deserialize_with = "de_null_default")]
    pub media_streams: Vec<MediaStreamDto>,
}

#[derive(Debug, Clone, Default, Deserialize, Serialize)]
#[serde(rename_all = "PascalCase")]
pub struct MediaStreamDto {
    #[serde(default, deserialize_with = "de_u32_flexible")]
    pub index: u32,
    #[serde(
        rename = "Type",
        default,
        deserialize_with = "de_string_or_num_default"
    )]
    pub stream_type: String,
    #[serde(default, deserialize_with = "de_opt_string_flexible")]
    pub codec: Option<String>,
    #[serde(default, deserialize_with = "de_opt_string_flexible")]
    pub language: Option<String>,
    #[serde(default, deserialize_with = "de_opt_string_flexible")]
    pub display_title: Option<String>,
    #[serde(default, deserialize_with = "de_opt_string_flexible")]
    pub title: Option<String>,
    #[serde(default, deserialize_with = "de_opt_u32_flexible")]
    pub channels: Option<u32>,
    #[serde(default, deserialize_with = "de_opt_u32_flexible")]
    pub width: Option<u32>,
    #[serde(default, deserialize_with = "de_opt_u32_flexible")]
    pub height: Option<u32>,
    #[serde(default, deserialize_with = "de_opt_string_flexible")]
    pub video_range: Option<String>,
    #[serde(default, deserialize_with = "de_opt_u64_flexible")]
    pub bit_rate: Option<u64>,
    #[serde(default, deserialize_with = "de_bool_flexible")]
    pub is_default: bool,
    #[serde(default, deserialize_with = "de_bool_flexible")]
    pub is_forced: bool,
    #[serde(default, deserialize_with = "de_bool_flexible")]
    pub is_external: bool,
    #[serde(default, deserialize_with = "de_opt_string_flexible")]
    pub delivery_url: Option<String>,
}

#[derive(Debug, Clone, Default, Deserialize, Serialize)]
#[serde(rename_all = "PascalCase")]
pub struct PlaybackInfoResponse {
    #[serde(default, deserialize_with = "de_string_or_num_default")]
    pub play_session_id: String,
    #[serde(default, deserialize_with = "de_null_default")]
    pub media_sources: Vec<MediaSourceDto>,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "PascalCase")]
pub struct PlaybackReportBody {
    pub item_id: String,
    pub media_source_id: String,
    pub play_session_id: String,
    pub position_ticks: u64,
    pub is_paused: bool,
    pub can_seek: bool,
    pub play_method: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub event_name: Option<String>,
}

/// Check whether two URLs share identical origin (`scheme`, `host`, and effective `port`).
pub fn is_same_origin(a: &Url, b: &Url) -> bool {
    a.scheme().eq_ignore_ascii_case(b.scheme())
        && a.host_str()
            .zip(b.host_str())
            .is_some_and(|(ha, hb)| ha.eq_ignore_ascii_case(hb))
        && a.port_or_known_default() == b.port_or_known_default()
}

/// Build an Emby Primary poster URL enforcing `maxWidth` to protect low-RAM TVs.
pub fn build_primary_image_url(
    base_url: &Url,
    item_id: &str,
    tag: Option<&str>,
    max_width: u32,
) -> Option<String> {
    let clamped_width = max_width.clamp(120, 720);
    let mut url = base_url
        .join(&format!("Items/{item_id}/Images/Primary"))
        .ok()?;
    {
        let mut q = url.query_pairs_mut();
        q.append_pair("maxWidth", &clamped_width.to_string());
        q.append_pair("quality", "80");
        if let Some(t) = tag.filter(|v| !v.is_empty()) {
            q.append_pair("tag", t);
        }
    }
    Some(url.to_string())
}

/// Build an Emby Backdrop URL enforcing `maxWidth` (capped at 1280px for TV memory safety).
pub fn build_backdrop_image_url(
    base_url: &Url,
    item_id: &str,
    tag: Option<&str>,
    max_width: u32,
) -> Option<String> {
    let clamped_width = max_width.clamp(480, 1280);
    let mut url = base_url
        .join(&format!("Items/{item_id}/Images/Backdrop/0"))
        .ok()?;
    {
        let mut q = url.query_pairs_mut();
        q.append_pair("maxWidth", &clamped_width.to_string());
        q.append_pair("quality", "75");
        if let Some(t) = tag.filter(|v| !v.is_empty()) {
            q.append_pair("tag", t);
        }
    }
    Some(url.to_string())
}

/// Join a server-supplied relative delivery URL safely onto `base_url`, preserving any `/emby/` base path.
fn join_emby_relative_url(base_url: &Url, raw: &str) -> Option<Url> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    if trimmed.starts_with("http://") || trimmed.starts_with("https://") {
        return Url::parse(trimmed).ok();
    }
    let without_leading_slash = trimmed.trim_start_matches('/');
    let base_path_trimmed = base_url.path().trim_matches('/');
    let rel = if !base_path_trimmed.is_empty()
        && without_leading_slash
            .to_ascii_lowercase()
            .starts_with(&format!("{}/", base_path_trimmed.to_ascii_lowercase()))
    {
        &without_leading_slash[base_path_trimmed.len() + 1..]
    } else {
        without_leading_slash
    };
    base_url.join(rel).ok()
}

const MAX_CREDENTIAL_STRIP_DEPTH: u8 = 4;

fn is_sensitive_same_origin_query_key(key: &str) -> bool {
    matches!(
        key.trim().to_ascii_lowercase().as_str(),
        "api_key"
            | "apikey"
            | "x-emby-token"
            | "x-plex-token"
            | "trim-mc-token"
            | "authx"
            | "token"
            | "access_token"
            | "accesstoken"
            | "password"
            | "pw"
            | "secret"
            | "signature"
            | "sig"
            | "sign"
            | "key"
            | "policy"
            | "expires"
            | "ossaccesskeyid"
            | "x-amz-signature"
            | "x-amz-credential"
            | "x-amz-security-token"
            | "u"
    )
}

fn origin_root_url(base_url: &Url) -> Option<Url> {
    let host = base_url.host_str()?;
    let formatted_host = if host.contains(':') && !host.starts_with('[') {
        format!("[{host}]")
    } else {
        host.to_string()
    };
    let origin = match base_url.port() {
        Some(port) => format!("{}://{}:{}/", base_url.scheme(), formatted_host, port),
        None => format!("{}://{}/", base_url.scheme(), formatted_host),
    };
    Url::parse(&origin).ok()
}

fn percent_decode_once(input: &str) -> Option<String> {
    if !input.contains('%') {
        return None;
    }
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    let mut decoded_any = false;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            let hi = (bytes[i + 1] as char).to_digit(16);
            let lo = (bytes[i + 2] as char).to_digit(16);
            if let (Some(h), Some(l)) = (hi, lo) {
                out.push(((h << 4) | l) as u8);
                i += 3;
                decoded_any = true;
                continue;
            }
        }
        out.push(bytes[i]);
        i += 1;
    }
    if !decoded_any {
        return None;
    }
    String::from_utf8(out).ok()
}

fn is_plain_safe_scalar(value: &str) -> bool {
    !value.contains('?')
        && !value.contains('=')
        && !value.contains('%')
        && !value.contains('@')
        && !value.contains("://")
        && !value.trim_start().starts_with("//")
}

fn format_protocol_relative(url: &Url) -> String {
    let mut out = String::from("//");
    if let Some(host) = url.host_str() {
        if host.contains(':') && !host.starts_with('[') {
            out.push('[');
            out.push_str(host);
            out.push(']');
        } else {
            out.push_str(host);
        }
    }
    if let Some(port) = url.port() {
        out.push(':');
        out.push_str(&port.to_string());
    }
    out.push_str(url.path());
    if let Some(q) = url.query().filter(|q| !q.is_empty()) {
        out.push('?');
        out.push_str(q);
    }
    if let Some(f) = url.fragment() {
        out.push('#');
        out.push_str(f);
    }
    out
}

/// Sanitize a single query parameter value that may contain a nested URL, protocol-relative URL,
/// server-relative path, or multi-encoded payload.
/// Returns `None` (fail-closed drop) when recursion or decoding budgets are exhausted on a value
/// that cannot be proven credential-free.
fn sanitize_nested_query_value(base_url: &Url, raw_value: &str, depth: u8) -> Option<String> {
    let trimmed = raw_value.trim();
    if trimmed.is_empty() {
        return Some(raw_value.to_string());
    }
    if depth >= MAX_CREDENTIAL_STRIP_DEPTH {
        return if is_plain_safe_scalar(trimmed) {
            Some(raw_value.to_string())
        } else {
            None
        };
    }

    // Try direct inspection first, then up to 2 bounded percent-decoding passes for double-encoded
    // nested URLs (e.g. `url=%252Flibrary%252Fthumb%253FX-Plex-Token%253DSECRET`).
    let mut candidate = trimmed.to_string();
    for pass in 0..=2 {
        let lower = candidate.to_ascii_lowercase();
        if lower.starts_with("http://") || lower.starts_with("https://") {
            let Ok(mut parsed) = Url::parse(&candidate) else {
                return None;
            };
            if is_same_origin(base_url, &parsed) {
                let before = parsed.to_string();
                strip_same_origin_url_credentials_bounded(base_url, &mut parsed, depth);
                let after = parsed.to_string();
                if after != before {
                    return Some(after);
                }
                return Some(raw_value.to_string());
            }
            // Cross-origin URL (e.g. CDN pre-signed target): never touch its query parameters.
            return Some(raw_value.to_string());
        } else if candidate.starts_with("//") {
            let synthetic = format!("{}:{candidate}", base_url.scheme());
            let Ok(mut parsed) = Url::parse(&synthetic) else {
                return None;
            };
            if is_same_origin(base_url, &parsed) {
                let before = parsed.to_string();
                strip_same_origin_url_credentials_bounded(base_url, &mut parsed, depth);
                let after = parsed.to_string();
                if after != before {
                    return Some(format_protocol_relative(&parsed));
                }
                return Some(raw_value.to_string());
            }
            // Cross-origin protocol-relative CDN URL: preserve untouched.
            return Some(raw_value.to_string());
        } else if candidate.contains('?') {
            let cleaned =
                strip_same_origin_relative_path_credentials_bounded(base_url, &candidate, depth);
            if cleaned != candidate {
                return Some(cleaned);
            }
            if pass == 0 {
                return Some(raw_value.to_string());
            }
            return Some(cleaned);
        }

        if pass < 2 {
            if let Some(decoded) = percent_decode_once(&candidate) {
                if decoded != candidate {
                    candidate = decoded;
                    continue;
                }
            }
            break;
        } else if percent_decode_once(&candidate).is_some() {
            // Still percent-encoded after 2 decoding passes (3+ layers of encoding): fail-closed.
            return None;
        }
    }
    Some(raw_value.to_string())
}

fn strip_same_origin_relative_path_credentials_bounded(
    base_url: &Url,
    raw_path: &str,
    depth: u8,
) -> String {
    let trimmed = raw_path.trim();
    if trimmed.is_empty() {
        return String::new();
    }

    // Protocol-relative URL (`//host/path?...`): resolve authority against base scheme so
    // cross-origin CDNs are preserved untouched while same-origin userinfo + query secrets are stripped.
    if trimmed.starts_with("//") {
        let synthetic = format!("{}:{trimmed}", base_url.scheme());
        if let Ok(mut parsed) = Url::parse(&synthetic) {
            if !is_same_origin(base_url, &parsed) {
                return trimmed.to_string();
            }
            if depth >= MAX_CREDENTIAL_STRIP_DEPTH {
                let _ = parsed.set_username("");
                let _ = parsed.set_password(None);
                parsed.set_query(None);
                return format_protocol_relative(&parsed);
            }
            strip_same_origin_url_credentials_bounded(base_url, &mut parsed, depth);
            return format_protocol_relative(&parsed);
        }
    }

    let (without_frag, frag) = match trimmed.split_once('#') {
        Some((before, f)) => (before, Some(f)),
        None => (trimmed, None),
    };

    if depth >= MAX_CREDENTIAL_STRIP_DEPTH {
        // Fail-closed: drop any query portion or encoded payload we cannot safely inspect within
        // the recursion budget.
        let path_only = without_frag
            .split_once('?')
            .map_or(without_frag, |(p, _)| p);
        if path_only.contains('%') || path_only.contains('=') || path_only.contains('@') {
            return String::new();
        }
        let mut rebuilt = String::from(path_only);
        if let Some(f) = frag {
            rebuilt.push('#');
            rebuilt.push_str(f);
        }
        return rebuilt;
    }

    // Handle encoded relative paths (e.g. `%2Flibrary%2Fthumb%3FX-Plex-Token%3DSECRET`) when no
    // literal `?` is present yet.
    if !trimmed.contains('?') && trimmed.contains('%') {
        let mut decoded = trimmed.to_string();
        for pass in 0..=2 {
            if pass < 2 {
                if let Some(next) = percent_decode_once(&decoded) {
                    if next == decoded {
                        break;
                    }
                    decoded = next;
                    if decoded.starts_with("//")
                        || decoded.to_ascii_lowercase().starts_with("http://")
                        || decoded.to_ascii_lowercase().starts_with("https://")
                        || decoded.contains('?')
                    {
                        let cleaned = strip_same_origin_relative_path_credentials_bounded(
                            base_url,
                            &decoded,
                            depth + 1,
                        );
                        if cleaned != decoded {
                            return cleaned;
                        }
                        break;
                    }
                } else {
                    break;
                }
            } else if percent_decode_once(&decoded).is_some() {
                // Fail-closed on 3+ layers of percent encoding in a relative path.
                return String::new();
            }
        }
        return trimmed.to_string();
    }

    let Some((path_only, raw_query)) = without_frag.split_once('?') else {
        return trimmed.to_string();
    };
    let Some(mut tmp) = origin_root_url(base_url) else {
        return String::from(path_only);
    };
    tmp.set_query(Some(raw_query));
    strip_same_origin_url_credentials_bounded(base_url, &mut tmp, depth);

    let mut rebuilt = String::from(path_only);
    if let Some(q) = tmp.query().filter(|q| !q.is_empty()) {
        rebuilt.push('?');
        rebuilt.push_str(q);
    }
    if let Some(f) = frag {
        rebuilt.push('#');
        rebuilt.push_str(f);
    }
    rebuilt
}

fn strip_same_origin_url_credentials_bounded(base_url: &Url, url: &mut Url, depth: u8) {
    if !is_same_origin(base_url, url) {
        return;
    }
    if !url.username().is_empty() {
        let _ = url.set_username("");
    }
    if url.password().is_some() {
        let _ = url.set_password(None);
    }
    if url.query().is_none() {
        return;
    }
    if depth >= MAX_CREDENTIAL_STRIP_DEPTH {
        // Fail-closed: strip entire query when recursion budget is exhausted on a same-origin URL.
        url.set_query(None);
        return;
    }
    let filtered: Vec<(String, String)> = url
        .query_pairs()
        .filter(|(k, _)| !is_sensitive_same_origin_query_key(k))
        .filter_map(|(k, v)| {
            let cleaned_val = sanitize_nested_query_value(base_url, &v, depth + 1)?;
            Some((k.into_owned(), cleaned_val))
        })
        .collect();
    if filtered.is_empty() {
        url.set_query(None);
    } else {
        url.query_pairs_mut().clear().extend_pairs(filtered);
    }
}

/// Strip same-origin credentials (`api_key`, `X-Emby-Token`, `X-Plex-Token`, `authx`, `token`,
/// `AccessToken`, `password`, etc.) from top-level and bounded nested/double-encoded query
/// parameters while leaving cross-origin pre-signed CDN URLs untouched.
pub fn strip_same_origin_url_credentials(base_url: &Url, url: &mut Url) {
    strip_same_origin_url_credentials_bounded(base_url, url, 0);
}

/// Strip same-origin credentials from a server-relative path without prepending any reverse-proxy
/// subpath from `base_url` (e.g. keeps `/library/metadata/9/thumb/1` intact even when `base_url`
/// is `https://example.invalid/plex/`).
pub(crate) fn strip_same_origin_relative_path_credentials(
    base_url: &Url,
    raw_path: &str,
) -> String {
    strip_same_origin_relative_path_credentials_bounded(base_url, raw_path, 0)
}

/// Detect disc image / optical folder sources (Blu-ray/DVD `.iso` or BDMV) that Media3 cannot
/// demux as raw byte ranges and must instead play via a server-side HLS remux/transcode stream.
pub fn is_disc_image_media_source(source: &MediaSourceDto) -> bool {
    if source
        .iso_type
        .as_deref()
        .map(str::trim)
        .is_some_and(|v| !v.is_empty())
    {
        return true;
    }
    if source.video_type.as_deref().is_some_and(|vt| {
        matches!(
            vt.trim().to_ascii_lowercase().as_str(),
            "iso" | "bluray" | "dvd"
        )
    }) {
        return true;
    }
    if source.container.as_deref().is_some_and(|c| {
        matches!(
            c.trim().to_ascii_lowercase().as_str(),
            "iso" | "bluray" | "blurayiso" | "dvd" | "dvdiso" | "bdmv" | "video_ts"
        )
    }) {
        return true;
    }
    for candidate in [source.path.as_deref(), source.name.as_deref()]
        .into_iter()
        .flatten()
    {
        let lower = candidate.trim().to_ascii_lowercase();
        if lower.ends_with(".iso") {
            return true;
        }
    }
    false
}

/// Returns true when `raw` points to an HLS playlist (`.m3u8` / `master.m3u8` / `preset.m3u8`).
pub fn is_hls_stream_url(raw: &str) -> bool {
    let lower = raw.trim().to_ascii_lowercase();
    let without_query = lower.split(['?', '#']).next().unwrap_or(&lower);
    without_query.ends_with(".m3u8") || lower.contains(".m3u8?") || lower.contains(".m3u8&")
}

/// Resolve a server-supplied HLS / transcoding URL safely onto `base_url` while stripping any
/// same-origin plaintext `api_key` / token query parameters (same-origin HTTP interceptors inject auth headers).
pub fn build_transcoding_stream_url(
    base_url: &Url,
    transcoding_url: Option<&str>,
) -> Option<String> {
    let raw = transcoding_url?.trim();
    if raw.is_empty() {
        return None;
    }
    let mut resolved = join_emby_relative_url(base_url, raw)?;
    strip_same_origin_url_credentials(base_url, &mut resolved);
    Some(resolved.to_string())
}

/// Build an original-quality Direct Play stream URL (never embeds plaintext tokens in query;
/// same-origin HTTP interceptors inject auth headers and strip them on cross-origin 302).
pub fn build_direct_stream_url(
    base_url: &Url,
    item_id: &str,
    media_source_id: &str,
    play_session_id: &str,
    _access_token: &str,
    direct_stream_url: Option<&str>,
) -> Option<String> {
    if let Some(raw) = direct_stream_url.filter(|s| !s.trim().is_empty()) {
        if let Some(mut resolved) = join_emby_relative_url(base_url, raw) {
            strip_same_origin_url_credentials(base_url, &mut resolved);
            return Some(resolved.to_string());
        }
    }
    let mut url = base_url.join(&format!("Videos/{item_id}/stream")).ok()?;
    {
        let mut q = url.query_pairs_mut();
        q.append_pair("Static", "true");
        q.append_pair("MediaSourceId", media_source_id);
        if !play_session_id.is_empty() {
            q.append_pair("PlaySessionId", play_session_id);
        }
    }
    Some(url.to_string())
}

/// Map Emby subtitle codec name to canonical stream extension & MIME type.
pub fn normalize_subtitle_format(codec: Option<&str>) -> (&'static str, &'static str) {
    match codec.unwrap_or("srt").trim().to_ascii_lowercase().as_str() {
        "subrip" | "srt" => ("srt", "application/x-subrip"),
        "vtt" | "webvtt" => ("vtt", "text/vtt"),
        "ass" | "ssa" => ("ass", "text/x-ssa"),
        "ttml" => ("ttml", "application/ttml+xml"),
        _ => ("srt", "application/x-subrip"),
    }
}

/// Build an external subtitle URL (never embeds plaintext tokens in query;
/// same-origin HTTP interceptors inject auth headers and strip them on cross-origin 302).
pub fn build_external_subtitle_url(
    base_url: &Url,
    item_id: &str,
    media_source_id: &str,
    stream_index: u32,
    codec: Option<&str>,
    _access_token: &str,
    delivery_url: Option<&str>,
) -> Option<(String, &'static str, &'static str)> {
    let (ext, mime) = normalize_subtitle_format(codec);
    if let Some(raw) = delivery_url.filter(|s| !s.trim().is_empty()) {
        if let Some(mut resolved) = join_emby_relative_url(base_url, raw) {
            strip_same_origin_url_credentials(base_url, &mut resolved);
            return Some((resolved.to_string(), ext, mime));
        }
    }
    let url = base_url
        .join(&format!(
            "Videos/{item_id}/{media_source_id}/Subtitles/{stream_index}/Stream.{ext}"
        ))
        .ok()?;
    Some((url.to_string(), ext, mime))
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "PascalCase")]
pub struct RemoteSubtitleInfoDto {
    #[serde(default, deserialize_with = "de_string_or_num_default")]
    pub id: String,
    #[serde(default, deserialize_with = "de_string_or_num_default")]
    pub name: String,
    #[serde(default, deserialize_with = "de_opt_string_flexible")]
    pub provider_name: Option<String>,
    #[serde(default, deserialize_with = "de_opt_string_flexible")]
    pub format: Option<String>,
    #[serde(default, deserialize_with = "de_opt_string_flexible")]
    pub three_letter_iso_language_name: Option<String>,
    #[serde(default, deserialize_with = "de_opt_u64_flexible")]
    pub download_count: Option<u64>,
    #[serde(default, deserialize_with = "de_opt_f32_flexible")]
    pub community_rating: Option<f32>,
    #[serde(default, deserialize_with = "de_bool_flexible")]
    pub is_hash_match: bool,
}

/// Returns true when `latest` is strictly newer than `current` (SemVer 2.0 pre-release & build metadata aware).
pub fn is_newer_semver(current: &str, latest: &str) -> bool {
    #[derive(Debug, PartialEq, Eq)]
    enum PreToken {
        Num(u64),
        Text(String),
    }

    fn split_alnum_tokens(ident: &str) -> Vec<PreToken> {
        let mut tokens = Vec::new();
        let mut chars = ident.chars().peekable();
        while let Some(&ch) = chars.peek() {
            if ch.is_ascii_digit() {
                let mut num = String::new();
                while let Some(&c) = chars.peek() {
                    if c.is_ascii_digit() {
                        num.push(c);
                        chars.next();
                    } else {
                        break;
                    }
                }
                if let Ok(v) = num.parse::<u64>() {
                    tokens.push(PreToken::Num(v));
                } else {
                    tokens.push(PreToken::Text(num));
                }
            } else {
                let mut txt = String::new();
                while let Some(&c) = chars.peek() {
                    if !c.is_ascii_digit() {
                        txt.push(c);
                        chars.next();
                    } else {
                        break;
                    }
                }
                tokens.push(PreToken::Text(txt));
            }
        }
        tokens
    }

    fn cmp_prerelease_ident(a: &str, b: &str) -> std::cmp::Ordering {
        use std::cmp::Ordering;
        match (a.parse::<u64>(), b.parse::<u64>()) {
            (Ok(na), Ok(nb)) => na.cmp(&nb),
            // SemVer 2.0 §11.4.3: numeric identifiers always have lower precedence than non-numeric.
            (Ok(_), Err(_)) => Ordering::Less,
            (Err(_), Ok(_)) => Ordering::Greater,
            (Err(_), Err(_)) => {
                // Compare mixed tokens naturally so both `beta.2 < beta.10` and `rc2 < rc10` hold.
                let ta = split_alnum_tokens(a);
                let tb = split_alnum_tokens(b);
                for (xa, xb) in ta.iter().zip(tb.iter()) {
                    let ord = match (xa, xb) {
                        (PreToken::Num(na), PreToken::Num(nb)) => na.cmp(nb),
                        (PreToken::Text(sa), PreToken::Text(sb)) => sa.cmp(sb),
                        (PreToken::Num(_), PreToken::Text(_)) => Ordering::Less,
                        (PreToken::Text(_), PreToken::Num(_)) => Ordering::Greater,
                    };
                    if ord != Ordering::Equal {
                        return ord;
                    }
                }
                ta.len().cmp(&tb.len())
            }
        }
    }

    fn cmp_prerelease(a: &str, b: &str) -> std::cmp::Ordering {
        let mut ia = a.split('.');
        let mut ib = b.split('.');
        loop {
            match (ia.next(), ib.next()) {
                (Some(pa), Some(pb)) => {
                    let ord = cmp_prerelease_ident(pa, pb);
                    if ord != std::cmp::Ordering::Equal {
                        return ord;
                    }
                }
                (None, None) => return std::cmp::Ordering::Equal,
                (None, Some(_)) => return std::cmp::Ordering::Less,
                (Some(_), None) => return std::cmp::Ordering::Greater,
            }
        }
    }

    fn parse(raw: &str) -> Option<((u32, u32, u32), Option<String>)> {
        let stripped = raw.trim().trim_start_matches(['v', 'V']);
        if stripped.is_empty() {
            return None;
        }
        // SemVer 2.0 §10: build metadata after `+` MUST be ignored when determining precedence.
        let without_build = stripped.split_once('+').map(|(v, _)| v).unwrap_or(stripped);
        let (core, pre) = match without_build.split_once('-') {
            Some((c, p)) if !p.is_empty() => (c, Some(p.to_ascii_lowercase())),
            Some((c, _)) => (c, None),
            None => (without_build, None),
        };
        let mut nums = core.split('.').map(|s| s.parse::<u32>().ok());
        let major = nums.next()??;
        let minor = nums.next().unwrap_or(Some(0))?;
        let patch = nums.next().unwrap_or(Some(0))?;
        Some(((major, minor, patch), pre))
    }

    let Some((cur_num, cur_pre)) = parse(current) else {
        return false;
    };
    let Some((lat_num, lat_pre)) = parse(latest) else {
        return false;
    };
    if lat_num != cur_num {
        return lat_num > cur_num;
    }
    match (cur_pre.as_deref(), lat_pre.as_deref()) {
        (None, None) => false,
        (Some(_), None) => true,
        (None, Some(_)) => false,
        (Some(cp), Some(lp)) => cmp_prerelease(lp, cp) == std::cmp::Ordering::Greater,
    }
}

pub fn normalize_sha256_hex(raw: &str) -> Option<String> {
    let trimmed = raw.trim().to_ascii_lowercase();
    if trimmed.len() == 64 && trimmed.bytes().all(|b| b.is_ascii_hexdigit()) {
        Some(trimmed)
    } else {
        None
    }
}

/// Choose the most compatible APK asset for `preferred_abi`:
/// 1) Flavor-scoped match: `"mobile:<abi>"` restricts candidates to APKs containing `"mobile"`,
///    while legacy unscoped `"<abi>"` (Android TV) prefers non-mobile APKs so dual-APK releases
///    never cross-install between TV and phone/tablet.
/// 2) Exact ABI match (e.g. `armeabi-v7a` for TCL/Sony 32-bit Android TV, `arm64-v8a` for phones)
/// 3) Universal APK (`universal` or ABI-agnostic `.apk`)
///
/// Never returns an incompatible architecture-specific APK.
pub fn select_apk_asset<'a>(
    assets: &'a [GithubReleaseAssetDto],
    preferred_abi: &str,
) -> Option<&'a GithubReleaseAssetDto> {
    let raw_pref = preferred_abi.trim().to_ascii_lowercase();
    let (wanted_flavor, wanted_abi) = match raw_pref.split_once(':') {
        Some((flavor, abi)) => (Some(flavor.trim()), abi.trim()),
        None => (None, raw_pref.as_str()),
    };
    let all_apks: Vec<&GithubReleaseAssetDto> = assets
        .iter()
        .filter(|a| {
            a.name.to_ascii_lowercase().ends_with(".apk")
                && !a.browser_download_url.trim().is_empty()
        })
        .collect();
    if all_apks.is_empty() {
        return None;
    }

    let is_mobile_apk_name = |name: &str| {
        let low = name.to_ascii_lowercase();
        low.starts_with("frama-mobile-")
            || low.starts_with("android-mobile-")
            || low.contains("-mobile-")
    };
    let apks: Vec<&GithubReleaseAssetDto> = match wanted_flavor {
        Some("mobile") => all_apks
            .into_iter()
            .filter(|a| is_mobile_apk_name(&a.name))
            .collect(),
        // Legacy Android TV clients omit the flavor prefix and pass raw ABI (e.g. "arm64-v8a").
        // Strictly exclude mobile APKs with ZERO fallback so a mobile-only release can never
        // overwrite an Android TV installation with the same applicationId.
        _ => all_apks
            .into_iter()
            .filter(|a| !is_mobile_apk_name(&a.name))
            .collect(),
    };
    if apks.is_empty() {
        return None;
    }

    if !wanted_abi.is_empty() {
        if let Some(exact) = apks
            .iter()
            .copied()
            .find(|a| a.name.to_ascii_lowercase().contains(wanted_abi))
        {
            return Some(exact);
        }
    }

    if let Some(universal) = apks
        .iter()
        .copied()
        .find(|a| a.name.to_ascii_lowercase().contains("universal"))
    {
        return Some(universal);
    }

    const KNOWN_ABIS: [&str; 4] = ["armeabi-v7a", "arm64-v8a", "x86_64", "x86"];
    apks.into_iter().find(|a| {
        let lower = a.name.to_ascii_lowercase();
        !KNOWN_ABIS.iter().any(|abi| lower.contains(abi))
    })
}

/// Extract a validated lowercase 64-char SHA-256 hex digest for `asset_name` from a `SHA256SUMS.txt` payload.
pub fn parse_sha256_for_asset(sums_text: &str, asset_name: &str) -> Option<String> {
    let target = asset_name
        .rsplit(['/', '\\'])
        .next()
        .unwrap_or(asset_name)
        .trim();
    if target.is_empty() {
        return None;
    }

    for line in sums_text.lines() {
        let trimmed = line.trim();
        if trimmed.is_empty() || trimmed.starts_with('#') {
            continue;
        }
        let mut parts = trimmed.split_whitespace();
        let Some(hash_part) = parts.next() else {
            continue;
        };
        let Some(file_part) = parts.next() else {
            continue;
        };
        let cleaned_file = file_part
            .trim_start_matches('*')
            .rsplit(['/', '\\'])
            .next()
            .unwrap_or(file_part)
            .trim();
        if cleaned_file.eq_ignore_ascii_case(target) {
            if let Some(valid) = normalize_sha256_hex(hash_part) {
                return Some(valid);
            }
        }
    }
    None
}

/// Rewrite GitHub asset download URLs through a user-configured mirror prefix (e.g. `https://mirror.example.com/`).
/// Leaves `api.github.com` untouched because download mirrors generally do not proxy GitHub REST API endpoints.
pub fn apply_github_mirror(mirror_prefix: &str, target_url: &str) -> String {
    let prefix = mirror_prefix.trim().trim_end_matches('/');
    if prefix.is_empty() {
        return target_url.to_string();
    }
    let Ok(parsed) = Url::parse(target_url) else {
        return target_url.to_string();
    };
    let host = parsed.host_str().unwrap_or_default().to_ascii_lowercase();
    let is_github_download_host = host == "github.com" || host.ends_with(".githubusercontent.com");
    if is_github_download_host {
        format!("{prefix}/{target_url}")
    } else {
        target_url.to_string()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ticks_and_ms_conversion_is_safe() {
        assert_eq!(ticks_to_ms(120_000_000), 12_000);
        assert_eq!(ms_to_ticks(12_000), 120_000_000);
        assert_eq!(ms_to_ticks(u64::MAX), u64::MAX);
    }

    #[test]
    fn direct_stream_preserves_subpath_and_never_embeds_api_key_in_urls() {
        let base = Url::parse("https://emby.example.com/emby/").unwrap();
        let rel = build_direct_stream_url(
            &base,
            "item-1",
            "src-1",
            "ps-1",
            "tok-secret",
            Some("/emby/Videos/item-1/stream.mkv?Static=true&MediaSourceId=src-1&api_key=leaked-from-srv"),
        )
        .unwrap();
        assert_eq!(
            rel,
            "https://emby.example.com/emby/Videos/item-1/stream.mkv?Static=true&MediaSourceId=src-1"
        );
        assert!(!rel.contains("tok-secret"));
        assert!(!rel.contains("leaked-from-srv"));
        assert!(!rel.contains("api_key"));

        let fallback =
            build_direct_stream_url(&base, "item-1", "src-1", "ps-1", "tok-secret", None).unwrap();
        assert!(!fallback.contains("tok-secret"));
        assert!(!fallback.contains("api_key"));

        let (sub_url, ext, mime) = build_external_subtitle_url(
            &base,
            "item-1",
            "src-1",
            3,
            Some("srt"),
            "tok-secret",
            Some("/emby/Videos/item-1/src-1/Subtitles/3/Stream.srt?api_key=leaked-sub"),
        )
        .unwrap();
        assert_eq!(ext, "srt");
        assert_eq!(mime, "application/x-subrip");
        assert!(!sub_url.contains("tok-secret"));
        assert!(!sub_url.contains("leaked-sub"));
        assert!(!sub_url.contains("api_key"));

        let (sub_fallback, _, _) = build_external_subtitle_url(
            &base,
            "item-1",
            "src-1",
            3,
            Some("ass"),
            "tok-secret",
            None,
        )
        .unwrap();
        assert!(!sub_fallback.contains("tok-secret"));
        assert!(!sub_fallback.contains("api_key"));

        let external = build_direct_stream_url(
            &base,
            "item-1",
            "src-1",
            "ps-1",
            "tok-secret",
            Some("https://cdn.other.net/file.mkv?sig=abc"),
        )
        .unwrap();
        assert_eq!(external, "https://cdn.other.net/file.mkv?sig=abc");
        assert!(!external.contains("tok-secret"));
    }

    #[test]
    fn tolerates_cuvee_and_emby_null_empty_seq_negative_and_numeric_quirks() {
        let payload = serde_json::json!({
            "Items": [
                {
                    "Id": 10086,
                    "Name": "Cuvee Edge Movie",
                    "Type": "Movie",
                    "ProductionYear": "2024",
                    "CommunityRating": "8.7",
                    "Genres": null,
                    "RunTimeTicks": -1,
                    "ImageTags": [],
                    "BackdropImageTags": null,
                    "UserData": {
                        "PlaybackPositionTicks": null,
                        "PlayedPercentage": null,
                        "Played": null
                    },
                    "MediaSources": null
                },
                {
                    "Id": "m-2",
                    "Name": null,
                    "Type": null,
                    "RunTimeTicks": 120000000.0,
                    "UserData": [],
                    "MediaSources": [{
                        "Id": 55,
                        "Bitrate": -100,
                        "SupportsDirectPlay": 1,
                        "MediaStreams": [{
                            "Index": -1,
                            "Type": "Audio",
                            "Channels": "6",
                            "IsDefault": null
                        }]
                    }]
                }
            ],
            "TotalRecordCount": null
        });

        let parsed: ItemsResponse = serde_json::from_value(payload).unwrap();
        assert_eq!(parsed.items.len(), 2);
        assert_eq!(parsed.items[0].id, "10086");
        assert_eq!(parsed.items[0].production_year, Some(2024));
        assert_eq!(parsed.items[0].run_time_ticks, None);
        assert!(parsed.items[0].genres.is_empty());
        assert!(parsed.items[0].image_tags.is_none());
        assert_eq!(parsed.items[1].run_time_ticks, Some(120_000_000));
        assert!(parsed.items[1].media_sources[0].supports_direct_play);
        assert_eq!(parsed.items[1].media_sources[0].bitrate, None);

        let wrapped_latest: LatestItemsResponse = serde_json::from_value(serde_json::json!({
            "Items": [
                {"Id": "lat-1", "Name": "Wrapped Latest", "CriticRating": 88, "PremiereDate": "2023-11-10T00:00:00Z"},
                {"Id": "lat-2", "Name": "Alias Rating", "communityRating": "8.4", "ProductionYear": 2024},
                {"Id": "lat-3", "Name": "Douban Alias", "DoubanRating": 9.1, "ProductionYear": 2023}
            ]
        }))
        .unwrap();
        let latest_items = wrapped_latest.into_items();
        assert_eq!(latest_items[0].id, "lat-1");
        assert_eq!(latest_items[0].critic_rating, Some(88.0));
        assert!((latest_items[1].community_rating.unwrap() - 8.4).abs() < 0.01);
        assert!((latest_items[2].community_rating.unwrap() - 9.1).abs() < 0.01);
        assert_eq!(
            latest_items[0].premiere_date.as_deref(),
            Some("2023-11-10T00:00:00Z")
        );

        let body_json = serde_json::to_value(&PlaybackReportBody {
            item_id: "m-1".into(),
            media_source_id: "s-1".into(),
            play_session_id: "ps-1".into(),
            position_ticks: 600_000_000,
            is_paused: true,
            can_seek: true,
            play_method: "DirectPlay".into(),
            event_name: None,
        })
        .unwrap();
        assert_eq!(body_json["CanSeek"], serde_json::json!(true));
        assert_eq!(
            body_json["PositionTicks"],
            serde_json::json!(600_000_000u64)
        );
    }

    #[test]
    fn semver_comparison_handles_v_prefix_and_prerelease() {
        assert!(is_newer_semver("1.0.0-rc1", "v1.0.0"));
        assert!(is_newer_semver("1.0.0", "v1.1.0"));
        assert!(is_newer_semver("0.3.0-m3", "1.0.0-rc1"));
        assert!(!is_newer_semver("1.0.0", "v1.0.0"));
        assert!(!is_newer_semver("1.1.0", "v1.0.9"));
        assert!(!is_newer_semver("1.0.0", "v1.0.0-rc2"));
    }

    #[test]
    fn release_asset_selection_prefers_matching_abi_then_universal_and_avoids_wrong_abi() {
        let assets = vec![
            GithubReleaseAssetDto {
                name: "frama-v1.1.0-arm64-v8a-release.apk".into(),
                browser_download_url: "https://github.com/org/repo/releases/download/v1.1.0/frama-v1.1.0-arm64-v8a-release.apk".into(),
                size: 10_000_000,
                sha256: None,
            },
            GithubReleaseAssetDto {
                name: "frama-v1.1.0-armeabi-v7a-release.apk".into(),
                browser_download_url: "https://github.com/org/repo/releases/download/v1.1.0/frama-v1.1.0-armeabi-v7a-release.apk".into(),
                size: 9_000_000,
                sha256: None,
            },
            GithubReleaseAssetDto {
                name: "frama-v1.1.0-universal-release.apk".into(),
                browser_download_url: "https://github.com/org/repo/releases/download/v1.1.0/frama-v1.1.0-universal-release.apk".into(),
                size: 14_000_000,
                sha256: None,
            },
            GithubReleaseAssetDto {
                name: "SHA256SUMS.txt".into(),
                browser_download_url: "https://github.com/org/repo/releases/download/v1.1.0/SHA256SUMS.txt".into(),
                size: 256,
                sha256: None,
            },
        ];

        assert_eq!(
            select_apk_asset(&assets, "armeabi-v7a").map(|a| a.name.as_str()),
            Some("frama-v1.1.0-armeabi-v7a-release.apk")
        );
        assert_eq!(
            select_apk_asset(&assets, "x86_64").map(|a| a.name.as_str()),
            Some("frama-v1.1.0-universal-release.apk")
        );

        let arm64_only = vec![assets[0].clone()];
        assert!(select_apk_asset(&arm64_only, "armeabi-v7a").is_none());
    }

    #[test]
    fn sha256_sums_parser_and_mirror_prefix_work_reliably() {
        let valid_hash = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        let sums = format!(
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa  frama-v1.1.0-arm64-v8a-release.apk\n\
             {} *./frama-v1.1.0-armeabi-v7a-release.apk\n",
            valid_hash.to_uppercase()
        );
        assert_eq!(
            parse_sha256_for_asset(&sums, "frama-v1.1.0-armeabi-v7a-release.apk").as_deref(),
            Some(valid_hash)
        );
        assert!(parse_sha256_for_asset(&sums, "missing.apk").is_none());

        assert_eq!(
            apply_github_mirror(
                "https://mirror.example.com/",
                "https://github.com/Luis-suarez/frama/releases/download/v1.1.0/app.apk"
            ),
            "https://mirror.example.com/https://github.com/Luis-suarez/frama/releases/download/v1.1.0/app.apk"
        );
        assert_eq!(
            apply_github_mirror(
                "https://mirror.example.com",
                "https://api.github.com/repos/Luis-suarez/frama/releases/latest"
            ),
            "https://api.github.com/repos/Luis-suarez/frama/releases/latest"
        );
        assert_eq!(
            apply_github_mirror(
                "https://mirror.example.com",
                "http://192.168.1.10:18899/app.apk"
            ),
            "http://192.168.1.10:18899/app.apk"
        );
    }

    #[test]
    fn semver_compares_numeric_prerelease_and_ignores_build_metadata() {
        assert!(is_newer_semver("0.1.0-beta.2", "0.1.0-beta.10"));
        assert!(!is_newer_semver("0.1.0-beta.10", "0.1.0-beta.2"));
        assert!(is_newer_semver("0.1.0-rc2", "0.1.0-rc10"));
        assert!(is_newer_semver("0.1.0-beta.10", "0.1.0"));
        assert!(!is_newer_semver("0.1.0+build.1", "0.1.0+build.2"));
        assert!(is_newer_semver("0.1.0+build.9", "0.1.1+20261226"));
    }

    #[test]
    fn same_origin_credential_stripper_handles_all_keys_nested_double_encoded_and_cross_origin() {
        let base = Url::parse("https://media.example.invalid/plex/").unwrap();

        // Single-layer mixed-case keys + userinfo
        let mut single = Url::parse(
            "https://user:PASS_1@media.example.invalid/plex/item?Token=T1&AccessToken=T2&Password=P1&API_KEY=K1&keep=yes",
        )
        .unwrap();
        strip_same_origin_url_credentials(&base, &mut single);
        let single_s = single.to_string();
        assert!(!single_s.contains("PASS_1"));
        assert!(!single_s.contains("T1"));
        assert!(!single_s.contains("T2"));
        assert!(!single_s.contains("P1"));
        assert!(!single_s.contains("K1"));
        assert!(single_s.contains("keep=yes"));

        // Nested URL in `url=` parameter
        let mut nested = Url::parse(
            "https://media.example.invalid/plex/photo/:/transcode?url=%2Flibrary%2Fthumb%3FX-Plex-Token%3DSENTINEL_NESTED%26t%3D7&width=360",
        )
        .unwrap();
        strip_same_origin_url_credentials(&base, &mut nested);
        let nested_url_param = nested
            .query_pairs()
            .find(|(k, _)| k == "url")
            .map(|(_, v)| v.into_owned())
            .unwrap();
        assert_eq!(nested_url_param, "/library/thumb?t=7");
        assert!(!nested.to_string().contains("SENTINEL_NESTED"));

        // Double-encoded nested parameter
        let mut dbl = Url::parse(
            "https://media.example.invalid/plex/photo/:/transcode?url=%252Flibrary%252Fthumb%253Ftoken%253DSENTINEL_DBL%2526t%253D9",
        )
        .unwrap();
        strip_same_origin_url_credentials(&base, &mut dbl);
        let dbl_url_param = dbl
            .query_pairs()
            .find(|(k, _)| k == "url")
            .map(|(_, v)| v.into_owned())
            .unwrap();
        assert_eq!(dbl_url_param, "/library/thumb?t=9");
        assert!(!dbl.to_string().contains("SENTINEL_DBL"));

        // Cross-origin nested CDN URL must keep its pre-signed signature untouched
        let mut nested_cdn = Url::parse(
            "https://media.example.invalid/plex/proxy?url=https%3A%2F%2Fcdn.other.invalid%2Fimg.jpg%3Ftoken%3DCDN_KEEP",
        )
        .unwrap();
        strip_same_origin_url_credentials(&base, &mut nested_cdn);
        let cdn_param = nested_cdn
            .query_pairs()
            .find(|(k, _)| k == "url")
            .map(|(_, v)| v.into_owned())
            .unwrap();
        assert!(cdn_param.contains("CDN_KEEP"));

        // Relative path cleaner must NOT prepend `/plex/` subpath from base_url
        let rel = strip_same_origin_relative_path_credentials(
            &base,
            "/library/metadata/9/thumb/1?X-Plex-Token=SECRET&t=42",
        );
        assert_eq!(rel, "/library/metadata/9/thumb/1?t=42");

        // Protocol-relative same-origin URL must strip userinfo AND query credentials
        let proto_same = strip_same_origin_relative_path_credentials(
            &base,
            "//alice:PASS_REL@media.example.invalid/plex/thumb?token=TOK_REL&keep=1",
        );
        assert!(!proto_same.contains("alice"));
        assert!(!proto_same.contains("PASS_REL"));
        assert!(!proto_same.contains("TOK_REL"));
        assert_eq!(proto_same, "//media.example.invalid/plex/thumb?keep=1");

        // Protocol-relative cross-origin CDN URL must preserve its pre-signed query untouched
        let proto_cdn = strip_same_origin_relative_path_credentials(
            &base,
            "//cdn.other.invalid/poster.jpg?token=CDN_PROTO_KEEP&sig=ABC",
        );
        assert_eq!(
            proto_cdn,
            "//cdn.other.invalid/poster.jpg?token=CDN_PROTO_KEEP&sig=ABC"
        );

        // Over-deep nesting (> MAX_CREDENTIAL_STRIP_DEPTH) must fail-closed and NEVER leak credentials
        let mut deep_inner = String::from("/leaf?token=SENTINEL_DEEP_6");
        for i in 0..6 {
            let mut u = Url::parse("https://media.example.invalid/hop").unwrap();
            u.query_pairs_mut()
                .append_pair("level", &i.to_string())
                .append_pair("url", &deep_inner);
            deep_inner = format!("/hop?{}", u.query().unwrap());
        }
        let mut deep_url =
            Url::parse(&format!("https://media.example.invalid{deep_inner}")).unwrap();
        strip_same_origin_url_credentials(&base, &mut deep_url);
        assert!(
            !deep_url.to_string().contains("SENTINEL_DEEP_6"),
            "over-deep nested secret leaked: {deep_url}"
        );

        // 3+ layers of percent-encoding must fail-closed and drop the unreadable nested param
        let mut triple = Url::parse(
            "https://media.example.invalid/plex/photo?url=%25252Flibrary%25253Ftoken%25253DSENTINEL_TRIPLE&keep=ok",
        )
        .unwrap();
        strip_same_origin_url_credentials(&base, &mut triple);
        assert!(
            !triple.to_string().contains("SENTINEL_TRIPLE"),
            "triple-encoded secret leaked: {triple}"
        );
        assert!(triple.to_string().contains("keep=ok"));
    }

    #[test]
    fn select_apk_asset_isolates_mobile_and_tv_flavors_cleanly() {
        let assets = vec![
            GithubReleaseAssetDto {
                name: "frama-tv-v0.3.0-arm64-v8a.apk".to_string(),
                browser_download_url: "https://example.invalid/tv-arm64.apk".to_string(),
                size: 100,
                sha256: None,
            },
            GithubReleaseAssetDto {
                name: "frama-mobile-v0.3.0-arm64-v8a.apk".to_string(),
                browser_download_url: "https://example.invalid/mobile-arm64.apk".to_string(),
                size: 100,
                sha256: None,
            },
            GithubReleaseAssetDto {
                name: "frama-mobile-v0.3.0-universal.apk".to_string(),
                browser_download_url: "https://example.invalid/mobile-universal.apk".to_string(),
                size: 100,
                sha256: None,
            },
        ];
        // Legacy Android TV query without prefix must never pick a mobile APK.
        let tv = select_apk_asset(&assets, "arm64-v8a").expect("tv asset");
        assert_eq!(tv.name, "frama-tv-v0.3.0-arm64-v8a.apk");

        // Mobile query must strictly pick mobile flavor, falling back to mobile-universal only.
        let mob_exact = select_apk_asset(&assets, "mobile:arm64-v8a").expect("mobile exact");
        assert_eq!(mob_exact.name, "frama-mobile-v0.3.0-arm64-v8a.apk");

        let mob_fallback = select_apk_asset(&assets, "mobile:x86_64").expect("mobile universal");
        assert_eq!(mob_fallback.name, "frama-mobile-v0.3.0-universal.apk");

        // TV-only release must return None for mobile query rather than cross-installing TV APK.
        let tv_only = vec![assets[0].clone()];
        assert!(select_apk_asset(&tv_only, "mobile:arm64-v8a").is_none());

        // Mobile-only release must return None for legacy unprefixed TV query AND explicit tv: query
        // rather than cross-installing Mobile APK onto an Android TV device.
        let mobile_only = vec![assets[1].clone(), assets[2].clone()];
        assert!(select_apk_asset(&mobile_only, "arm64-v8a").is_none());
        assert!(select_apk_asset(&mobile_only, "tv:arm64-v8a").is_none());
        assert!(select_apk_asset(&mobile_only, "").is_none());
    }
}
