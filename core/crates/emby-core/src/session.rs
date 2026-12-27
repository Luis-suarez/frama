use std::collections::HashMap;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Mutex;
use std::time::Instant;

use emby_api::{ticks_to_ms, ChapterDto, MediaStreamDto};
use rand::rngs::OsRng;
use rand::RngCore;

/// Deterministic playback session policy rules that live in Rust Core
/// (distinct from frame-level/transport player state owned by native PlayerEngine).
pub const MIN_PROGRESS_INTERVAL_SECS: u64 = 10;
pub const MAX_PROGRESS_INTERVAL_SECS: u64 = 15;
pub const DEFAULT_PROGRESS_INTERVAL_SECS: u64 = 12;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ProgressThrottlePolicy {
    pub min_interval_ms: u64,
    last_reported_monotonic_ms: Option<u64>,
    terminated: bool,
}

impl ProgressThrottlePolicy {
    pub fn new(min_interval_secs: u64) -> Self {
        let clamped_secs =
            min_interval_secs.clamp(MIN_PROGRESS_INTERVAL_SECS, MAX_PROGRESS_INTERVAL_SECS);
        Self {
            min_interval_ms: clamped_secs * 1000,
            last_reported_monotonic_ms: None,
            terminated: false,
        }
    }

    pub fn is_terminated(&self) -> bool {
        self.terminated
    }

    pub fn mark_terminated(&mut self, now_monotonic_ms: u64) -> bool {
        if self.terminated {
            return false;
        }
        self.terminated = true;
        self.last_reported_monotonic_ms = Some(now_monotonic_ms);
        true
    }

