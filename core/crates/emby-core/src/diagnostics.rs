use emby_store::{PlaybackDiagnosticsSnapshot, PlaybackFailureSampleRecord};

use crate::mappers::now_epoch_secs;
use crate::types::{
    CoreError, PlaybackDiagnosticsSummary, PlaybackFailureBucket, PlaybackFailureCategory,
    PlaybackFailureSampleInput, PlaybackFailureSummaryItem,
};
use crate::EmbyCore;

pub(crate) const MAX_FAILURE_SAMPLES_RETAINED: usize = 500;
pub(crate) const LIBMPV_EVALUATION_THRESHOLD: u32 = 100;
const RECENT_DIAGNOSTIC_SAMPLES_LIMIT: usize = 12;

/// Strict finite allowlist of Media3 `PlaybackException` error code names.
/// Any arbitrary string (hostnames, IPs, paths, stack messages, URLs) maps to `"UNKNOWN_ERROR"`.
const ALLOWED_ERROR_CODES: &[&str] = &[
    "ERROR_CODE_UNSPECIFIED",
    "ERROR_CODE_REMOTE_ERROR",
    "ERROR_CODE_BEHIND_LIVE_WINDOW",
    "ERROR_CODE_TIMEOUT",
    "ERROR_CODE_FAILED_RUNTIME_CHECK",
    "ERROR_CODE_IO_UNSPECIFIED",
    "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED",
    "ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT",
    "ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE",
    "ERROR_CODE_IO_BAD_HTTP_STATUS",
    "ERROR_CODE_IO_FILE_NOT_FOUND",
    "ERROR_CODE_IO_NO_PERMISSION",
    "ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED",
    "ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE",
    "ERROR_CODE_PARSING_CONTAINER_MALFORMED",
    "ERROR_CODE_PARSING_MANIFEST_MALFORMED",
    "ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED",
    "ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED",
    "ERROR_CODE_DECODER_INIT_FAILED",
    "ERROR_CODE_DECODER_QUERY_FAILED",
    "ERROR_CODE_DECODING_FAILED",
    "ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES",
    "ERROR_CODE_DECODING_FORMAT_UNSUPPORTED",
    "ERROR_CODE_DECODING_RESOURCES_RECLAIMED",
    "ERROR_CODE_AUDIO_TRACK_INIT_FAILED",
    "ERROR_CODE_AUDIO_TRACK_WRITE_FAILED",
    "ERROR_CODE_AUDIO_TRACK_OFFLOAD_WRITE_FAILED",
    "ERROR_CODE_AUDIO_TRACK_OFFLOAD_INIT_FAILED",
    "ERROR_CODE_DRM_UNSPECIFIED",
    "ERROR_CODE_DRM_SCHEME_UNSUPPORTED",
    "ERROR_CODE_DRM_PROVISIONING_FAILED",
    "ERROR_CODE_DRM_CONTENT_ERROR",
    "ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED",
    "ERROR_CODE_DRM_DISALLOWED_OPERATION",
    "ERROR_CODE_DRM_SYSTEM_ERROR",
    "ERROR_CODE_DRM_DEVICE_REVOKED",
    "ERROR_CODE_DRM_LICENSE_EXPIRED",
    "ERROR_CODE_VIDEO_FRAME_PROCESSOR_INIT_FAILED",
    "ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED",
    "SUBTITLE_RENDER_ERROR",
];

fn normalize_error_code(raw: &str) -> String {
    let upper = raw.trim().to_ascii_uppercase();
    ALLOWED_ERROR_CODES
        .iter()
        .find(|&&allowed| allowed == upper)
        .copied()
        .unwrap_or("UNKNOWN_ERROR")
        .to_string()
}

fn normalize_device_abi(raw: &str) -> String {
    match raw.trim().to_ascii_lowercase().as_str() {
        "arm64-v8a" => "arm64-v8a",
        "armeabi-v7a" => "armeabi-v7a",
        "x86_64" => "x86_64",
        "x86" => "x86",
        _ => "unknown",
    }
    .to_string()
}

fn normalize_memory_tier(raw: &str) -> String {
    match raw.trim().to_ascii_lowercase().as_str() {
        "low_32bit" => "low_32bit",
        "standard" => "standard",
        "high" => "high",
        _ => "unknown",
    }
    .to_string()
}