    pub fn should_report(&mut self, now_monotonic_ms: u64, force: bool) -> bool {
        if self.terminated {
            return false;
        }
        if force {
            self.last_reported_monotonic_ms = Some(now_monotonic_ms);
            return true;
        }
        match self.last_reported_monotonic_ms {
            None => {
                self.last_reported_monotonic_ms = Some(now_monotonic_ms);
                true
            }
            Some(prev) if now_monotonic_ms.saturating_sub(prev) >= self.min_interval_ms => {
                self.last_reported_monotonic_ms = Some(now_monotonic_ms);
                true
            }
            _ => false,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SessionReportDecision {
    Send {
        seq: u64,
        profile_id: String,
        server_id: String,
    },
    Throttled,
    IgnoredDuplicate,
}

#[derive(Debug, Clone)]
struct RegisteredSession {
    profile_id: String,
    server_id: String,
    item_id: String,
    media_source_id: String,
    remote_play_session_id: String,
    policy: ProgressThrottlePolicy,
    created_order: u64,
}

/// Per-session coordinator backed by a monotonic clock, monotonic sequence counter,
/// and core-issued local session instances (`client_session_id`) so:
/// - Playback events must prove they belong to a registered `(profile_id, server_id, item_id, media_source_id, play_session_id)`.
/// - Reused remote `PlaySessionId` values across consecutive sessions never cross-terminate each other.
pub struct PlaybackSessionCoordinator {
    epoch: Instant,
    boot_nonce: String,
    next_seq: AtomicU64,
    next_instance_id: AtomicU64,
    sessions: Mutex<HashMap<String, RegisteredSession>>,
    interval_secs: u64,
}

impl PlaybackSessionCoordinator {
    pub fn new(initial_max_seq: u64) -> Self {
        let mut raw_nonce = [0u8; 16];
        OsRng.fill_bytes(&mut raw_nonce);
        let mut boot_nonce = String::with_capacity(32);
        for b in raw_nonce {
            use std::fmt::Write as _;
            let _ = write!(&mut boot_nonce, "{b:02x}");
        }
        Self {
            epoch: Instant::now(),
            boot_nonce,
            next_seq: AtomicU64::new(initial_max_seq.saturating_add(1)),
            next_instance_id: AtomicU64::new(1),
            sessions: Mutex::new(HashMap::new()),
            interval_secs: DEFAULT_PROGRESS_INTERVAL_SECS,
        }
    }

    pub fn monotonic_ms(&self) -> u64 {
        self.epoch.elapsed().as_millis() as u64
    }

    /// Allocate a process-wide strictly monotonic sequence number shared between online
    /// `PlaybackSessionCoordinator` events and offline cached file progress updates (`[C6-P1-05]`).
    pub fn allocate_monotonic_seq(&self) -> u64 {
        self.next_seq.fetch_add(1, Ordering::SeqCst)
    }

    /// Advance `next_seq` monotonically if a persisted SQLite row carries a higher `last_seq`.
    pub fn ensure_min_next_seq(&self, min_next: u64) {
        let _ = self.next_seq.fetch_max(min_next, Ordering::SeqCst);
    }

    /// Issue a globally unique local session instance ID (cryptographic per-boot nonce + monotonic ordinal)
    /// bound to `(profile_id, server_id, item_id, media_source_id, remote_play_session_id)` so restarts
    /// can never collide with persisted offline queue entries from previous app runs.
    pub fn register_session(
        &self,
        profile_id: &str,
        server_id: &str,
        item_id: &str,
        media_source_id: &str,
        remote_play_session_id: &str,
    ) -> String {
        let ordinal = self.next_instance_id.fetch_add(1, Ordering::SeqCst);
        let client_session_id = format!("frama-sess-{}-{ordinal}", self.boot_nonce);
        if let Ok(mut map) = self.sessions.lock() {
            if map.len() >= 64 {
                map.retain(|_, v| !v.policy.is_terminated());
            }
            if map.len() >= 128 {
                if let Some(oldest_key) = map
                    .iter()
                    .min_by_key(|(_, v)| v.created_order)
                    .map(|(k, _)| k.clone())
                {
                    map.remove(&oldest_key);
                }
            }
            map.insert(
                client_session_id.clone(),
                RegisteredSession {
                    profile_id: profile_id.to_string(),
                    server_id: server_id.to_string(),
                    item_id: item_id.to_string(),
                    media_source_id: media_source_id.to_string(),
                    remote_play_session_id: remote_play_session_id.to_string(),
                    policy: ProgressThrottlePolicy::new(self.interval_secs),
                    created_order: ordinal,
                },
            );
        }
        client_session_id
    }

    #[allow(clippy::too_many_arguments)]
    pub fn evaluate_registered_event(
        &self,
        client_session_id: &str,
        server_id: &str,
        item_id: &str,
        media_source_id: &str,
        remote_play_session_id: &str,
        is_stopped: bool,
        force: bool,
    ) -> SessionReportDecision {
        self.evaluate_registered_event_at(
            client_session_id,
            server_id,
            item_id,
            media_source_id,
            remote_play_session_id,
            is_stopped,
            force,
            self.monotonic_ms(),
        )
    }

    #[allow(clippy::too_many_arguments)]
    pub fn evaluate_registered_event_at(
        &self,
        client_session_id: &str,
        server_id: &str,
        item_id: &str,
        media_source_id: &str,
        remote_play_session_id: &str,
        is_stopped: bool,
        force: bool,
        now_monotonic_ms: u64,
    ) -> SessionReportDecision {
        let clean_client_id = client_session_id.trim();
        let clean_server_id = server_id.trim();
        if clean_client_id.is_empty() || clean_server_id.is_empty() {
            return SessionReportDecision::IgnoredDuplicate;
        }

        let Ok(mut map) = self.sessions.lock() else {
            return SessionReportDecision::IgnoredDuplicate;
        };

        let Some(reg) = map.get_mut(clean_client_id) else {
            return SessionReportDecision::IgnoredDuplicate;
        };

        if reg.server_id != clean_server_id
            || reg.item_id != item_id
            || reg.media_source_id != media_source_id
            || reg.remote_play_session_id != remote_play_session_id
        {
            return SessionReportDecision::IgnoredDuplicate;
        }

        if is_stopped {
            if reg.policy.mark_terminated(now_monotonic_ms) {
                return SessionReportDecision::Send {
                    seq: self.next_seq.fetch_add(1, Ordering::SeqCst),
                    profile_id: reg.profile_id.clone(),
                    server_id: reg.server_id.clone(),
                };
            }
            return SessionReportDecision::IgnoredDuplicate;
        }

        if reg.policy.is_terminated() {
            return SessionReportDecision::IgnoredDuplicate;
        }

        if reg.policy.should_report(now_monotonic_ms, force) {
            SessionReportDecision::Send {
                seq: self.next_seq.fetch_add(1, Ordering::SeqCst),
                profile_id: reg.profile_id.clone(),
                server_id: reg.server_id.clone(),
            }
        } else {
            SessionReportDecision::Throttled
        }
    }
}

/// Deterministic preferred Chinese subtitle language selector (zh / chi / zho / chs / sc).
pub fn pick_preferred_subtitle_language(streams: &[MediaStreamDto]) -> Option<String> {
    let subs: Vec<&MediaStreamDto> = streams
        .iter()
        .filter(|s| s.stream_type.eq_ignore_ascii_case("Subtitle"))
        .collect();
    if subs.is_empty() {
        return None;
    }
    let chinese_match = subs
        .iter()
        .find(|s| is_chinese_subtitle_candidate(s))
        .or_else(|| subs.iter().find(|s| s.is_default));
    chinese_match.and_then(|s| {
        s.language
            .as_deref()
            .map(str::trim)
            .filter(|v| !v.is_empty())
            .map(|v| v.to_ascii_lowercase())
    })
}

/// Deterministic preferred audio language selector (default stream first, else Chinese, else first audio).
pub fn pick_preferred_audio_language(streams: &[MediaStreamDto]) -> Option<String> {
    let audios: Vec<&MediaStreamDto> = streams
        .iter()
        .filter(|s| s.stream_type.eq_ignore_ascii_case("Audio"))
        .collect();
    let chosen = audios
        .iter()
        .find(|s| s.is_default)
        .or_else(|| {
            audios
                .iter()
                .find(|s| is_chinese_lang(s.language.as_deref()))
        })
        .or_else(|| audios.first());
    chosen.and_then(|s| {
        s.language
            .as_deref()
            .map(str::trim)
            .filter(|v| !v.is_empty())
            .map(|v| v.to_ascii_lowercase())
    })
}

fn is_chinese_lang(lang: Option<&str>) -> bool {
    matches!(
        lang.unwrap_or("").trim().to_ascii_lowercase().as_str(),
        "chi" | "zho" | "zh" | "zh-cn" | "zh-hans" | "zh-tw" | "zh-hant" | "chs" | "cht"
    )
}

fn is_chinese_subtitle_candidate(stream: &MediaStreamDto) -> bool {
    if is_chinese_lang(stream.language.as_deref()) {
        return true;
    }
    let combined = format!(
        "{} {}",
        stream.display_title.as_deref().unwrap_or(""),
        stream.title.as_deref().unwrap_or("")
    )
    .to_ascii_lowercase();
    combined.contains("简")
        || combined.contains("中")
        || combined.contains("chs")
        || combined.contains("chinese")
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct SkipMarkers {
    pub intro_start_ms: Option<u64>,
    pub intro_end_ms: Option<u64>,
    pub outro_start_ms: Option<u64>,
}

pub const MIN_CUSTOM_SKIP_MS: u64 = 5_000;
pub const MAX_CUSTOM_SKIP_MS: u64 = 600_000;
const MIN_INTRO_TO_END_MARGIN_MS: u64 = 10_000;
const MIN_INTRO_TO_OUTRO_GAP_MS: u64 = 15_000;

/// Combine server chapter-derived skip markers with optional per-series user custom overrides
/// while strictly enforcing `intro_end + 15s <= outro_start < duration_ms` so custom settings
/// can never cause skip loops or accidental immediate next-episode triggers.
pub fn resolve_effective_skip_markers(
    chapters: &[ChapterDto],
    duration_ms: Option<u64>,
    custom_intro_end_ms: Option<u64>,
    custom_outro_duration_ms: Option<u64>,
) -> SkipMarkers {
    let chapter_markers = extract_skip_markers(chapters, duration_ms);

    let (intro_start_ms, intro_end_ms) = if let Some(custom_end) =
        custom_intro_end_ms.filter(|&ms| (MIN_CUSTOM_SKIP_MS..=MAX_CUSTOM_SKIP_MS).contains(&ms))
    {
        let fits_duration = match duration_ms {
            Some(dur) if dur > 0 => custom_end.saturating_add(MIN_INTRO_TO_END_MARGIN_MS) < dur,
            _ => true,
        };
        if fits_duration {
            (Some(0), Some(custom_end))
        } else {
            (chapter_markers.intro_start_ms, chapter_markers.intro_end_ms)
        }
    } else {
        (chapter_markers.intro_start_ms, chapter_markers.intro_end_ms)
    };

    let intro_floor = intro_end_ms.unwrap_or(0);
    let candidate_outro = if let Some(custom_outro_dur) = custom_outro_duration_ms
        .filter(|&ms| (MIN_CUSTOM_SKIP_MS..=MAX_CUSTOM_SKIP_MS).contains(&ms))
    {
        duration_ms
            .filter(|&dur| dur > custom_outro_dur)
            .map(|dur| dur - custom_outro_dur)
    } else {
        chapter_markers.outro_start_ms
    };

    let outro_start_ms = candidate_outro.filter(|&start| {
        let after_intro = start >= intro_floor.saturating_add(MIN_INTRO_TO_OUTRO_GAP_MS);
        let before_end = match duration_ms {
            Some(dur) if dur > 0 => start < dur,
            _ => true,
        };
        after_intro && before_end
    });

    SkipMarkers {
        intro_start_ms,
        intro_end_ms,
        outro_start_ms,
    }
}

/// Deterministic Emby chapter-based intro/outro marker extractor.
/// Matches standard Emby/IntroSkipper/MKV chapter names such as "Intro", "Opening", "OP", "片头",
/// and ending/credits markers in the final 35% of runtime.
pub fn extract_skip_markers(chapters: &[ChapterDto], duration_ms: Option<u64>) -> SkipMarkers {
    if chapters.is_empty() {
        return SkipMarkers::default();
    }

    let mut ordered: Vec<(u64, String)> = chapters
        .iter()
        .map(|c| {
            (
                ticks_to_ms(c.start_position_ticks),
                c.name.as_deref().unwrap_or("").trim().to_ascii_lowercase(),
            )
        })
        .collect();
    ordered.sort_by_key(|(start, _)| *start);

    let mut out = SkipMarkers::default();

    for (idx, (start_ms, label)) in ordered.iter().enumerate() {
        if out.intro_start_ms.is_none()
            && *start_ms <= 25 * 60 * 1000
            && is_intro_chapter_label(label)
        {
            if let Some((next_start, _)) = ordered.get(idx + 1) {
                let len = next_start.saturating_sub(*start_ms);
                if (15_000..=300_000).contains(&len) {
                    out.intro_start_ms = Some(*start_ms);
                    out.intro_end_ms = Some(*next_start);
                }
            }
        }

        if out.outro_start_ms.is_none() && is_outro_chapter_label(label) {
            let late_enough = match duration_ms {
                Some(dur) if dur > 0 => *start_ms >= (dur * 65) / 100,
                _ => *start_ms >= 5 * 60 * 1000,
            };
            if late_enough {
                out.outro_start_ms = Some(*start_ms);
            }
        }
    }

    out
}

fn is_intro_chapter_label(label: &str) -> bool {
    if label.is_empty() {
        return false;
    }
    label == "op"
        || label.starts_with("op ")
        || label.contains("intro")
        || label.contains("opening")
        || label.contains("片头")
        || label.contains("主题曲")
        || label.contains("theme song")
}

fn is_outro_chapter_label(label: &str) -> bool {
    if label.is_empty() {
        return false;
    }
    label == "ed"
        || label.starts_with("ed ")
        || label.contains("outro")
        || label.contains("credits")
        || label.contains("ending")
        || label.contains("片尾")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn clamps_interval_to_spec_and_throttles_with_monotonic_ms() {
        let mut policy = ProgressThrottlePolicy::new(3); // clamped up to 10s
        assert_eq!(policy.min_interval_ms, 10_000);
        assert!(policy.should_report(100_000, false));
        assert!(!policy.should_report(105_000, false));
        assert!(policy.should_report(106_000, true));
        assert!(!policy.should_report(112_000, false));
        assert!(policy.should_report(116_000, false));
    }

    #[test]
    fn coordinator_validates_registered_binding_and_isolates_reused_play_session_ids() {
        let coord = PlaybackSessionCoordinator::new(10);
        let sess1 = coord.register_session("default", "srv-a", "m1", "src-1", "ps-shared");

        // Unregistered / forged / mismatched bindings are rejected immediately (P0-02).
        assert_eq!(
            coord.evaluate_registered_event_at(
                "frama-sess-999",
                "srv-a",
                "m1",
                "src-1",
                "ps-shared",
                false,
                true,
                1_000,
            ),
            SessionReportDecision::IgnoredDuplicate
        );
        assert_eq!(
            coord.evaluate_registered_event_at(
                &sess1,
                "srv-b",
                "m1",
                "src-1",
                "ps-shared",
                false,
                true,
                1_000,
            ),
            SessionReportDecision::IgnoredDuplicate
        );
        assert_eq!(
            coord.evaluate_registered_event_at(
                "",
                "srv-a",
                "m1",
                "src-1",
                "ps-shared",
                false,
                true,
                1_000,
            ),
            SessionReportDecision::IgnoredDuplicate
        );

        // Registered session sends and throttles normally.
        assert_eq!(
            coord.evaluate_registered_event_at(
                &sess1,
                "srv-a",
                "m1",
                "src-1",
                "ps-shared",
                false,
                true,
                1_000,
            ),
            SessionReportDecision::Send {
                seq: 11,
                profile_id: "default".into(),
                server_id: "srv-a".into(),
            }
        );
        assert_eq!(
            coord.evaluate_registered_event_at(
                &sess1,
                "srv-a",
                "m1",
                "src-1",
                "ps-shared",
                false,
                false,
                5_000,
            ),
            SessionReportDecision::Throttled
        );

        // P1-01: Registering a second session with the EXACT SAME remote PlaySessionId BEFORE
        // the old session's STOPPED runs MUST NOT let old STOPPED terminate the new session!
        let sess2 = coord.register_session("default", "srv-a", "m1", "src-1", "ps-shared");
        assert_ne!(sess1, sess2);

        // Old session's late STOPPED terminates ONLY sess1.
        assert_eq!(
            coord.evaluate_registered_event_at(
                &sess1,
                "srv-a",
                "m1",
                "src-1",
                "ps-shared",
                true,
                true,
                6_000,
            ),
            SessionReportDecision::Send {
                seq: 12,
                profile_id: "default".into(),
                server_id: "srv-a".into(),
            }
        );
        assert_eq!(
            coord.evaluate_registered_event_at(
                &sess1,
                "srv-a",
                "m1",
                "src-1",
                "ps-shared",
                true,
                true,
                6_100,
            ),
            SessionReportDecision::IgnoredDuplicate
        );

        // New session sess2 still reports START, PROGRESS, and STOPPED cleanly!
        assert_eq!(
            coord.evaluate_registered_event_at(
                &sess2,
                "srv-a",
                "m1",
                "src-1",
                "ps-shared",
                false,
                true,
                6_200,
            ),
            SessionReportDecision::Send {
                seq: 13,
                profile_id: "default".into(),
                server_id: "srv-a".into(),
            }
        );
        assert_eq!(
            coord.evaluate_registered_event_at(
                &sess2,
                "srv-a",
                "m1",
                "src-1",
                "ps-shared",
                true,
                true,
                6_500,
            ),
            SessionReportDecision::Send {
                seq: 14,
                profile_id: "default".into(),
                server_id: "srv-a".into(),
            }
        );

        // A freshly constructed coordinator (simulating app restart) MUST NOT collide with sess1.
        let coord_restarted = PlaybackSessionCoordinator::new(14);
        let sess_after_restart =
            coord_restarted.register_session("default", "srv-a", "m1", "src-1", "ps-shared");
        assert_ne!(sess1, sess_after_restart);
    }

    #[test]
    fn extracts_intro_and_outro_markers_from_emby_chapters() {
        let chapters = vec![
            ChapterDto {
                start_position_ticks: 0,
                name: Some("Cold Open".into()),
            },
            ChapterDto {
                start_position_ticks: 600_000_000, // 60s
                name: Some("Opening / 片头".into()),
            },
            ChapterDto {
                start_position_ticks: 1_500_000_000, // 150s
                name: Some("Part 1".into()),
            },
            ChapterDto {
                start_position_ticks: 24_000_000_000, // 2400s
                name: Some("End Credits".into()),
            },
        ];
        let markers = extract_skip_markers(&chapters, Some(2_700_000));
        assert_eq!(markers.intro_start_ms, Some(60_000));
        assert_eq!(markers.intro_end_ms, Some(150_000));
        assert_eq!(markers.outro_start_ms, Some(2_400_000));

        // Custom overrides take precedence even when chapters are absent, and enforce safe non-overlap bounds.
        let custom =
            resolve_effective_skip_markers(&[], Some(2_700_000), Some(90_000), Some(150_000));
        assert_eq!(custom.intro_start_ms, Some(0));
        assert_eq!(custom.intro_end_ms, Some(90_000));
        assert_eq!(custom.outro_start_ms, Some(2_550_000));

        // Short episode (100s) with 95s intro and 20s outro must reject unsafe overlapping bounds.
        let unsafe_short =
            resolve_effective_skip_markers(&[], Some(100_000), Some(95_000), Some(20_000));
        assert_eq!(unsafe_short.intro_end_ms, None);
        assert_eq!(unsafe_short.outro_start_ms, Some(80_000));

        let overlapping =
            resolve_effective_skip_markers(&[], Some(100_000), Some(85_000), Some(20_000));
        assert_eq!(overlapping.intro_end_ms, Some(85_000));
        assert_eq!(overlapping.outro_start_ms, None);
    }
}