/// Strict finite allowlist for video codec/MIME identifiers (rejects hostnames, IPs, paths, and free text).
fn normalize_video_codec(raw: Option<&str>) -> Option<String> {
    let token = raw?.trim().to_ascii_lowercase();
    let canonical = match token.as_str() {
        "video/hevc" | "hevc" | "h265" | "h.265" | "hev1" | "hvc1" => "video/hevc",
        "video/avc" | "avc" | "h264" | "h.264" | "avc1" => "video/avc",
        "video/av01" | "av01" | "av1" => "video/av01",
        "video/x-vnd.on2.vp9" | "video/vp9" | "vp9" | "vp09" => "video/vp9",
        "video/x-vnd.on2.vp8" | "video/vp8" | "vp8" => "video/vp8",
        "video/dolby-vision" | "dolby-vision" | "dovi" | "dvhe" | "dvh1" => "video/dolby-vision",
        "video/mpeg2" | "mpeg2" | "mpeg2video" => "video/mpeg2",
        "video/mp4v-es" | "mpeg4" | "mp4v" => "video/mp4v-es",
        "video/wvc1" | "video/vc1" | "vc1" => "video/vc1",
        _ => return None,
    };
    Some(canonical.to_string())
}

/// Strict finite allowlist for audio codec/MIME identifiers.
fn normalize_audio_codec(raw: Option<&str>) -> Option<String> {
    let token = raw?.trim().to_ascii_lowercase();
    let canonical = match token.as_str() {
        "audio/mp4a-latm" | "aac" | "mp4a" => "audio/mp4a-latm",
        "audio/ac3" | "ac3" => "audio/ac3",
        "audio/eac3" | "eac3" | "ec-3" => "audio/eac3",
        "audio/eac3-joc" | "eac3-joc" | "atmos" => "audio/eac3-joc",
        "audio/ac4" | "ac4" => "audio/ac4",
        "audio/true-hd" | "truehd" | "true-hd" | "mlp" => "audio/true-hd",
        "audio/vnd.dts" | "dts" | "dca" => "audio/vnd.dts",
        "audio/vnd.dts.hd" | "dts-hd" | "dtshd" | "dts-hd-ma" => "audio/vnd.dts.hd",
        "audio/vnd.dts.uhd" | "dts-x" | "dtsx" => "audio/vnd.dts.uhd",
        "audio/flac" | "flac" => "audio/flac",
        "audio/opus" | "opus" => "audio/opus",
        "audio/vorbis" | "vorbis" => "audio/vorbis",
        "audio/mpeg" | "mp3" | "mp2" => "audio/mpeg",
        "audio/alac" | "alac" => "audio/alac",
        "audio/raw" | "pcm" | "lpcm" => "audio/raw",
        _ => return None,
    };
    Some(canonical.to_string())
}

/// Strict finite allowlist for media container identifiers (rejects relative/absolute file paths).
fn normalize_container(raw: Option<&str>) -> Option<String> {
    let token = raw?.trim().to_ascii_lowercase();
    let canonical = match token.as_str() {
        "mkv" | "matroska" | "video/x-matroska" => "mkv",
        "mp4" | "m4v" | "video/mp4" => "mp4",
        "mov" | "quicktime" => "mov",
        "ts" | "mpegts" | "video/mp2t" => "ts",
        "m2ts" | "mts" => "m2ts",
        "webm" | "video/webm" => "webm",
        "avi" | "video/x-msvideo" => "avi",
        "flv" | "video/x-flv" => "flv",
        "m3u8" | "hls" | "application/x-mpegurl" => "hls",
        "mpd" | "dash" | "application/dash+xml" => "dash",
        "wmv" | "asf" => "wmv",
        "ogg" | "ogm" | "ogv" => "ogg",
        "rmvb" | "rm" => "rmvb",
        "iso" | "bdmv" | "bluray" => "iso",
        _ => return None,
    };
    Some(canonical.to_string())
}

/// Strict finite allowlist for HDR transfer labels.
fn normalize_hdr_format(raw: Option<&str>) -> Option<String> {
    let token = raw?.trim().to_ascii_lowercase();
    let canonical = match token.as_str() {
        "sdr" => "SDR",
        "hdr10" | "hdr" => "HDR10",
        "hdr10+" | "hdr10plus" => "HDR10+",
        "hlg" => "HLG",
        "dolbyvision" | "dolby_vision" | "dolby-vision" | "dovi" | "dv" => "DolbyVision",
        _ => return None,
    };
    Some(canonical.to_string())
}

fn map_diagnostics_snapshot(snap: PlaybackDiagnosticsSnapshot) -> PlaybackDiagnosticsSummary {
    let buckets = snap
        .category_counts
        .into_iter()
        .map(|row| PlaybackFailureBucket {
            category: PlaybackFailureCategory::from_storage_key(&row.category),
            count: row.count,
        })
        .collect();
    let recent_samples = snap
        .recent_samples
        .into_iter()
        .map(|row| PlaybackFailureSummaryItem {
            id: row.id,
            category: PlaybackFailureCategory::from_storage_key(&row.failure_category),
            error_code: row.error_code,
            video_codec: row.video_codec,
            audio_codec: row.audio_codec,
            container: row.container,
            hdr_format: row.hdr_format,
            device_abi: row.device_abi,
            memory_tier: row.memory_tier,
            android_sdk: row.android_sdk,
            used_local_relay: row.used_local_relay,
            ass_libass_enabled: row.ass_libass_enabled,
            auto_frame_rate_enabled: row.auto_frame_rate_enabled,
            recorded_at: row.recorded_at,
        })
        .collect();
    PlaybackDiagnosticsSummary {
        total_samples: snap.total_samples,
        libmpv_threshold: LIBMPV_EVALUATION_THRESHOLD,
        threshold_reached: snap.total_samples >= LIBMPV_EVALUATION_THRESHOLD,
        buckets,
        recent_samples,
    }
}

impl EmbyCore {
    /// Device-level codec/error telemetry (strictly bounded enum codes & hardware capabilities;
    /// contains ZERO server URLs, credentials, or media titles). Intentionally exempt from
    /// `kids_readonly_borrow` so playback crashes during borrowed Kids playback are still diagnosable.
    pub(crate) async fn record_playback_failure_sample_impl(
        &self,
        input: PlaybackFailureSampleInput,
    ) -> Result<PlaybackDiagnosticsSummary, CoreError> {
        let now = now_epoch_secs();
        let record = PlaybackFailureSampleRecord {
            id: 0,
            failure_category: input.category.as_storage_key().to_string(),
            error_code: normalize_error_code(&input.error_code),
            video_codec: normalize_video_codec(input.video_codec.as_deref()),
            audio_codec: normalize_audio_codec(input.audio_codec.as_deref()),
            container: normalize_container(input.container.as_deref()),
            hdr_format: normalize_hdr_format(input.hdr_format.as_deref()),
            device_abi: normalize_device_abi(&input.device_abi),
            memory_tier: normalize_memory_tier(&input.memory_tier),
            android_sdk: input.android_sdk.min(999),
            used_local_relay: input.used_local_relay,
            ass_libass_enabled: input.ass_libass_enabled,
            auto_frame_rate_enabled: input.auto_frame_rate_enabled,
            recorded_at: now,
        };
        let snap = self
            .store
            .run(move |db| {
                db.insert_playback_failure_sample(&record, MAX_FAILURE_SAMPLES_RETAINED)?;
                db.get_playback_diagnostics_snapshot(RECENT_DIAGNOSTIC_SAMPLES_LIMIT)
            })
            .await?;
        Ok(map_diagnostics_snapshot(snap))
    }

    pub(crate) async fn get_playback_diagnostics_summary_impl(
        &self,
    ) -> Result<PlaybackDiagnosticsSummary, CoreError> {
        let snap = self
            .store
            .run(|db| db.get_playback_diagnostics_snapshot(RECENT_DIAGNOSTIC_SAMPLES_LIMIT))
            .await?;
        Ok(map_diagnostics_snapshot(snap))
    }

    pub(crate) async fn clear_playback_failure_samples_impl(&self) -> Result<u32, CoreError> {
        self.ensure_not_kids_readonly_borrow()?;
        Ok(self
            .store
            .run(|db| db.clear_playback_failure_samples())
            .await?)
    }
}
