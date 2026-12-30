mod actor;
mod crypto;

use std::collections::HashMap;
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;

use actor::DbActor;
use crypto::CredentialCipher;
use rusqlite::{params, Connection, OptionalExtension};
use thiserror::Error;

pub use crypto::parse_key_hex;

const SCHEMA_VERSION: i32 = 14;
pub const DEFAULT_PROFILE_ID: &str = "default";
pub const DEFAULT_PROFILE_NAME: &str = "默认成员";

#[derive(Debug, Error)]
pub enum StoreError {
    #[error("sqlite error: {0}")]
    Sqlite(#[from] rusqlite::Error),

    #[error("store lock poisoned")]
    LockPoisoned,

    #[error("database actor closed")]
    ActorClosed,

    #[error("credential encryption failed")]
    CredentialEncryptionFailed,

    #[error("credential decryption failed")]
    CredentialDecryptionFailed,

    #[error("server not found: {0}")]
    NotFound(String),

    #[error("invalid store operation: {0}")]
    InvalidOperation(String),
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct UserProfileRecord {
    pub id: String,
    pub name: String,
    pub is_active: bool,
    pub created_at: i64,
    pub updated_at: i64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ServerRecord {
    pub id: String,
    pub server_type: String, // "emby" | "jellyfin" | "plex" | "fnos"
    pub name: String,
    pub base_url: String,
    pub user_id: String,
    pub username: String,
    pub access_token: String,
    pub auth_extra: String,
    pub proxy_url: Option<String>,
    pub is_active: bool,
    pub created_at: i64,
    pub updated_at: i64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct OfflinePlaybackEventRecord {
    pub id: i64,
    pub server_id: String,
    pub item_id: String,
    pub media_source_id: String,
    pub play_session_id: String,
    pub client_session_id: String,
    pub event_kind: String, // "start" | "progress" | "stopped"
    pub position_ticks: u64,
    pub is_paused: bool,
    pub seq: u64,
    pub recorded_at: i64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ServerEndpointRecord {
    pub id: i64,
    pub server_id: String,
    pub label: String,
    pub base_url: String,
    pub last_latency_ms: Option<u64>,
    pub updated_at: i64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LocalPlaybackProgressRecord {
    pub server_id: String,
    pub item_id: String,
    pub position_ticks: u64,
    pub duration_ticks: Option<u64>,
    pub completed: bool,
    pub updated_at: i64,
    pub last_seq: u64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SeriesSkipPreferenceRecord {
    pub server_id: String,
    pub series_id: String,
    pub intro_end_ms: Option<u64>,
    pub outro_duration_ms: Option<u64>,
    pub updated_at: i64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PlaybackFailureSampleRecord {
    pub id: i64,
    pub failure_category: String,
    pub error_code: String,
    pub video_codec: Option<String>,
    pub audio_codec: Option<String>,
    pub container: Option<String>,
    pub hdr_format: Option<String>,
    pub device_abi: String,
    pub memory_tier: String,
    pub android_sdk: u32,
    pub used_local_relay: bool,
    pub ass_libass_enabled: bool,
    pub auto_frame_rate_enabled: bool,
    pub recorded_at: i64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PlaybackFailureCategoryCount {
    pub category: String,
    pub count: u32,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PlaybackDiagnosticsSnapshot {
    pub total_samples: u32,
    pub category_counts: Vec<PlaybackFailureCategoryCount>,
    pub recent_samples: Vec<PlaybackFailureSampleRecord>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ProfileSettingsSnapshot {
    pub profile_id: String,
    pub values: HashMap<String, String>,
    pub device_value: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ProfileTransferExportSnapshot {
    pub profile: UserProfileRecord,
    pub settings: ProfileSettingsSnapshot,
    pub servers: Vec<(ServerRecord, Vec<ServerEndpointRecord>)>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct EndpointMergeCandidate {
    pub server_id: String,
    pub label: String,
    pub base_url: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PlaybackTrackMemoryRecord {
    pub server_id: String,
    pub scope_key: String,
    pub media_source_id: Option<String>,
    pub media_source_name: Option<String>,
    pub media_source_badge: Option<String>,
    pub audio_language: Option<String>,
    pub audio_label: Option<String>,
    pub audio_codec: Option<String>,
    pub audio_track_index: Option<u32>,
    pub subtitle_mode: Option<String>,
    pub subtitle_language: Option<String>,
    pub subtitle_label: Option<String>,
    pub subtitle_codec: Option<String>,
    pub subtitle_track_index: Option<u32>,
    pub subtitle_external_id: Option<String>,
    pub updated_at: i64,
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct PlaybackTrackMemoryPatch {
    pub update_media_source: bool,
    pub media_source_id: Option<String>,
    pub media_source_name: Option<String>,
    pub media_source_badge: Option<String>,
    pub clear_track_indices_on_source_change: bool,
    pub update_audio: bool,
    pub audio_language: Option<String>,
    pub audio_label: Option<String>,
    pub audio_codec: Option<String>,
    pub audio_track_index: Option<u32>,
    pub update_subtitle: bool,
    pub subtitle_mode: Option<String>,
    pub subtitle_language: Option<String>,
    pub subtitle_label: Option<String>,
    pub subtitle_codec: Option<String>,
    pub subtitle_track_index: Option<u32>,
    pub subtitle_external_id: Option<String>,
}

/// Exclusive SQLite state owned solely by the dedicated single-writer DB actor thread.
/// Never wrapped in a `Mutex<Connection>` and never touched from Tokio worker threads.
pub struct StoreInner {
    conn: Connection,
    cipher: CredentialCipher,
}

impl StoreInner {
    fn open_internal(
        conn: Connection,
        cipher: CredentialCipher,
        allow_rotation_recovery: bool,
        expect_sealed: bool,
    ) -> Result<(Self, bool), StoreError> {
        let mut inner = Self { conn, cipher };
        inner.migrate()?;
        let credentials_reset = inner.cipher.initialize_and_migrate_db(
            &mut inner.conn,
            allow_rotation_recovery,
            expect_sealed,
        )?;
        Ok((inner, credentials_reset))
    }

    fn decrypt_server_record(&self, mut record: ServerRecord) -> Result<ServerRecord, StoreError> {
        record.access_token =
            self.cipher
                .decrypt_field(&record.id, "access_token", &record.access_token)?;
        record.auth_extra =
            self.cipher
                .decrypt_field(&record.id, "auth_extra", &record.auth_extra)?;
        Ok(record)
    }

    fn migrate(&mut self) -> Result<(), StoreError> {
        let conn = &mut self.conn;
        conn.pragma_update(None, "journal_mode", "WAL")?;
        conn.pragma_update(None, "synchronous", "NORMAL")?;
        conn.pragma_update(None, "busy_timeout", 5000)?;
        conn.pragma_update(None, "foreign_keys", "ON")?;

        let mut current_version: i32 =
            conn.query_row("PRAGMA user_version", [], |row| row.get(0))?;

        // V1 historical migration (immutable once shipped).
        if current_version < 1 {
            let tx = conn.transaction()?;
            tx.execute_batch(
                "CREATE TABLE IF NOT EXISTS servers (
                    id TEXT PRIMARY KEY,
                    name TEXT NOT NULL,
                    base_url TEXT NOT NULL,
                    user_id TEXT NOT NULL,
                    username TEXT NOT NULL,
                    access_token TEXT NOT NULL,
                    is_active INTEGER NOT NULL DEFAULT 0 CHECK (is_active IN (0, 1)),
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL
                );
                CREATE TABLE IF NOT EXISTS offline_playback_events (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    server_id TEXT NOT NULL,
                    item_id TEXT NOT NULL,
                    play_session_id TEXT NOT NULL,
                    event_kind TEXT NOT NULL CHECK (event_kind IN ('start', 'progress', 'stopped')),
                    position_ticks INTEGER NOT NULL,
                    is_paused INTEGER NOT NULL DEFAULT 0 CHECK (is_paused IN (0, 1)),
                    recorded_at INTEGER NOT NULL,
                    FOREIGN KEY (server_id) REFERENCES servers(id) ON DELETE CASCADE
                );
                CREATE INDEX IF NOT EXISTS idx_offline_events_server_item
                    ON offline_playback_events(server_id, item_id, recorded_at);",
            )?;
            tx.pragma_update(None, "user_version", 1)?;
            tx.commit()?;
            current_version = 1;
        }

        // V2 migration: add media_source_id, monotonic seq, and partial unique indexes so
        // progress snapshots coalesce safely without swallowing distinct stopped sessions.
        if current_version < 2 {
            let tx = conn.transaction()?;
            tx.execute_batch(
                "CREATE TABLE offline_playback_events_v2 (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    server_id TEXT NOT NULL,
                    item_id TEXT NOT NULL,
                    media_source_id TEXT NOT NULL DEFAULT '',
                    play_session_id TEXT NOT NULL,
                    event_kind TEXT NOT NULL CHECK (event_kind IN ('start', 'progress', 'stopped')),
                    position_ticks INTEGER NOT NULL,
                    is_paused INTEGER NOT NULL DEFAULT 0 CHECK (is_paused IN (0, 1)),
                    seq INTEGER NOT NULL DEFAULT 0,
                    recorded_at INTEGER NOT NULL,
                    FOREIGN KEY (server_id) REFERENCES servers(id) ON DELETE CASCADE
                );
                INSERT INTO offline_playback_events_v2 (
                    server_id, item_id, media_source_id, play_session_id,
                    event_kind, position_ticks, is_paused, seq, recorded_at
                )
                SELECT
                    server_id, item_id, '', play_session_id,
                    event_kind, position_ticks, is_paused, id, recorded_at
                FROM offline_playback_events;
                DROP TABLE offline_playback_events;
                ALTER TABLE offline_playback_events_v2 RENAME TO offline_playback_events;
                CREATE UNIQUE INDEX idx_offline_progress_session
                    ON offline_playback_events(server_id, item_id, media_source_id, play_session_id)
                    WHERE event_kind = 'progress';
                CREATE UNIQUE INDEX idx_offline_stopped_session
                    ON offline_playback_events(server_id, item_id, media_source_id, play_session_id)
                    WHERE event_kind = 'stopped';
                CREATE INDEX idx_offline_events_order
                    ON offline_playback_events(seq ASC, id ASC);",
            )?;
            tx.pragma_update(None, "user_version", 2)?;
            tx.commit()?;
            current_version = 2;
        }

        // V3 migration: persistent app settings table (default buffer preset, auto-next toggle).
        if current_version < 3 {
            let tx = conn.transaction()?;
            tx.execute_batch(
                "CREATE TABLE IF NOT EXISTS app_settings (
                    key TEXT PRIMARY KEY,
                    value TEXT NOT NULL,
                    updated_at INTEGER NOT NULL
                );",
            )?;
            tx.pragma_update(None, "user_version", 3)?;
            tx.commit()?;
            current_version = 3;
        }

        // V4 migration: per-server multi-route endpoints for latency probing & failover switching.
        if current_version < 4 {
            let tx = conn.transaction()?;
            tx.execute_batch(
                "CREATE TABLE IF NOT EXISTS server_endpoints (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    server_id TEXT NOT NULL,
                    label TEXT NOT NULL,
                    base_url TEXT NOT NULL,
                    last_latency_ms INTEGER,
                    updated_at INTEGER NOT NULL,
                    UNIQUE(server_id, base_url),
                    FOREIGN KEY (server_id) REFERENCES servers(id) ON DELETE CASCADE
                );",
            )?;
            tx.pragma_update(None, "user_version", 4)?;
            tx.commit()?;
            current_version = 4;
        }

        // V5 migration: local playback progress guard to shield resume timestamps against
        // Emby / reverse-proxy read-cache lag and offline queue retry windows.
        if current_version < 5 {
            let tx = conn.transaction()?;
            tx.execute_batch(
                "CREATE TABLE IF NOT EXISTS local_playback_progress (
                    server_id TEXT NOT NULL,
                    item_id TEXT NOT NULL,
                    position_ticks INTEGER NOT NULL,
                    duration_ticks INTEGER,
                    completed INTEGER NOT NULL DEFAULT 0 CHECK (completed IN (0, 1)),
                    updated_at INTEGER NOT NULL,
                    PRIMARY KEY (server_id, item_id),
                    FOREIGN KEY (server_id) REFERENCES servers(id) ON DELETE CASCADE
                );
                CREATE INDEX IF NOT EXISTS idx_local_progress_server_updated
                    ON local_playback_progress(server_id, updated_at DESC);",
            )?;
            tx.pragma_update(None, "user_version", 5)?;
            tx.commit()?;
            current_version = 5;
        }

        // V6 migration: multi-server backend kind ("emby" | "jellyfin" | "plex" | "fnos")
        // plus optional backend-specific auth metadata (e.g., fnOS authx signing secret).
        if current_version < 6 {
            let tx = conn.transaction()?;
            tx.execute_batch(
                "ALTER TABLE servers ADD COLUMN server_type TEXT NOT NULL DEFAULT 'emby';
                 ALTER TABLE servers ADD COLUMN auth_extra TEXT NOT NULL DEFAULT '';",
            )?;
            tx.pragma_update(None, "user_version", 6)?;
            tx.commit()?;
            current_version = 6;
        }

        // V7 migration: lightweight per-server item rating cache so poster walls & resume rows
        // retain ratings when reverse-proxy / Latest endpoints omit rating fields.
        if current_version < 7 {
            let tx = conn.transaction()?;
            tx.execute_batch(
                "CREATE TABLE IF NOT EXISTS item_rating_cache (
                    server_id TEXT NOT NULL,
                    item_id TEXT NOT NULL,
                    rating REAL NOT NULL,
                    updated_at INTEGER NOT NULL,
                    PRIMARY KEY (server_id, item_id),
                    FOREIGN KEY (server_id) REFERENCES servers(id) ON DELETE CASCADE
                );
                CREATE INDEX IF NOT EXISTS idx_item_rating_cache_server
                    ON item_rating_cache(server_id);",
            )?;
            tx.pragma_update(None, "user_version", 7)?;
            tx.commit()?;
            current_version = 7;
        }

        // V8 migration: persistent per-server media source, audio track, and subtitle memory
        // keyed by "item:<item_id>" (exact movie/episode) and "series:<series_id>" (cross-episode binge).
        if current_version < 8 {
            let tx = conn.transaction()?;
            tx.execute_batch(
                "CREATE TABLE IF NOT EXISTS playback_track_memory (
                    server_id TEXT NOT NULL,
                    scope_key TEXT NOT NULL,
                    media_source_id TEXT,
                    media_source_name TEXT,
                    media_source_badge TEXT,
                    audio_language TEXT,
                    audio_label TEXT,
                    audio_codec TEXT,
                    audio_track_index INTEGER,
                    subtitle_mode TEXT,
                    subtitle_language TEXT,
                    subtitle_label TEXT,
                    subtitle_codec TEXT,
                    subtitle_track_index INTEGER,
                    subtitle_external_id TEXT,
                    updated_at INTEGER NOT NULL,
                    PRIMARY KEY (server_id, scope_key),
                    FOREIGN KEY (server_id) REFERENCES servers(id) ON DELETE CASCADE
                );
                CREATE INDEX IF NOT EXISTS idx_playback_track_memory_server
                    ON playback_track_memory(server_id, updated_at DESC);",
            )?;
            tx.pragma_update(None, "user_version", 8)?;
            tx.commit()?;
            current_version = 8;
        }

        // V9 migration: multi-user local profiles isolating servers, active selection,
        // per-profile preferences, progress caches, track memory, and offline queues.
        if current_version < 9 {
            let tx = conn.transaction()?;
            tx.execute_batch(
                "CREATE TABLE IF NOT EXISTS local_profiles (
                    id TEXT PRIMARY KEY,
                    name TEXT NOT NULL,
                    is_active INTEGER NOT NULL DEFAULT 0 CHECK (is_active IN (0, 1)),
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL
                );
                INSERT OR IGNORE INTO local_profiles (id, name, is_active, created_at, updated_at)
                VALUES ('default', '默认成员', 1, 0, 0);
                ALTER TABLE servers ADD COLUMN profile_id TEXT NOT NULL DEFAULT 'default';
                CREATE INDEX IF NOT EXISTS idx_servers_profile_active
                    ON servers(profile_id, is_active DESC, updated_at DESC);",
            )?;
            tx.pragma_update(None, "user_version", 9)?;
            tx.commit()?;
            current_version = 9;
        }

        // V10 migration: persist monotonic playback event sequence on local_playback_progress
        // so Compare-And-Guard stale cleanup never clobbers a newer progress written in the same second.
        if current_version < 10 {
            let tx = conn.transaction()?;
            tx.execute_batch(
                "ALTER TABLE local_playback_progress ADD COLUMN last_seq INTEGER NOT NULL DEFAULT 0;",
            )?;
            tx.pragma_update(None, "user_version", 10)?;
            tx.commit()?;
            current_version = 10;
        }

        // V11 migration: scope offline playback queue deduplication & pruning by local `client_session_id`
        // so two local sessions sharing a reused remote `play_session_id` never overwrite or delete each other.
        if current_version < 11 {
            let tx = conn.transaction()?;
            tx.execute_batch(
                "ALTER TABLE offline_playback_events ADD COLUMN client_session_id TEXT NOT NULL DEFAULT '';
                 UPDATE offline_playback_events
                    SET client_session_id = play_session_id
                  WHERE client_session_id = '';
                 DROP INDEX IF EXISTS idx_offline_progress_session;
                 DROP INDEX IF EXISTS idx_offline_stopped_session;
                 CREATE UNIQUE INDEX idx_offline_progress_session
                     ON offline_playback_events(server_id, item_id, media_source_id, client_session_id)
                     WHERE event_kind = 'progress';
                 CREATE UNIQUE INDEX idx_offline_stopped_session
                     ON offline_playback_events(server_id, item_id, media_source_id, client_session_id)
                     WHERE event_kind = 'stopped';",
            )?;
            tx.pragma_update(None, "user_version", 11)?;
            tx.commit()?;
            current_version = 11;
        }

        // V12 migration: per-server custom intro/outro skip durations for series/items
        // lacking embedded MKV/server chapters. Cascades automatically when server/profile is deleted.
        if current_version < 12 {
            let tx = conn.transaction()?;
            tx.execute_batch(
                "CREATE TABLE IF NOT EXISTS series_skip_preferences (
                    server_id TEXT NOT NULL,
                    series_id TEXT NOT NULL,
                    intro_end_ms INTEGER,
                    outro_duration_ms INTEGER,
                    updated_at INTEGER NOT NULL,
                    PRIMARY KEY (server_id, series_id),
                    FOREIGN KEY (server_id) REFERENCES servers(id) ON DELETE CASCADE
                );",
            )?;
            tx.pragma_update(None, "user_version", 12)?;
            tx.commit()?;
            current_version = 12;
        }

        // V13 migration: privacy-safe, device-scoped playback failure diagnostics samples
        // (zero URLs, tokens, usernames, file paths, or media titles) for empirical codec/playback
        // telemetry and future engine-evolution decisions.
        if current_version < 13 {
            let tx = conn.transaction()?;
            tx.execute_batch(
                "CREATE TABLE IF NOT EXISTS playback_failure_samples (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    failure_category TEXT NOT NULL,
                    error_code TEXT NOT NULL,
                    video_codec TEXT,
                    audio_codec TEXT,
                    container TEXT,
                    hdr_format TEXT,
                    device_abi TEXT NOT NULL,
                    memory_tier TEXT NOT NULL,
                    android_sdk INTEGER NOT NULL,
                    used_local_relay INTEGER NOT NULL DEFAULT 0 CHECK (used_local_relay IN (0, 1)),
                    ass_libass_enabled INTEGER NOT NULL DEFAULT 0 CHECK (ass_libass_enabled IN (0, 1)),
                    auto_frame_rate_enabled INTEGER NOT NULL DEFAULT 0 CHECK (auto_frame_rate_enabled IN (0, 1)),
                    recorded_at INTEGER NOT NULL
                );
                CREATE INDEX IF NOT EXISTS idx_playback_failure_samples_recorded
                    ON playback_failure_samples(recorded_at DESC, id DESC);
                CREATE INDEX IF NOT EXISTS idx_playback_failure_samples_category
                    ON playback_failure_samples(failure_category);",
            )?;
            tx.pragma_update(None, "user_version", 13)?;
            tx.commit()?;
            current_version = 13;
        }

        // V14 migration: per-server optional passwordless HTTP proxy URL (empty string = strict direct).
        if current_version < 14 {
            let tx = conn.transaction()?;
            tx.execute_batch("ALTER TABLE servers ADD COLUMN proxy_url TEXT NOT NULL DEFAULT '';")?;
            tx.pragma_update(None, "user_version", SCHEMA_VERSION)?;
            tx.commit()?;
        }

        Ok(())
    }

    pub fn list_profiles(&self) -> Result<Vec<UserProfileRecord>, StoreError> {
        let conn = &self.conn;
        let mut stmt = conn.prepare(
            "SELECT id, name, is_active, created_at, updated_at
             FROM local_profiles
             ORDER BY is_active DESC, created_at ASC, id ASC",
        )?;
        let rows = stmt.query_map([], map_profile_row)?;
        let mut out = Vec::new();
        for row in rows {
            out.push(row?);
        }
        Ok(out)
    }

    pub fn get_active_profile(&self) -> Result<UserProfileRecord, StoreError> {
        let conn = &self.conn;
        if let Some(active) = conn
            .query_row(
                "SELECT id, name, is_active, created_at, updated_at
                 FROM local_profiles
                 WHERE is_active = 1
                 LIMIT 1",
                [],
                map_profile_row,
            )
            .optional()?
        {
            return Ok(active);
        }
        if let Some(fallback) = conn
            .query_row(
                "SELECT id, name, is_active, created_at, updated_at
                 FROM local_profiles
                 ORDER BY created_at ASC, id ASC
                 LIMIT 1",
                [],
                map_profile_row,
            )
            .optional()?
        {
            return Ok(fallback);
        }
        Ok(UserProfileRecord {
            id: DEFAULT_PROFILE_ID.to_string(),
            name: DEFAULT_PROFILE_NAME.to_string(),
            is_active: true,
            created_at: 0,
            updated_at: 0,
        })
    }

    pub fn create_profile(
        &mut self,
        id: &str,
        name: &str,
        now: i64,
    ) -> Result<UserProfileRecord, StoreError> {
        let conn = &mut self.conn;
        let tx = conn.transaction()?;
        tx.execute(
            "INSERT INTO local_profiles (id, name, is_active, created_at, updated_at)
             VALUES (?1, ?2, 0, ?3, ?3)",
            params![id, name, now],
        )?;
        tx.commit()?;
        Ok(UserProfileRecord {
            id: id.to_string(),
            name: name.to_string(),
            is_active: false,
            created_at: now,
            updated_at: now,
        })
    }

    pub fn switch_active_profile(
        &mut self,
        profile_id: &str,
        now: i64,
    ) -> Result<UserProfileRecord, StoreError> {
        let conn = &mut self.conn;
        let tx = conn.transaction()?;
        let exists: i64 = tx.query_row(
            "SELECT COUNT(1) FROM local_profiles WHERE id = ?1",
            params![profile_id],
            |r| r.get(0),
        )?;
        if exists == 0 {
            return Err(StoreError::NotFound(format!("profile:{profile_id}")));
        }
        tx.execute("UPDATE local_profiles SET is_active = 0", [])?;
        tx.execute(
            "UPDATE local_profiles SET is_active = 1, updated_at = ?2 WHERE id = ?1",
            params![profile_id, now],
        )?;
        let updated = tx.query_row(
            "SELECT id, name, is_active, created_at, updated_at
             FROM local_profiles WHERE id = ?1 LIMIT 1",
            params![profile_id],
            map_profile_row,
        )?;
        tx.commit()?;
        Ok(updated)
    }

    pub fn delete_profile(&mut self, profile_id: &str, now: i64) -> Result<(), StoreError> {
        let conn = &mut self.conn;
        let tx = conn.transaction()?;
        let total: i64 = tx.query_row("SELECT COUNT(1) FROM local_profiles", [], |r| r.get(0))?;
        if total <= 1 {
            return Err(StoreError::InvalidOperation(
                "至少需要保留一个家庭成员空间".to_string(),
            ));
        }
        let target_active: Option<i64> = tx
            .query_row(
                "SELECT is_active FROM local_profiles WHERE id = ?1 LIMIT 1",
                params![profile_id],
                |r| r.get(0),
            )
            .optional()?;
        let Some(was_active) = target_active else {
            return Err(StoreError::NotFound(format!("profile:{profile_id}")));
        };
        // Deleting profile servers cascades to endpoints, local progress, ratings, track memory, and offline events.
        tx.execute(
            "DELETE FROM servers WHERE profile_id = ?1",
            params![profile_id],
        )?;
        let escaped_profile = escape_like_literal(profile_id);
        let settings_prefix = format!("profile:{escaped_profile}:%");
        tx.execute(
            "DELETE FROM app_settings WHERE key LIKE ?1 ESCAPE '\\'",
            params![settings_prefix],
        )?;
        if profile_id == DEFAULT_PROFILE_ID {
            tx.execute(
                "DELETE FROM app_settings WHERE key IN (
                    'default_buffer_preset',
                    'auto_play_next_episode',
                    'auto_skip_intro',
                    'subtitle_scale',
                    'subtitle_bottom_padding',
                    'subtitle_style_preset',
                    'enable_ass_libass',
                    'enable_local_media_relay',
                    'enable_auto_frame_rate'
                 )",
                [],
            )?;
        }
        tx.execute(
            "DELETE FROM local_profiles WHERE id = ?1",
            params![profile_id],
        )?;
        if was_active != 0 {
            tx.execute(
                "UPDATE local_profiles SET is_active = 1, updated_at = ?1
                 WHERE id = (SELECT id FROM local_profiles ORDER BY created_at ASC, id ASC LIMIT 1)",
                params![now],
            )?;
        }
        tx.commit()?;
        Ok(())
    }

    pub fn upsert_server_and_activate(&mut self, record: &ServerRecord) -> Result<(), StoreError> {
        let active_profile_id = self.get_active_profile()?.id;
        self.upsert_server_and_activate_in_profile(
            &active_profile_id,
            record,
            None,
            record.updated_at,
        )
    }

    /// Atomically upsert and activate a server strictly within `expected_profile_id`:
    /// - Fails if `expected_profile_id` no longer exists or is no longer active (prevents login-in-flight profile swap).
    /// - Fails if an existing row with `record.id` belongs to a different profile (never re-parents existing servers).
    /// - Never updates `profile_id` in ON CONFLICT DO UPDATE.
    pub fn upsert_server_and_activate_in_profile(
        &mut self,
        expected_profile_id: &str,
        record: &ServerRecord,
        initial_endpoint_label: Option<&str>,
        now: i64,
    ) -> Result<(), StoreError> {
        let stored_access_token =
            self.cipher
                .encrypt_field(&record.id, "access_token", &record.access_token)?;
        let stored_auth_extra =
            self.cipher
                .encrypt_field(&record.id, "auth_extra", &record.auth_extra)?;
        let conn = &mut self.conn;
        let tx = conn.transaction()?;
        let profile_exists: i64 = tx.query_row(
            "SELECT COUNT(1) FROM local_profiles WHERE id = ?1",
            params![expected_profile_id],
            |r| r.get(0),
        )?;
        if profile_exists == 0 {
            return Err(StoreError::InvalidOperation(
                "目标成员空间不存在，登录已取消".to_string(),
            ));
        }
        let active_profile_id = resolve_active_profile_id_tx(&tx)?;
        if active_profile_id != expected_profile_id {
            return Err(StoreError::InvalidOperation(
                "登录期间已切换成员空间，为防账号串写已取消保存，请重试".to_string(),
            ));
        }
        let existing_owner: Option<String> = tx
            .query_row(
                "SELECT profile_id FROM servers WHERE id = ?1 LIMIT 1",
                params![record.id],
                |r| r.get(0),
            )
            .optional()?;
        if let Some(owner) = existing_owner {
            if owner != expected_profile_id {
                return Err(StoreError::InvalidOperation(
                    "服务器归属冲突：禁止覆盖其他成员空间的服务器记录".to_string(),
                ));
            }
        }
        tx.execute(
            "UPDATE servers SET is_active = 0 WHERE profile_id = ?1",
            params![expected_profile_id],
        )?;
        let stored_proxy_url = record.proxy_url.as_deref().map(str::trim).unwrap_or("");
        tx.execute(
            "INSERT INTO servers (id, server_type, name, base_url, user_id, username, access_token, auth_extra, is_active, created_at, updated_at, profile_id, proxy_url)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, 1, ?9, ?10, ?11, ?12)
             ON CONFLICT(id) DO UPDATE SET
               server_type = excluded.server_type,
               name = excluded.name,
               base_url = excluded.base_url,
               user_id = excluded.user_id,
               username = excluded.username,
               access_token = excluded.access_token,
               auth_extra = excluded.auth_extra,
               proxy_url = CASE
                 WHEN excluded.proxy_url != '' THEN excluded.proxy_url
                 ELSE servers.proxy_url
               END,
               is_active = 1,
               updated_at = excluded.updated_at",
            params![
                record.id,
                record.server_type,
                record.name,
                record.base_url,
                record.user_id,
                record.username,
                stored_access_token,
                stored_auth_extra,
                record.created_at,
                record.updated_at,
                expected_profile_id,
                stored_proxy_url,
            ],
        )?;
        if let Some(label) = initial_endpoint_label {
            tx.execute(
                "INSERT INTO server_endpoints (server_id, label, base_url, last_latency_ms, updated_at)
                 VALUES (?1, ?2, ?3, NULL, ?4)
                 ON CONFLICT(server_id, base_url) DO UPDATE SET
                   label = excluded.label,
                   updated_at = excluded.updated_at",
                params![record.id, label, record.base_url, now],
            )?;
        }
        tx.commit()?;
        Ok(())
    }

    pub fn list_servers(&self) -> Result<Vec<ServerRecord>, StoreError> {
        let conn = &self.conn;
        let active_profile_id = resolve_active_profile_id_conn(conn)?;
        let mut stmt = conn.prepare(
            "SELECT id, server_type, name, base_url, user_id, username, access_token, auth_extra, is_active, created_at, updated_at, proxy_url
             FROM servers
             WHERE profile_id = ?1
             ORDER BY is_active DESC, updated_at DESC",
        )?;
        let rows = stmt.query_map(params![active_profile_id], map_server_row)?;
        let mut out = Vec::new();
        for row in rows {
            out.push(self.decrypt_server_record(row?)?);
        }
        Ok(out)
    }

    /// List non-sensitive server profile metadata for the active profile without failing the whole
    /// list if an isolated server row has corrupted credentials (P2-A).
    /// Secret columns are cleared on the returned summaries; actual authenticated calls still go
    /// through `get_active_server` / `get_server_by_id` which enforce strict fail-closed decryption.
    pub fn list_server_summaries(&self) -> Result<Vec<ServerRecord>, StoreError> {
        let conn = &self.conn;
        let active_profile_id = resolve_active_profile_id_conn(conn)?;
        let mut stmt = conn.prepare(
            "SELECT id, server_type, name, base_url, user_id, username, '', '', is_active, created_at, updated_at, proxy_url
             FROM servers
             WHERE profile_id = ?1
             ORDER BY is_active DESC, updated_at DESC",
        )?;
        let rows = stmt.query_map(params![active_profile_id], map_server_row)?;
        let mut out = Vec::new();
        for row in rows {
            out.push(row?);
        }
        Ok(out)
    }

    pub fn get_active_server(&self) -> Result<Option<ServerRecord>, StoreError> {
        Ok(self.get_active_server_with_profile()?.map(|(_, srv)| srv))
    }

    /// Atomically read the active profile ID and its active server under one lock.
    pub fn get_active_server_with_profile(
        &self,
    ) -> Result<Option<(String, ServerRecord)>, StoreError> {
        let conn = &self.conn;
        let active_profile_id = resolve_active_profile_id_conn(conn)?;
        let row = conn
            .query_row(
                "SELECT id, server_type, name, base_url, user_id, username, access_token, auth_extra, is_active, created_at, updated_at, proxy_url
                 FROM servers WHERE profile_id = ?1 AND is_active = 1 LIMIT 1",
                params![active_profile_id],
                map_server_row,
            )
            .optional()?;
        match row {
            Some(srv) => Ok(Some((active_profile_id, self.decrypt_server_record(srv)?))),
            None => Ok(None),
        }
    }

    /// Read the active server for a specific profile WITHOUT mutating `local_profiles.is_active`.
    /// Falls back to the most recently updated server in that profile if none is flagged active.
    pub fn get_active_server_for_profile(
        &self,
        profile_id: &str,
    ) -> Result<Option<ServerRecord>, StoreError> {
        let conn = &self.conn;
        let row = conn
            .query_row(
                "SELECT id, server_type, name, base_url, user_id, username, access_token, auth_extra, is_active, created_at, updated_at, proxy_url
                 FROM servers
                 WHERE profile_id = ?1
                 ORDER BY is_active DESC, updated_at DESC
                 LIMIT 1",
                params![profile_id],
                map_server_row,
            )
            .optional()?;
        row.map(|srv| self.decrypt_server_record(srv)).transpose()
    }

    /// Atomically switch the active profile AND active server inside a single SQLite transaction.
    /// If either `profile_id` or `server_id` (belonging to `profile_id`) does not exist, SQLite
    /// automatically rolls back the entire transaction with zero partial state.
    pub fn switch_active_profile_and_server(
        &mut self,
        profile_id: &str,
        server_id: &str,
        now: i64,
    ) -> Result<Vec<ServerRecord>, StoreError> {
        let conn = &mut self.conn;
        let tx = conn.transaction()?;
        let profile_exists: i64 = tx.query_row(
            "SELECT COUNT(1) FROM local_profiles WHERE id = ?1",
            params![profile_id],
            |r| r.get(0),
        )?;
        if profile_exists == 0 {
            return Err(StoreError::NotFound(format!("profile:{profile_id}")));
        }
        let server_exists: i64 = tx.query_row(
            "SELECT COUNT(1) FROM servers WHERE id = ?1 AND profile_id = ?2",
            params![server_id, profile_id],
            |r| r.get(0),
        )?;
        if server_exists == 0 {
            return Err(StoreError::NotFound(server_id.to_string()));
        }
        tx.execute("UPDATE local_profiles SET is_active = 0", [])?;
        tx.execute(
            "UPDATE local_profiles SET is_active = 1, updated_at = ?2 WHERE id = ?1",
            params![profile_id, now],
        )?;
        tx.execute(
            "UPDATE servers SET is_active = 0 WHERE profile_id = ?1",
            params![profile_id],
        )?;
        tx.execute(
            "UPDATE servers SET is_active = 1 WHERE id = ?1 AND profile_id = ?2",
            params![server_id, profile_id],
        )?;
        let out = {
            let mut stmt = tx.prepare(
                "SELECT id, server_type, name, base_url, user_id, username, '', '', is_active, created_at, updated_at, proxy_url
                 FROM servers
                 WHERE profile_id = ?1
                 ORDER BY is_active DESC, updated_at DESC",
            )?;
            let rows = stmt.query_map(params![profile_id], map_server_row)?;
            let mut summaries = Vec::new();
            for row in rows {
                summaries.push(row?);
            }
            summaries
        };
        tx.commit()?;
        Ok(out)
    }

    pub fn get_server_by_id(&self, server_id: &str) -> Result<Option<ServerRecord>, StoreError> {
        let conn = &self.conn;
        let row = conn
            .query_row(
                "SELECT id, server_type, name, base_url, user_id, username, access_token, auth_extra, is_active, created_at, updated_at, proxy_url
                 FROM servers WHERE id = ?1 LIMIT 1",
                params![server_id],
                map_server_row,
            )
            .optional()?;
        row.map(|srv| self.decrypt_server_record(srv)).transpose()
    }

    pub fn get_server_by_id_in_profile(
        &self,
        profile_id: &str,
        server_id: &str,
    ) -> Result<Option<ServerRecord>, StoreError> {
        let conn = &self.conn;
        let row = conn
            .query_row(
                "SELECT id, server_type, name, base_url, user_id, username, access_token, auth_extra, is_active, created_at, updated_at, proxy_url
                 FROM servers WHERE id = ?1 AND profile_id = ?2 LIMIT 1",
                params![server_id, profile_id],
                map_server_row,
            )
            .optional()?;
        row.map(|srv| self.decrypt_server_record(srv)).transpose()
    }

    pub fn switch_active_server(&mut self, server_id: &str) -> Result<(), StoreError> {
        let conn = &mut self.conn;
        let tx = conn.transaction()?;
        let active_profile_id = resolve_active_profile_id_tx(&tx)?;
        let exists: i64 = tx.query_row(
            "SELECT COUNT(1) FROM servers WHERE id = ?1 AND profile_id = ?2",
            params![server_id, active_profile_id],
            |row| row.get(0),
        )?;
        if exists == 0 {
            return Err(StoreError::NotFound(server_id.to_string()));
        }
        tx.execute(
            "UPDATE servers SET is_active = 0 WHERE profile_id = ?1",
            params![active_profile_id],
        )?;
        tx.execute(
            "UPDATE servers SET is_active = 1 WHERE id = ?1 AND profile_id = ?2",
            params![server_id, active_profile_id],
        )?;
        tx.commit()?;
        Ok(())
    }

    pub fn remove_server(&mut self, server_id: &str) -> Result<(), StoreError> {
        let conn = &mut self.conn;
        let tx = conn.transaction()?;
        let active_profile_id = resolve_active_profile_id_tx(&tx)?;
        let deleted = tx.execute(
            "DELETE FROM servers WHERE id = ?1 AND profile_id = ?2",
            params![server_id, active_profile_id],
        )?;
        if deleted == 0 {
            return Err(StoreError::NotFound(server_id.to_string()));
        }
        let active_count: i64 = tx.query_row(
            "SELECT COUNT(1) FROM servers WHERE profile_id = ?1 AND is_active = 1",
            params![active_profile_id],
            |r| r.get(0),
        )?;
        if active_count == 0 {
            tx.execute(
                "UPDATE servers SET is_active = 1
                 WHERE id = (SELECT id FROM servers WHERE profile_id = ?1 ORDER BY updated_at DESC LIMIT 1)",
                params![active_profile_id],
            )?;
        }
        tx.commit()?;
        Ok(())
    }

    pub fn max_offline_event_seq(&self) -> Result<u64, StoreError> {
        let conn = &self.conn;
        let max_seq: i64 = conn.query_row(
            "SELECT COALESCE(MAX(seq), 0) FROM offline_playback_events",
            [],
            |r| r.get(0),
        )?;
        Ok(max_seq.max(0) as u64)
    }

    /// Highest persisted monotonic playback sequence across both offline queue and local progress cache.
    pub fn max_playback_seq(&self) -> Result<u64, StoreError> {
        let conn = &self.conn;
        let max_offline: i64 = conn.query_row(
            "SELECT COALESCE(MAX(seq), 0) FROM offline_playback_events",
            [],
            |r| r.get(0),
        )?;
        let max_local: i64 = conn.query_row(
            "SELECT COALESCE(MAX(last_seq), 0) FROM local_playback_progress",
            [],
            |r| r.get(0),
        )?;
        Ok(max_offline.max(max_local).max(0) as u64)
    }

    /// Persist a failed playback report into SQLite with monotonic seq ordering:
    /// - `progress` coalesces per `(server, item, media_source, client_session_id)` and never regresses seq.
    /// - `stopped` stays distinct per local `client_session_id`, supersedes older `start`/`progress` of the
    ///   same local session only, and never overwrites a different local session reusing the same remote `play_session_id`.
    pub fn enqueue_offline_playback_event(
        &mut self,
        event: &OfflinePlaybackEventRecord,
    ) -> Result<(), StoreError> {
        let conn = &mut self.conn;
        let tx = conn.transaction()?;
        let seq_i64 = i64::try_from(event.seq).unwrap_or(i64::MAX);
        let pos_i64 = i64::try_from(event.position_ticks).unwrap_or(i64::MAX);
        let paused_int = if event.is_paused { 1 } else { 0 };
        let effective_client_session_id = if event.client_session_id.trim().is_empty() {
            event.play_session_id.as_str()
        } else {
            event.client_session_id.trim()
        };

        match event.event_kind.as_str() {
            "progress" => {
                // If this local session already queued a newer stopped event, ignore late progress.
                let has_newer_stopped: i64 = tx.query_row(
                    "SELECT COUNT(1) FROM offline_playback_events
                     WHERE server_id = ?1 AND item_id = ?2 AND media_source_id = ?3
                       AND client_session_id = ?4 AND event_kind = 'stopped' AND seq >= ?5",
                    params![
                        event.server_id,
                        event.item_id,
                        event.media_source_id,
                        effective_client_session_id,
                        seq_i64
                    ],
                    |r| r.get(0),
                )?;
                if has_newer_stopped == 0 {
                    tx.execute(
                        "INSERT INTO offline_playback_events (
                            server_id, item_id, media_source_id, play_session_id, client_session_id,
                            event_kind, position_ticks, is_paused, seq, recorded_at
                         ) VALUES (?1, ?2, ?3, ?4, ?5, 'progress', ?6, ?7, ?8, ?9)
                         ON CONFLICT(server_id, item_id, media_source_id, client_session_id)
                         WHERE event_kind = 'progress'
                         DO UPDATE SET
                           play_session_id = excluded.play_session_id,
                           position_ticks = excluded.position_ticks,
                           is_paused = excluded.is_paused,
                           seq = excluded.seq,
                           recorded_at = excluded.recorded_at
                         WHERE excluded.seq >= offline_playback_events.seq",
                        params![
                            event.server_id,
                            event.item_id,
                            event.media_source_id,
                            event.play_session_id,
                            effective_client_session_id,
                            pos_i64,
                            paused_int,
                            seq_i64,
                            event.recorded_at,
                        ],
                    )?;
                }
            }
            "stopped" => {
                tx.execute(
                    "DELETE FROM offline_playback_events
                     WHERE server_id = ?1 AND item_id = ?2 AND media_source_id = ?3
                       AND client_session_id = ?4 AND event_kind IN ('start', 'progress')
                       AND seq <= ?5",
                    params![
                        event.server_id,
                        event.item_id,
                        event.media_source_id,
                        effective_client_session_id,
                        seq_i64,
                    ],
                )?;
                tx.execute(
                    "INSERT INTO offline_playback_events (
                        server_id, item_id, media_source_id, play_session_id, client_session_id,
                        event_kind, position_ticks, is_paused, seq, recorded_at
                     ) VALUES (?1, ?2, ?3, ?4, ?5, 'stopped', ?6, ?7, ?8, ?9)
                     ON CONFLICT(server_id, item_id, media_source_id, client_session_id)
                     WHERE event_kind = 'stopped'
                     DO UPDATE SET
                       play_session_id = excluded.play_session_id,
                       position_ticks = excluded.position_ticks,
                       is_paused = excluded.is_paused,
                       seq = excluded.seq,
                       recorded_at = excluded.recorded_at
                     WHERE excluded.seq >= offline_playback_events.seq",
                    params![
                        event.server_id,
                        event.item_id,
                        event.media_source_id,
                        event.play_session_id,
                        effective_client_session_id,
                        pos_i64,
                        paused_int,
                        seq_i64,
                        event.recorded_at,
                    ],
                )?;
            }
            _ => {
                tx.execute(
                    "INSERT INTO offline_playback_events (
                        server_id, item_id, media_source_id, play_session_id, client_session_id,
                        event_kind, position_ticks, is_paused, seq, recorded_at
                     ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10)",
                    params![
                        event.server_id,
                        event.item_id,
                        event.media_source_id,
                        event.play_session_id,
                        effective_client_session_id,
                        event.event_kind,
                        pos_i64,
                        paused_int,
                        seq_i64,
                        event.recorded_at,
                    ],
                )?;
            }
        }

        tx.commit()?;
        Ok(())
    }

    pub fn list_pending_playback_events(
        &self,
        limit: usize,
    ) -> Result<Vec<OfflinePlaybackEventRecord>, StoreError> {
        let active_profile = self.get_active_profile()?;
        self.list_pending_playback_events_for_profile(&active_profile.id, limit)
    }

    pub fn list_pending_playback_events_for_profile(
        &self,
        profile_id: &str,
        limit: usize,
    ) -> Result<Vec<OfflinePlaybackEventRecord>, StoreError> {
        let conn = &self.conn;
        let capped = i64::try_from(limit.clamp(1, 200)).unwrap_or(200);
        let mut stmt = conn.prepare(
            "SELECT e.id, e.server_id, e.item_id, e.media_source_id, e.play_session_id,
                    e.client_session_id, e.event_kind, e.position_ticks, e.is_paused, e.seq, e.recorded_at
             FROM offline_playback_events e
             INNER JOIN servers s ON s.id = e.server_id
             WHERE s.profile_id = ?1
             ORDER BY e.seq ASC, e.id ASC
             LIMIT ?2",
        )?;
        let rows = stmt.query_map(params![profile_id, capped], map_offline_event_row)?;
        let mut out = Vec::new();
        for row in rows {
            out.push(row?);
        }
        Ok(out)
    }

    /// Atomically drop a stale offline event only when `seq` is unchanged, and clear
    /// `local_playback_progress` only when no newer offline event exists for the same item
    /// and the stored local progress is no newer than `max_local_updated_at`.
    pub fn drop_stale_offline_event_and_maybe_clear_local(
        &mut self,
        event_id: i64,
        expected_seq: u64,
        server_id: &str,
        item_id: &str,
        max_local_updated_at: i64,
    ) -> Result<bool, StoreError> {
        let conn = &mut self.conn;
        let tx = conn.transaction()?;
        let seq_i64 = i64::try_from(expected_seq).unwrap_or(i64::MAX);
        let deleted = tx.execute(
            "DELETE FROM offline_playback_events WHERE id = ?1 AND seq = ?2",
            params![event_id, seq_i64],
        )?;
        if deleted == 0 {
            tx.commit()?;
            return Ok(false);
        }
        let remaining_for_item: i64 = tx.query_row(
            "SELECT COUNT(1) FROM offline_playback_events WHERE server_id = ?1 AND item_id = ?2",
            params![server_id, item_id],
            |r| r.get(0),
        )?;
        if remaining_for_item == 0 {
            // Compare monotonic event sequence when recorded (`last_seq > 0`) so same-second
            // newer progress is never clobbered; for legacy rows (`last_seq = 0`), require
            // strict `<` on epoch seconds so equal-second progress is conservatively preserved.
            tx.execute(
                "DELETE FROM local_playback_progress
                 WHERE server_id = ?1 AND item_id = ?2
                   AND (
                     (last_seq > 0 AND last_seq <= ?3)
                     OR (last_seq = 0 AND updated_at < ?4)
                   )",
                params![server_id, item_id, seq_i64, max_local_updated_at],
            )?;
        }
        tx.commit()?;
        Ok(true)
    }

    /// Delete an offline event only if its `seq` has not been updated concurrently while flushing.
    pub fn delete_offline_event_if_unchanged(
        &self,
        event_id: i64,
        expected_seq: u64,
    ) -> Result<bool, StoreError> {
        let conn = &self.conn;
        let seq_i64 = i64::try_from(expected_seq).unwrap_or(i64::MAX);
        let deleted = conn.execute(
            "DELETE FROM offline_playback_events WHERE id = ?1 AND seq = ?2",
            params![event_id, seq_i64],
        )?;
        Ok(deleted > 0)
    }

    pub fn is_offline_event_still_current(
        &self,
        expected_profile_id: &str,
        event_id: i64,
        expected_seq: u64,
    ) -> Result<bool, StoreError> {
        let active_pid = self.get_active_profile()?.id;
        if active_pid != expected_profile_id {
            return Ok(false);
        }
        let seq_i64 = i64::try_from(expected_seq).unwrap_or(i64::MAX);
        let exists = self
            .conn
            .query_row(
                "SELECT 1 FROM offline_playback_events WHERE id = ?1 AND seq = ?2",
                params![event_id, seq_i64],
                |_| Ok(()),
            )
            .optional()?
            .is_some();
        Ok(exists)
    }

    /// Remove stale offline events superseded by a newer online report of the SAME local session instance.
    pub fn prune_superseded_offline_events(
        &self,
        server_id: &str,
        item_id: &str,
        media_source_id: &str,
        client_session_id: &str,
        up_to_seq: u64,
    ) -> Result<usize, StoreError> {
        let conn = &self.conn;
        let seq_i64 = i64::try_from(up_to_seq).unwrap_or(i64::MAX);
        let deleted = conn.execute(
            "DELETE FROM offline_playback_events
             WHERE server_id = ?1 AND item_id = ?2 AND media_source_id = ?3
               AND client_session_id = ?4 AND seq <= ?5",
            params![
                server_id,
                item_id,
                media_source_id,
                client_session_id,
                seq_i64
            ],
        )?;
        Ok(deleted)
    }

    pub fn count_pending_playback_events(&self) -> Result<u32, StoreError> {
        let active_profile = self.get_active_profile()?;
        self.count_pending_playback_events_for_profile(&active_profile.id)
    }

    pub fn count_pending_playback_events_for_profile(
        &self,
        profile_id: &str,
    ) -> Result<u32, StoreError> {
        let conn = &self.conn;
        let count: i64 = conn.query_row(
            "SELECT COUNT(1) FROM offline_playback_events e
             INNER JOIN servers s ON s.id = e.server_id
             WHERE s.profile_id = ?1",
            params![profile_id],
            |r| r.get(0),
        )?;
        Ok(u32::try_from(count.max(0)).unwrap_or(u32::MAX))
    }

    pub fn get_setting(&self, key: &str) -> Result<Option<String>, StoreError> {
        let conn = &self.conn;
        let value = conn
            .query_row(
                "SELECT value FROM app_settings WHERE key = ?1 LIMIT 1",
                params![key],
                |r| r.get::<_, String>(0),
            )
            .optional()?;
        Ok(value)
    }

    pub fn set_setting(&self, key: &str, value: &str, updated_at: i64) -> Result<(), StoreError> {
        let conn = &self.conn;
        conn.execute(
            "INSERT INTO app_settings (key, value, updated_at)
             VALUES (?1, ?2, ?3)
             ON CONFLICT(key) DO UPDATE SET
               value = excluded.value,
               updated_at = excluded.updated_at",
            params![key, value, updated_at],
        )?;
        Ok(())
    }

    /// Read all profile-scoped settings plus a device-level setting under one consistent transaction.
    pub fn read_profile_settings_snapshot(
        &mut self,
        keys: &[&str],
        device_key: &str,
    ) -> Result<ProfileSettingsSnapshot, StoreError> {
        let conn = &mut self.conn;
        let tx = conn.transaction()?;
        let profile_id = resolve_active_profile_id_tx(&tx)?;
        let snapshot = read_profile_settings_tx(&tx, &profile_id, keys, device_key)?;
        tx.commit()?;
        Ok(snapshot)
    }

    pub fn get_profile_setting_for_profile(
        &self,
        profile_id: &str,
        key: &str,
    ) -> Result<Option<String>, StoreError> {
        let storage_key = scoped_profile_setting_key(profile_id, key);
        self.get_setting(&storage_key)
    }

    /// Atomically write profile-scoped settings (and optional device-level setting) within a single
    /// transaction after verifying `expected_profile_id` is still active.
    pub fn write_profile_settings_in_tx(
        &mut self,
        expected_profile_id: &str,
        entries: &[(&str, &str)],
        device_entry: Option<(&str, &str)>,
        now: i64,
    ) -> Result<(), StoreError> {
        let conn = &mut self.conn;
        let tx = conn.transaction()?;
        let active_profile_id = resolve_active_profile_id_tx(&tx)?;
        if active_profile_id != expected_profile_id {
            return Err(StoreError::InvalidOperation(
                "保存偏好期间成员空间已切换，已中止写入".to_string(),
            ));
        }
        write_profile_settings_tx(&tx, expected_profile_id, entries, now)?;
        if let Some((dev_key, dev_val)) = device_entry {
            tx.execute(
                "INSERT INTO app_settings (key, value, updated_at)
                 VALUES (?1, ?2, ?3)
                 ON CONFLICT(key) DO UPDATE SET
                   value = excluded.value,
                   updated_at = excluded.updated_at",
                params![dev_key, dev_val, now],
            )?;
        }
        tx.commit()?;
        Ok(())
    }

    /// Capture a single-transaction snapshot of the active profile, its preferences, all owned servers,
    /// and their route endpoints for pure-config export (zero cross-profile tearing).
    pub fn export_profile_transfer_snapshot(
        &mut self,
        pref_keys: &[&str],
        device_key: &str,
    ) -> Result<ProfileTransferExportSnapshot, StoreError> {
        self.export_profile_transfer_snapshot_internal(None, pref_keys, device_key)
    }

    /// Capture a single-transaction snapshot verifying `expected_profile_id` is STILL active (P1-04).
    pub fn export_profile_transfer_snapshot_for_profile(
        &mut self,
        expected_profile_id: &str,
        pref_keys: &[&str],
        device_key: &str,
    ) -> Result<ProfileTransferExportSnapshot, StoreError> {
        self.export_profile_transfer_snapshot_internal(
            Some(expected_profile_id),
            pref_keys,
            device_key,
        )
    }

    fn export_profile_transfer_snapshot_internal(
        &mut self,
        expected_profile_id: Option<&str>,
        pref_keys: &[&str],
        device_key: &str,
    ) -> Result<ProfileTransferExportSnapshot, StoreError> {
        let conn = &mut self.conn;
        let tx = conn.transaction()?;
        if let Some(expected_id) = expected_profile_id {
            let active_id = resolve_active_profile_id_tx(&tx)?;
            if active_id != expected_id {
                return Err(StoreError::InvalidOperation(
                    "导入配置解密期间成员空间已切换，已取消以防止跨成员写入".to_string(),
                ));
            }
        }
        let profile = tx
            .query_row(
                "SELECT id, name, is_active, created_at, updated_at
                 FROM local_profiles
                 ORDER BY is_active DESC, created_at ASC, id ASC
                 LIMIT 1",
                [],
                map_profile_row,
            )
            .optional()?
            .unwrap_or(UserProfileRecord {
                id: DEFAULT_PROFILE_ID.to_string(),
                name: DEFAULT_PROFILE_NAME.to_string(),
                is_active: true,
                created_at: 0,
                updated_at: 0,
            });
        let settings = read_profile_settings_tx(&tx, &profile.id, pref_keys, device_key)?;

        let servers: Vec<ServerRecord> = {
            let mut stmt = tx.prepare(
                "SELECT id, server_type, name, base_url, user_id, username, access_token, auth_extra, is_active, created_at, updated_at, proxy_url
                 FROM servers
                 WHERE profile_id = ?1
                 ORDER BY is_active DESC, updated_at DESC",
            )?;
            let rows = stmt.query_map(params![profile.id], map_server_row)?;
            let mut list = Vec::new();
            for row in rows {
                list.push(row?);
            }
            list
        };

        let mut servers_with_routes = Vec::with_capacity(servers.len());
        for srv in servers {
            let routes: Vec<ServerEndpointRecord> = {
                let mut ep_stmt = tx.prepare(
                    "SELECT id, server_id, label, base_url, last_latency_ms, updated_at
                     FROM server_endpoints
                     WHERE server_id = ?1
                     ORDER BY COALESCE(last_latency_ms, 999999) ASC, id ASC",
                )?;
                let ep_rows = ep_stmt.query_map(params![srv.id], |row| {
                    let latency: Option<i64> = row.get(4)?;
                    Ok(ServerEndpointRecord {
                        id: row.get(0)?,
                        server_id: row.get(1)?,
                        label: row.get(2)?,
                        base_url: row.get(3)?,
                        last_latency_ms: latency.and_then(|v| u64::try_from(v).ok()),
                        updated_at: row.get(5)?,
                    })
                })?;
                let mut list = Vec::new();
                for ep in ep_rows {
                    list.push(ep?);
                }
                list
            };
            servers_with_routes.push((srv, routes));
        }

        tx.commit()?;
        let mut decrypted_servers = Vec::with_capacity(servers_with_routes.len());
        for (srv, routes) in servers_with_routes {
            decrypted_servers.push((self.decrypt_server_record(srv)?, routes));
        }
        Ok(ProfileTransferExportSnapshot {
            profile,
            settings,
            servers: decrypted_servers,
        })
    }

    /// Atomically apply imported preferences, route merges, and non-destructive proxy fills within
    /// a single write transaction, verifying `expected_profile_id` is still active and preserving
    /// any existing `device_key` and any existing non-empty per-server `proxy_url`.
    #[allow(clippy::too_many_arguments)]
    pub fn import_profile_transfer_in_tx(
        &mut self,
        expected_profile_id: &str,
        pref_entries: &[(&str, &str)],
        device_key: &str,
        fallback_device_value: Option<&str>,
        endpoint_merges: &[EndpointMergeCandidate],
        proxy_merges: &[(String, String)],
        now: i64,
    ) -> Result<u32, StoreError> {
        let conn = &mut self.conn;
        let tx = conn.transaction()?;
        let active_profile_id = resolve_active_profile_id_tx(&tx)?;
        if active_profile_id != expected_profile_id {
            return Err(StoreError::InvalidOperation(
                "导入配置期间成员空间已切换，已回滚以防止跨成员污染".to_string(),
            ));
        }

        write_profile_settings_tx(&tx, expected_profile_id, pref_entries, now)?;

        if let Some(fallback_val) = fallback_device_value.filter(|s| !s.trim().is_empty()) {
            let existing_dev: Option<String> = tx
                .query_row(
                    "SELECT value FROM app_settings WHERE key = ?1 LIMIT 1",
                    params![device_key],
                    |r| r.get(0),
                )
                .optional()?;
            if existing_dev
                .as_deref()
                .map(str::trim)
                .unwrap_or("")
                .is_empty()
            {
                tx.execute(
                    "INSERT INTO app_settings (key, value, updated_at)
                     VALUES (?1, ?2, ?3)
                     ON CONFLICT(key) DO UPDATE SET
                       value = excluded.value,
                       updated_at = excluded.updated_at",
                    params![device_key, fallback_val, now],
                )?;
            }
        }

        let mut merged_count = 0u32;
        for cand in endpoint_merges {
            let owns_server: i64 = tx.query_row(
                "SELECT COUNT(1) FROM servers WHERE id = ?1 AND profile_id = ?2",
                params![cand.server_id, expected_profile_id],
                |r| r.get(0),
            )?;
            if owns_server == 0 {
                continue;
            }
            let exists_route: i64 = tx.query_row(
                "SELECT COUNT(1) FROM server_endpoints WHERE server_id = ?1 AND base_url = ?2",
                params![cand.server_id, cand.base_url],
                |r| r.get(0),
            )?;
            if exists_route == 0 {
                tx.execute(
                    "INSERT INTO server_endpoints (server_id, label, base_url, last_latency_ms, updated_at)
                     VALUES (?1, ?2, ?3, NULL, ?4)",
                    params![cand.server_id, cand.label, cand.base_url, now],
                )?;
                merged_count += 1;
            }
        }

        // Non-destructive proxy merge: fill proxy ONLY when the matched server currently has no
        // proxy configured; NEVER silently overwrite an existing user-configured proxy.
        for (server_id, proxy_url) in proxy_merges {
            tx.execute(
                "UPDATE servers SET proxy_url = ?3, updated_at = ?4
                 WHERE id = ?1 AND profile_id = ?2 AND TRIM(proxy_url) = ''",
                params![server_id, expected_profile_id, proxy_url, now],
            )?;
        }

        tx.commit()?;
        Ok(merged_count)
    }

    pub fn update_server_proxy_in_profile(
        &self,
        profile_id: &str,
        server_id: &str,
        proxy_url: Option<&str>,
        updated_at: i64,
    ) -> Result<ServerRecord, StoreError> {
        let stored = proxy_url.map(str::trim).unwrap_or("");
        let conn = &self.conn;
        let updated = conn.execute(
            "UPDATE servers SET proxy_url = ?3, updated_at = ?4
             WHERE id = ?1 AND profile_id = ?2",
            params![server_id, profile_id, stored, updated_at],
        )?;
        if updated == 0 {
            return Err(StoreError::NotFound(server_id.to_string()));
        }
        self.get_server_by_id_in_profile(profile_id, server_id)?
            .ok_or_else(|| StoreError::NotFound(server_id.to_string()))
    }

    pub fn update_server_base_url_in_profile(
        &self,
        profile_id: &str,
        server_id: &str,
        new_base_url: &str,
        updated_at: i64,
    ) -> Result<(), StoreError> {
        let conn = &self.conn;
        let updated = conn.execute(
            "UPDATE servers SET base_url = ?3, updated_at = ?4
             WHERE id = ?1 AND profile_id = ?2",
            params![server_id, profile_id, new_base_url, updated_at],
        )?;
        if updated == 0 {
            return Err(StoreError::NotFound(server_id.to_string()));
        }
        Ok(())
    }

    pub fn list_server_endpoints(
        &self,
        server_id: &str,
    ) -> Result<Vec<ServerEndpointRecord>, StoreError> {
        let conn = &self.conn;
        let mut stmt = conn.prepare(
            "SELECT id, server_id, label, base_url, last_latency_ms, updated_at
             FROM server_endpoints
             WHERE server_id = ?1
             ORDER BY COALESCE(last_latency_ms, 999999) ASC, id ASC",
        )?;
        let rows = stmt.query_map(params![server_id], |row| {
            let latency: Option<i64> = row.get(4)?;
            Ok(ServerEndpointRecord {
                id: row.get(0)?,
                server_id: row.get(1)?,
                label: row.get(2)?,
                base_url: row.get(3)?,
                last_latency_ms: latency.and_then(|v| u64::try_from(v).ok()),
                updated_at: row.get(5)?,
            })
        })?;
        let mut out = Vec::new();
        for row in rows {
            out.push(row?);
        }
        Ok(out)
    }

    pub fn upsert_server_endpoint(
        &self,
        server_id: &str,
        label: &str,
        base_url: &str,
        last_latency_ms: Option<u64>,
        updated_at: i64,
    ) -> Result<(), StoreError> {
        let conn = &self.conn;
        let lat_i64 = last_latency_ms.and_then(|v| i64::try_from(v).ok());
        conn.execute(
            "INSERT INTO server_endpoints (server_id, label, base_url, last_latency_ms, updated_at)
             VALUES (?1, ?2, ?3, ?4, ?5)
             ON CONFLICT(server_id, base_url) DO UPDATE SET
               label = excluded.label,
               last_latency_ms = COALESCE(excluded.last_latency_ms, server_endpoints.last_latency_ms),
               updated_at = excluded.updated_at",
            params![server_id, label, base_url, lat_i64, updated_at],
        )?;
        Ok(())
    }

    pub fn update_server_endpoint_latency_in_profile(
        &self,
        profile_id: &str,
        server_id: &str,
        base_url: &str,
        latency_ms: Option<u64>,
        updated_at: i64,
    ) -> Result<bool, StoreError> {
        let conn = &self.conn;
        let lat_i64 = latency_ms.and_then(|v| i64::try_from(v).ok());
        let updated = conn.execute(
            "UPDATE server_endpoints SET last_latency_ms = ?4, updated_at = ?5
             WHERE server_id = ?1 AND base_url = ?3
               AND EXISTS (SELECT 1 FROM servers WHERE id = ?1 AND profile_id = ?2)",
            params![server_id, profile_id, base_url, lat_i64, updated_at],
        )?;
        Ok(updated > 0)
    }

    pub fn remove_server_endpoint_for_server(
        &self,
        profile_id: &str,
        server_id: &str,
        endpoint_id: i64,
    ) -> Result<bool, StoreError> {
        let conn = &self.conn;
        let deleted = conn.execute(
            "DELETE FROM server_endpoints
             WHERE id = ?1 AND server_id = ?2
               AND EXISTS (SELECT 1 FROM servers WHERE id = ?2 AND profile_id = ?3)",
            params![endpoint_id, server_id, profile_id],
        )?;
        Ok(deleted > 0)
    }

    pub fn upsert_local_playback_progress(
        &self,
        record: &LocalPlaybackProgressRecord,
    ) -> Result<(), StoreError> {
        let conn = &self.conn;
        let pos_i64 = i64::try_from(record.position_ticks).unwrap_or(i64::MAX);
        let dur_i64 = record
            .duration_ticks
            .and_then(|v| i64::try_from(v).ok())
            .filter(|&v| v > 0);
        let completed_int = if record.completed { 1 } else { 0 };
        let seq_i64 = i64::try_from(record.last_seq).unwrap_or(i64::MAX);
        conn.execute(
            "INSERT INTO local_playback_progress (
                server_id, item_id, position_ticks, duration_ticks, completed, updated_at, last_seq
             ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)
             ON CONFLICT(server_id, item_id) DO UPDATE SET
               position_ticks = excluded.position_ticks,
               duration_ticks = COALESCE(excluded.duration_ticks, local_playback_progress.duration_ticks),
               completed = excluded.completed,
               updated_at = excluded.updated_at,
               last_seq = MAX(local_playback_progress.last_seq, excluded.last_seq)
             WHERE excluded.last_seq = 0 OR excluded.last_seq >= local_playback_progress.last_seq",
            params![
                record.server_id,
                record.item_id,
                pos_i64,
                dur_i64,
                completed_int,
                record.updated_at,
                seq_i64,
            ],
        )?;
        Ok(())
    }

    pub fn get_local_playback_progress(
        &self,
        server_id: &str,
        item_id: &str,
    ) -> Result<Option<LocalPlaybackProgressRecord>, StoreError> {
        let conn = &self.conn;
        let row = conn
            .query_row(
                "SELECT server_id, item_id, position_ticks, duration_ticks, completed, updated_at, last_seq
                 FROM local_playback_progress
                 WHERE server_id = ?1 AND item_id = ?2
                 LIMIT 1",
                params![server_id, item_id],
                map_local_progress_row,
            )
            .optional()?;
        Ok(row)
    }

    pub fn list_local_playback_progress(
        &self,
        server_id: &str,
    ) -> Result<Vec<LocalPlaybackProgressRecord>, StoreError> {
        let conn = &self.conn;
        let mut stmt = conn.prepare(
            "SELECT server_id, item_id, position_ticks, duration_ticks, completed, updated_at, last_seq
             FROM local_playback_progress
             WHERE server_id = ?1
             ORDER BY updated_at DESC",
        )?;
        let rows = stmt.query_map(params![server_id], map_local_progress_row)?;
        let mut out = Vec::new();
        for row in rows {
            out.push(row?);
        }
        Ok(out)
    }

    pub fn delete_local_playback_progress(
        &self,
        server_id: &str,
        item_id: &str,
    ) -> Result<(), StoreError> {
        let conn = &self.conn;
        conn.execute(
            "DELETE FROM local_playback_progress WHERE server_id = ?1 AND item_id = ?2",
            params![server_id, item_id],
        )?;
        Ok(())
    }

    /// Clear both short-lived local playback progress caches AND queued offline playback events
    /// for one or more items (e.g. a movie or a whole series + its episodes) after an explicit
    /// `set_item_played` mutation so stale local/offline progress can NEVER roll back watched state.
    pub fn clear_item_progress_and_offline_events(
        &mut self,
        server_id: &str,
        item_ids: &[String],
    ) -> Result<(), StoreError> {
        if item_ids.is_empty() {
            return Ok(());
        }
        let tx = self.conn.transaction()?;
        {
            let mut del_local = tx.prepare(
                "DELETE FROM local_playback_progress WHERE server_id = ?1 AND item_id = ?2",
            )?;
            let mut del_offline = tx.prepare(
                "DELETE FROM offline_playback_events WHERE server_id = ?1 AND item_id = ?2",
            )?;
            for item_id in item_ids {
                let clean = item_id.trim();
                if clean.is_empty() {
                    continue;
                }
                del_local.execute(params![server_id, clean])?;
                del_offline.execute(params![server_id, clean])?;
            }
        }
        tx.commit()?;
        Ok(())
    }

    pub fn has_other_local_or_offline_progress(
        &self,
        server_id: &str,
        exclude_item_id: &str,
    ) -> Result<bool, StoreError> {
        let has_local: i64 = self.conn.query_row(
            "SELECT EXISTS(SELECT 1 FROM local_playback_progress WHERE server_id = ?1 AND item_id != ?2)",
            params![server_id, exclude_item_id],
            |row| row.get(0),
        )?;
        if has_local != 0 {
            return Ok(true);
        }
        let has_offline: i64 = self.conn.query_row(
            "SELECT EXISTS(SELECT 1 FROM offline_playback_events WHERE server_id = ?1 AND item_id != ?2)",
            params![server_id, exclude_item_id],
            |row| row.get(0),
        )?;
        Ok(has_offline != 0)
    }

    pub fn list_pending_offline_item_ids(
        &self,
        server_id: &str,
    ) -> Result<Vec<String>, StoreError> {
        let conn = &self.conn;
        let mut stmt = conn
            .prepare("SELECT DISTINCT item_id FROM offline_playback_events WHERE server_id = ?1")?;
        let rows = stmt.query_map(params![server_id], |row| row.get::<_, String>(0))?;
        let mut out = Vec::new();
        for row in rows {
            out.push(row?);
        }
        Ok(out)
    }

    pub fn upsert_item_ratings(
        &mut self,
        server_id: &str,
        entries: &[(String, f32)],
        updated_at: i64,
    ) -> Result<(), StoreError> {
        let valid: Vec<(&str, f64)> = entries
            .iter()
            .filter_map(|(id, r)| {
                let trimmed = id.trim();
                if !trimmed.is_empty() && r.is_finite() && *r > 0.0 {
                    Some((trimmed, f64::from(*r)))
                } else {
                    None
                }
            })
            .collect();
        if valid.is_empty() {
            return Ok(());
        }
        let conn = &mut self.conn;
        let tx = conn.transaction()?;
        {
            let mut stmt = tx.prepare(
                "INSERT INTO item_rating_cache (server_id, item_id, rating, updated_at)
                 VALUES (?1, ?2, ?3, ?4)
                 ON CONFLICT(server_id, item_id) DO UPDATE SET
                   rating = excluded.rating,
                   updated_at = excluded.updated_at",
            )?;
            for (item_id, rating) in valid {
                stmt.execute(params![server_id, item_id, rating, updated_at])?;
            }
        }
        tx.commit()?;
        Ok(())
    }

    pub fn load_item_ratings_map(
        &self,
        server_id: &str,
        item_ids: &[String],
    ) -> Result<HashMap<String, f32>, StoreError> {
        if item_ids.is_empty() {
            return Ok(HashMap::new());
        }
        let conn = &self.conn;
        let mut stmt = conn.prepare(
            "SELECT rating FROM item_rating_cache
             WHERE server_id = ?1 AND item_id = ?2
             LIMIT 1",
        )?;
        let mut out = HashMap::new();
        for id in item_ids {
            if out.contains_key(id) {
                continue;
            }
            if let Some(val) = stmt
                .query_row(params![server_id, id], |row| row.get::<_, f64>(0))
                .optional()?
            {
                let rating = val as f32;
                if rating.is_finite() && rating > 0.0 {
                    out.insert(id.clone(), rating);
                }
            }
        }
        Ok(out)
    }

    pub fn get_playback_track_memory(
        &self,
        server_id: &str,
        scope_key: &str,
    ) -> Result<Option<PlaybackTrackMemoryRecord>, StoreError> {
        let conn = &self.conn;
        let row = conn
            .query_row(
                "SELECT server_id, scope_key,
                        media_source_id, media_source_name, media_source_badge,
                        audio_language, audio_label, audio_codec, audio_track_index,
                        subtitle_mode, subtitle_language, subtitle_label, subtitle_codec,
                        subtitle_track_index, subtitle_external_id, updated_at
                 FROM playback_track_memory
                 WHERE server_id = ?1 AND scope_key = ?2
                 LIMIT 1",
                params![server_id, scope_key],
                map_playback_track_memory_row,
            )
            .optional()?;
        Ok(row)
    }

    pub fn upsert_playback_track_memory(
        &mut self,
        server_id: &str,
        scope_key: &str,
        patch: &PlaybackTrackMemoryPatch,
        updated_at: i64,
    ) -> Result<PlaybackTrackMemoryRecord, StoreError> {
        let conn = &mut self.conn;
        let tx = conn.transaction()?;
        let existing = tx
            .query_row(
                "SELECT server_id, scope_key,
                        media_source_id, media_source_name, media_source_badge,
                        audio_language, audio_label, audio_codec, audio_track_index,
                        subtitle_mode, subtitle_language, subtitle_label, subtitle_codec,
                        subtitle_track_index, subtitle_external_id, updated_at
                 FROM playback_track_memory
                 WHERE server_id = ?1 AND scope_key = ?2
                 LIMIT 1",
                params![server_id, scope_key],
                map_playback_track_memory_row,
            )
            .optional()?;

        let mut merged = existing.unwrap_or_else(|| PlaybackTrackMemoryRecord {
            server_id: server_id.to_string(),
            scope_key: scope_key.to_string(),
            media_source_id: None,
            media_source_name: None,
            media_source_badge: None,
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
            updated_at,
        });

        if patch.update_media_source {
            let source_changed = merged.media_source_id != patch.media_source_id;
            merged.media_source_id = patch.media_source_id.clone();
            merged.media_source_name = patch.media_source_name.clone();
            merged.media_source_badge = patch.media_source_badge.clone();
            if patch.clear_track_indices_on_source_change && source_changed {
                if !patch.update_audio {
                    merged.audio_track_index = None;
                }
                if !patch.update_subtitle {
                    merged.subtitle_track_index = None;
                    merged.subtitle_external_id = None;
                }
            }
        }

        if patch.update_audio {
            if !patch.update_media_source && patch.media_source_id.is_some() {
                merged.media_source_id = patch.media_source_id.clone();
            }
            merged.audio_language = patch.audio_language.clone();
            merged.audio_label = patch.audio_label.clone();
            merged.audio_codec = patch.audio_codec.clone();
            merged.audio_track_index = patch.audio_track_index;
        }

        if patch.update_subtitle {
            if !patch.update_media_source && patch.media_source_id.is_some() {
                merged.media_source_id = patch.media_source_id.clone();
            }
            merged.subtitle_mode = patch.subtitle_mode.clone();
            merged.subtitle_language = patch.subtitle_language.clone();
            merged.subtitle_label = patch.subtitle_label.clone();
            merged.subtitle_codec = patch.subtitle_codec.clone();
            merged.subtitle_track_index = patch.subtitle_track_index;
            merged.subtitle_external_id = patch.subtitle_external_id.clone();
        }

        merged.updated_at = updated_at;

        let audio_idx_i64 = merged.audio_track_index.map(i64::from);
        let sub_idx_i64 = merged.subtitle_track_index.map(i64::from);

        tx.execute(
            "INSERT INTO playback_track_memory (
                server_id, scope_key,
                media_source_id, media_source_name, media_source_badge,
                audio_language, audio_label, audio_codec, audio_track_index,
                subtitle_mode, subtitle_language, subtitle_label, subtitle_codec,
                subtitle_track_index, subtitle_external_id, updated_at
             ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14, ?15, ?16)
             ON CONFLICT(server_id, scope_key) DO UPDATE SET
               media_source_id = excluded.media_source_id,
               media_source_name = excluded.media_source_name,
               media_source_badge = excluded.media_source_badge,
               audio_language = excluded.audio_language,
               audio_label = excluded.audio_label,
               audio_codec = excluded.audio_codec,
               audio_track_index = excluded.audio_track_index,
               subtitle_mode = excluded.subtitle_mode,
               subtitle_language = excluded.subtitle_language,
               subtitle_label = excluded.subtitle_label,
               subtitle_codec = excluded.subtitle_codec,
               subtitle_track_index = excluded.subtitle_track_index,
               subtitle_external_id = excluded.subtitle_external_id,
               updated_at = excluded.updated_at",
            params![
                merged.server_id,
                merged.scope_key,
                merged.media_source_id,
                merged.media_source_name,
                merged.media_source_badge,
                merged.audio_language,
                merged.audio_label,
                merged.audio_codec,
                audio_idx_i64,
                merged.subtitle_mode,
                merged.subtitle_language,
                merged.subtitle_label,
                merged.subtitle_codec,
                sub_idx_i64,
                merged.subtitle_external_id,
                merged.updated_at,
            ],
        )?;
        tx.commit()?;
        Ok(merged)
    }

    pub fn get_series_skip_preference(
        &self,
        server_id: &str,
        series_id: &str,
    ) -> Result<Option<SeriesSkipPreferenceRecord>, StoreError> {
        let conn = &self.conn;
        let row = conn
            .query_row(
                "SELECT server_id, series_id, intro_end_ms, outro_duration_ms, updated_at
                 FROM series_skip_preferences
                 WHERE server_id = ?1 AND series_id = ?2
                 LIMIT 1",
                params![server_id, series_id],
                |r| {
                    let intro: Option<i64> = r.get(2)?;
                    let outro: Option<i64> = r.get(3)?;
                    Ok(SeriesSkipPreferenceRecord {
                        server_id: r.get(0)?,
                        series_id: r.get(1)?,
                        intro_end_ms: intro.and_then(|v| u64::try_from(v).ok()).filter(|&v| v > 0),
                        outro_duration_ms: outro
                            .and_then(|v| u64::try_from(v).ok())
                            .filter(|&v| v > 0),
                        updated_at: r.get(4)?,
                    })
                },
            )
            .optional()?;
        Ok(row)
    }

    pub fn upsert_series_skip_preference_in_profile(
        &mut self,
        expected_profile_id: &str,
        record: &SeriesSkipPreferenceRecord,
    ) -> Result<(), StoreError> {
        let conn = &mut self.conn;
        let tx = conn.transaction()?;
        let active_profile_id = resolve_active_profile_id_tx(&tx)?;
        if active_profile_id != expected_profile_id {
            return Err(StoreError::InvalidOperation(
                "保存片头片尾跳过偏好期间成员空间已切换，已取消写入".to_string(),
            ));
        }
        let owns_server: i64 = tx.query_row(
            "SELECT COUNT(1) FROM servers WHERE id = ?1 AND profile_id = ?2",
            params![record.server_id, expected_profile_id],
            |r| r.get(0),
        )?;
        if owns_server == 0 {
            return Err(StoreError::NotFound(record.server_id.clone()));
        }
        if record.intro_end_ms.is_none() && record.outro_duration_ms.is_none() {
            tx.execute(
                "DELETE FROM series_skip_preferences WHERE server_id = ?1 AND series_id = ?2",
                params![record.server_id, record.series_id],
            )?;
        } else {
            let intro_i64 = record
                .intro_end_ms
                .and_then(|v| i64::try_from(v).ok())
                .filter(|&v| v > 0);
            let outro_i64 = record
                .outro_duration_ms
                .and_then(|v| i64::try_from(v).ok())
                .filter(|&v| v > 0);
            tx.execute(
                "INSERT INTO series_skip_preferences (
                    server_id, series_id, intro_end_ms, outro_duration_ms, updated_at
                 ) VALUES (?1, ?2, ?3, ?4, ?5)
                 ON CONFLICT(server_id, series_id) DO UPDATE SET
                   intro_end_ms = excluded.intro_end_ms,
                   outro_duration_ms = excluded.outro_duration_ms,
                   updated_at = excluded.updated_at",
                params![
                    record.server_id,
                    record.series_id,
                    intro_i64,
                    outro_i64,
                    record.updated_at,
                ],
            )?;
        }
        tx.commit()?;
        Ok(())
    }

    pub fn insert_playback_failure_sample(
        &mut self,
        sample: &PlaybackFailureSampleRecord,
        max_retained: usize,
    ) -> Result<i64, StoreError> {
        let conn = &mut self.conn;
        let tx = conn.transaction()?;
        let sdk_i64 = i64::from(sample.android_sdk);
        let relay_int = if sample.used_local_relay { 1 } else { 0 };
        let libass_int = if sample.ass_libass_enabled { 1 } else { 0 };
        let afr_int = if sample.auto_frame_rate_enabled { 1 } else { 0 };
        tx.execute(
            "INSERT INTO playback_failure_samples (
                failure_category, error_code, video_codec, audio_codec, container, hdr_format,
                device_abi, memory_tier, android_sdk, used_local_relay, ass_libass_enabled,
                auto_frame_rate_enabled, recorded_at
             ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13)",
            params![
                sample.failure_category,
                sample.error_code,
                sample.video_codec,
                sample.audio_codec,
                sample.container,
                sample.hdr_format,
                sample.device_abi,
                sample.memory_tier,
                sdk_i64,
                relay_int,
                libass_int,
                afr_int,
                sample.recorded_at,
            ],
        )?;
        let row_id = tx.last_insert_rowid();
        let retain = i64::try_from(max_retained.max(1)).unwrap_or(500);
        tx.execute(
            "DELETE FROM playback_failure_samples
             WHERE id NOT IN (
                 SELECT id FROM playback_failure_samples
                 ORDER BY recorded_at DESC, id DESC
                 LIMIT ?1
             )",
            params![retain],
        )?;
        tx.commit()?;
        Ok(row_id)
    }

    pub fn get_playback_diagnostics_snapshot(
        &self,
        recent_limit: usize,
    ) -> Result<PlaybackDiagnosticsSnapshot, StoreError> {
        let conn = &self.conn;
        let total: i64 =
            conn.query_row("SELECT COUNT(1) FROM playback_failure_samples", [], |row| {
                row.get(0)
            })?;
        let mut cat_stmt = conn.prepare(
            "SELECT failure_category, COUNT(1) AS cnt
             FROM playback_failure_samples
             GROUP BY failure_category
             ORDER BY cnt DESC, failure_category ASC",
        )?;
        let cat_rows = cat_stmt.query_map([], |row| {
            let cnt: i64 = row.get(1)?;
            Ok(PlaybackFailureCategoryCount {
                category: row.get(0)?,
                count: u32::try_from(cnt).unwrap_or(0),
            })
        })?;
        let mut category_counts = Vec::new();
        for row in cat_rows {
            category_counts.push(row?);
        }

        let limit_i64 = i64::try_from(recent_limit.clamp(1, 50)).unwrap_or(12);
        let mut recent_stmt = conn.prepare(
            "SELECT id, failure_category, error_code, video_codec, audio_codec, container,
                    hdr_format, device_abi, memory_tier, android_sdk, used_local_relay,
                    ass_libass_enabled, auto_frame_rate_enabled, recorded_at
             FROM playback_failure_samples
             ORDER BY recorded_at DESC, id DESC
             LIMIT ?1",
        )?;
        let recent_rows = recent_stmt.query_map(params![limit_i64], |row| {
            let sdk: i64 = row.get(9)?;
            let relay: i64 = row.get(10)?;
            let libass: i64 = row.get(11)?;
            let afr: i64 = row.get(12)?;
            Ok(PlaybackFailureSampleRecord {
                id: row.get(0)?,
                failure_category: row.get(1)?,
                error_code: row.get(2)?,
                video_codec: row.get(3)?,
                audio_codec: row.get(4)?,
                container: row.get(5)?,
                hdr_format: row.get(6)?,
                device_abi: row.get(7)?,
                memory_tier: row.get(8)?,
                android_sdk: u32::try_from(sdk).unwrap_or(0),
                used_local_relay: relay != 0,
                ass_libass_enabled: libass != 0,
                auto_frame_rate_enabled: afr != 0,
                recorded_at: row.get(13)?,
            })
        })?;
        let mut recent_samples = Vec::new();
        for row in recent_rows {
            recent_samples.push(row?);
        }

        Ok(PlaybackDiagnosticsSnapshot {
            total_samples: u32::try_from(total).unwrap_or(0),
            category_counts,
            recent_samples,
        })
    }

    pub fn clear_playback_failure_samples(&mut self) -> Result<u32, StoreError> {
        let deleted = self
            .conn
            .execute("DELETE FROM playback_failure_samples", [])?;
        Ok(u32::try_from(deleted).unwrap_or(u32::MAX))
    }
}

/// Thread-safe handle to the WAL single-writer SQLite DB actor.
///
/// Async callers (such as `emby-core` UniFFI methods running on Tokio) SHOULD use [`EmbyStore::run`]
/// so SQLite disk I/O never blocks Tokio worker threads. Synchronous methods forward onto the same
/// single-writer actor thread for initialization and unit tests.
pub struct EmbyStore {
    actor: DbActor<StoreInner>,
    credentials_reset_on_open: bool,
}

impl EmbyStore {
    pub fn open(db_path: &Path) -> Result<Self, StoreError> {
        Self::open_with_key(db_path, None)
    }

    pub fn open_with_key(db_path: &Path, key_hex: Option<&str>) -> Result<Self, StoreError> {
        Self::open_with_key_options(db_path, key_hex, false, false)
    }

    pub fn open_with_key_recovery(
        db_path: &Path,
        key_hex: Option<&str>,
        allow_rotation_recovery: bool,
    ) -> Result<Self, StoreError> {
        Self::open_with_key_options(db_path, key_hex, allow_rotation_recovery, false)
    }

    pub fn open_with_key_options(
        db_path: &Path,
        key_hex: Option<&str>,
        allow_rotation_recovery: bool,
        expect_sealed: bool,
    ) -> Result<Self, StoreError> {
        let cipher = CredentialCipher::from_optional_hex(key_hex)?;
        let path_owned = db_path.to_path_buf();
        if let Some(parent) = path_owned.parent() {
            std::fs::create_dir_all(parent).ok();
        }
        let reset_flag = Arc::new(AtomicBool::new(false));
        let reset_flag_worker = Arc::clone(&reset_flag);
        let actor = DbActor::spawn("frama-db-actor", move || {
            let conn = Connection::open(&path_owned)?;
            let (inner, reset) =
                StoreInner::open_internal(conn, cipher, allow_rotation_recovery, expect_sealed)?;
            reset_flag_worker.store(reset, Ordering::Release);
            Ok(inner)
        })?;
        Ok(Self {
            actor,
            credentials_reset_on_open: reset_flag.load(Ordering::Acquire),
        })
    }

    pub fn open_in_memory() -> Result<Self, StoreError> {
        Self::open_in_memory_with_key(None)
    }

    pub fn open_in_memory_with_key(key_hex: Option<&str>) -> Result<Self, StoreError> {
        Self::open_in_memory_with_key_recovery(key_hex, false)
    }

    pub fn open_in_memory_with_key_recovery(
        key_hex: Option<&str>,
        allow_rotation_recovery: bool,
    ) -> Result<Self, StoreError> {
        let cipher = CredentialCipher::from_optional_hex(key_hex)?;
        let reset_flag = Arc::new(AtomicBool::new(false));
        let reset_flag_worker = Arc::clone(&reset_flag);
        let actor = DbActor::spawn("frama-db-mem-actor", move || {
            let conn = Connection::open_in_memory()?;
            let (inner, reset) =
                StoreInner::open_internal(conn, cipher, allow_rotation_recovery, false)?;
            reset_flag_worker.store(reset, Ordering::Release);
            Ok(inner)
        })?;
        Ok(Self {
            actor,
            credentials_reset_on_open: reset_flag.load(Ordering::Acquire),
        })
    }

    /// Returns `true` when the database was opened after a keystore key loss/rotation and
    /// unreadable encrypted credentials were wiped cleanly while preserving server bookmarks.
    pub fn credentials_reset_on_open(&self) -> bool {
        self.credentials_reset_on_open
    }

    /// Non-blocking async entry point for Tokio tasks (dispatches onto the single-writer actor).
    pub async fn run<F, R>(&self, f: F) -> Result<R, StoreError>
    where
        F: FnOnce(&mut StoreInner) -> Result<R, StoreError> + Send + 'static,
        R: Send + 'static,
    {
        self.actor.run(f).await
    }

    /// Synchronous entry point for startup initialization and unit tests.
    pub fn exec_sync<F, R>(&self, f: F) -> Result<R, StoreError>
    where
        F: FnOnce(&mut StoreInner) -> Result<R, StoreError> + Send + 'static,
        R: Send + 'static,
    {
        self.actor.exec_sync(f)
    }

    pub fn list_profiles(&self) -> Result<Vec<UserProfileRecord>, StoreError> {
        self.exec_sync(|db| db.list_profiles())
    }

    pub fn get_active_profile(&self) -> Result<UserProfileRecord, StoreError> {
        self.exec_sync(|db| db.get_active_profile())
    }

    pub fn create_profile(
        &self,
        id: &str,
        name: &str,
        now: i64,
    ) -> Result<UserProfileRecord, StoreError> {
        let id = id.to_string();
        let name = name.to_string();
        self.exec_sync(move |db| db.create_profile(&id, &name, now))
    }

    pub fn switch_active_profile(
        &self,
        profile_id: &str,
        now: i64,
    ) -> Result<UserProfileRecord, StoreError> {
        let profile_id = profile_id.to_string();
        self.exec_sync(move |db| db.switch_active_profile(&profile_id, now))
    }

    pub fn delete_profile(&self, profile_id: &str, now: i64) -> Result<(), StoreError> {
        let profile_id = profile_id.to_string();
        self.exec_sync(move |db| db.delete_profile(&profile_id, now))
    }

    pub fn upsert_server_and_activate(&self, record: &ServerRecord) -> Result<(), StoreError> {
        let record = record.clone();
        self.exec_sync(move |db| db.upsert_server_and_activate(&record))
    }

    pub fn upsert_server_and_activate_in_profile(
        &self,
        expected_profile_id: &str,
        record: &ServerRecord,
        initial_endpoint_label: Option<&str>,
        now: i64,
    ) -> Result<(), StoreError> {
        let expected_profile_id = expected_profile_id.to_string();
        let record = record.clone();
        let label = initial_endpoint_label.map(str::to_string);
        self.exec_sync(move |db| {
            db.upsert_server_and_activate_in_profile(
                &expected_profile_id,
                &record,
                label.as_deref(),
                now,
            )
        })
    }

    pub fn list_servers(&self) -> Result<Vec<ServerRecord>, StoreError> {
        self.exec_sync(|db| db.list_servers())
    }

    pub fn list_server_summaries(&self) -> Result<Vec<ServerRecord>, StoreError> {
        self.exec_sync(|db| db.list_server_summaries())
    }

    pub fn get_active_server(&self) -> Result<Option<ServerRecord>, StoreError> {
        self.exec_sync(|db| db.get_active_server())
    }

    pub fn get_active_server_with_profile(
        &self,
    ) -> Result<Option<(String, ServerRecord)>, StoreError> {
        self.exec_sync(|db| db.get_active_server_with_profile())
    }

    pub fn get_server_by_id(&self, server_id: &str) -> Result<Option<ServerRecord>, StoreError> {
        let server_id = server_id.to_string();
        self.exec_sync(move |db| db.get_server_by_id(&server_id))
    }

    pub fn get_server_by_id_in_profile(
        &self,
        profile_id: &str,
        server_id: &str,
    ) -> Result<Option<ServerRecord>, StoreError> {
        let profile_id = profile_id.to_string();
        let server_id = server_id.to_string();
        self.exec_sync(move |db| db.get_server_by_id_in_profile(&profile_id, &server_id))
    }

    pub fn switch_active_server(&self, server_id: &str) -> Result<(), StoreError> {
        let server_id = server_id.to_string();
        self.exec_sync(move |db| db.switch_active_server(&server_id))
    }

    pub fn remove_server(&self, server_id: &str) -> Result<(), StoreError> {
        let server_id = server_id.to_string();
        self.exec_sync(move |db| db.remove_server(&server_id))
    }

    pub fn max_offline_event_seq(&self) -> Result<u64, StoreError> {
        self.exec_sync(|db| db.max_offline_event_seq())
    }

    pub fn max_playback_seq(&self) -> Result<u64, StoreError> {
        self.exec_sync(|db| db.max_playback_seq())
    }

    pub fn enqueue_offline_playback_event(
        &self,
        event: &OfflinePlaybackEventRecord,
    ) -> Result<(), StoreError> {
        let event = event.clone();
        self.exec_sync(move |db| db.enqueue_offline_playback_event(&event))
    }

    pub fn list_pending_playback_events(
        &self,
        limit: usize,
    ) -> Result<Vec<OfflinePlaybackEventRecord>, StoreError> {
        self.exec_sync(move |db| db.list_pending_playback_events(limit))
    }

    pub fn list_pending_playback_events_for_profile(
        &self,
        profile_id: &str,
        limit: usize,
    ) -> Result<Vec<OfflinePlaybackEventRecord>, StoreError> {
        let profile_id = profile_id.to_string();
        self.exec_sync(move |db| db.list_pending_playback_events_for_profile(&profile_id, limit))
    }

    pub fn drop_stale_offline_event_and_maybe_clear_local(
        &self,
        event_id: i64,
        expected_seq: u64,
        server_id: &str,
        item_id: &str,
        max_local_updated_at: i64,
    ) -> Result<bool, StoreError> {
        let server_id = server_id.to_string();
        let item_id = item_id.to_string();
        self.exec_sync(move |db| {
            db.drop_stale_offline_event_and_maybe_clear_local(
                event_id,
                expected_seq,
                &server_id,
                &item_id,
                max_local_updated_at,
            )
        })
    }

    pub fn delete_offline_event_if_unchanged(
        &self,
        event_id: i64,
        expected_seq: u64,
    ) -> Result<bool, StoreError> {
        self.exec_sync(move |db| db.delete_offline_event_if_unchanged(event_id, expected_seq))
    }

    pub fn prune_superseded_offline_events(
        &self,
        server_id: &str,
        item_id: &str,
        media_source_id: &str,
        client_session_id: &str,
        up_to_seq: u64,
    ) -> Result<usize, StoreError> {
        let server_id = server_id.to_string();
        let item_id = item_id.to_string();
        let media_source_id = media_source_id.to_string();
        let client_session_id = client_session_id.to_string();
        self.exec_sync(move |db| {
            db.prune_superseded_offline_events(
                &server_id,
                &item_id,
                &media_source_id,
                &client_session_id,
                up_to_seq,
            )
        })
    }

    pub fn count_pending_playback_events(&self) -> Result<u32, StoreError> {
        self.exec_sync(|db| db.count_pending_playback_events())
    }

    pub fn count_pending_playback_events_for_profile(
        &self,
        profile_id: &str,
    ) -> Result<u32, StoreError> {
        let profile_id = profile_id.to_string();
        self.exec_sync(move |db| db.count_pending_playback_events_for_profile(&profile_id))
    }

    pub fn get_setting(&self, key: &str) -> Result<Option<String>, StoreError> {
        let key = key.to_string();
        self.exec_sync(move |db| db.get_setting(&key))
    }

    pub fn set_setting(&self, key: &str, value: &str, updated_at: i64) -> Result<(), StoreError> {
        let key = key.to_string();
        let value = value.to_string();
        self.exec_sync(move |db| db.set_setting(&key, &value, updated_at))
    }

    pub fn read_profile_settings_snapshot(
        &self,
        keys: &[&str],
        device_key: &str,
    ) -> Result<ProfileSettingsSnapshot, StoreError> {
        let keys_owned: Vec<String> = keys.iter().map(|s| (*s).to_string()).collect();
        let device_key = device_key.to_string();
        self.exec_sync(move |db| {
            let refs: Vec<&str> = keys_owned.iter().map(String::as_str).collect();
            db.read_profile_settings_snapshot(&refs, &device_key)
        })
    }

    pub fn get_profile_setting_for_profile(
        &self,
        profile_id: &str,
        key: &str,
    ) -> Result<Option<String>, StoreError> {
        let profile_id = profile_id.to_string();
        let key = key.to_string();
        self.exec_sync(move |db| db.get_profile_setting_for_profile(&profile_id, &key))
    }

    pub fn write_profile_settings_in_tx(
        &self,
        expected_profile_id: &str,
        entries: &[(&str, &str)],
        device_entry: Option<(&str, &str)>,
        now: i64,
    ) -> Result<(), StoreError> {
        let expected_profile_id = expected_profile_id.to_string();
        let entries_owned: Vec<(String, String)> = entries
            .iter()
            .map(|(k, v)| ((*k).to_string(), (*v).to_string()))
            .collect();
        let dev_owned = device_entry.map(|(k, v)| (k.to_string(), v.to_string()));
        self.exec_sync(move |db| {
            let refs: Vec<(&str, &str)> = entries_owned
                .iter()
                .map(|(k, v)| (k.as_str(), v.as_str()))
                .collect();
            let dev_ref = dev_owned.as_ref().map(|(k, v)| (k.as_str(), v.as_str()));
            db.write_profile_settings_in_tx(&expected_profile_id, &refs, dev_ref, now)
        })
    }

    pub fn export_profile_transfer_snapshot(
        &self,
        pref_keys: &[&str],
        device_key: &str,
    ) -> Result<ProfileTransferExportSnapshot, StoreError> {
        let keys_owned: Vec<String> = pref_keys.iter().map(|s| (*s).to_string()).collect();
        let device_key = device_key.to_string();
        self.exec_sync(move |db| {
            let refs: Vec<&str> = keys_owned.iter().map(String::as_str).collect();
            db.export_profile_transfer_snapshot(&refs, &device_key)
        })
    }

    pub fn export_profile_transfer_snapshot_for_profile(
        &self,
        expected_profile_id: &str,
        pref_keys: &[&str],
        device_key: &str,
    ) -> Result<ProfileTransferExportSnapshot, StoreError> {
        let expected_profile_id = expected_profile_id.to_string();
        let keys_owned: Vec<String> = pref_keys.iter().map(|s| (*s).to_string()).collect();
        let device_key = device_key.to_string();
        self.exec_sync(move |db| {
            let refs: Vec<&str> = keys_owned.iter().map(String::as_str).collect();
            db.export_profile_transfer_snapshot_for_profile(
                &expected_profile_id,
                &refs,
                &device_key,
            )
        })
    }

    #[allow(clippy::too_many_arguments)]
    pub fn import_profile_transfer_in_tx(
        &self,
        expected_profile_id: &str,
        pref_entries: &[(&str, &str)],
        device_key: &str,
        fallback_device_value: Option<&str>,
        endpoint_merges: &[EndpointMergeCandidate],
        proxy_merges: &[(String, String)],
        now: i64,
    ) -> Result<u32, StoreError> {
        let expected_profile_id = expected_profile_id.to_string();
        let entries_owned: Vec<(String, String)> = pref_entries
            .iter()
            .map(|(k, v)| ((*k).to_string(), (*v).to_string()))
            .collect();
        let device_key = device_key.to_string();
        let fallback_owned = fallback_device_value.map(str::to_string);
        let merges_owned = endpoint_merges.to_vec();
        let proxies_owned = proxy_merges.to_vec();
        self.exec_sync(move |db| {
            let refs: Vec<(&str, &str)> = entries_owned
                .iter()
                .map(|(k, v)| (k.as_str(), v.as_str()))
                .collect();
            db.import_profile_transfer_in_tx(
                &expected_profile_id,
                &refs,
                &device_key,
                fallback_owned.as_deref(),
                &merges_owned,
                &proxies_owned,
                now,
            )
        })
    }

    pub fn update_server_proxy_in_profile(
        &self,
        profile_id: &str,
        server_id: &str,
        proxy_url: Option<&str>,
        updated_at: i64,
    ) -> Result<ServerRecord, StoreError> {
        let profile_id = profile_id.to_string();
        let server_id = server_id.to_string();
        let proxy_owned = proxy_url.map(str::to_string);
        self.exec_sync(move |db| {
            db.update_server_proxy_in_profile(
                &profile_id,
                &server_id,
                proxy_owned.as_deref(),
                updated_at,
            )
        })
    }

    pub fn update_server_base_url_in_profile(
        &self,
        profile_id: &str,
        server_id: &str,
        new_base_url: &str,
        updated_at: i64,
    ) -> Result<(), StoreError> {
        let profile_id = profile_id.to_string();
        let server_id = server_id.to_string();
        let new_base_url = new_base_url.to_string();
        self.exec_sync(move |db| {
            db.update_server_base_url_in_profile(&profile_id, &server_id, &new_base_url, updated_at)
        })
    }

    pub fn list_server_endpoints(
        &self,
        server_id: &str,
    ) -> Result<Vec<ServerEndpointRecord>, StoreError> {
        let server_id = server_id.to_string();
        self.exec_sync(move |db| db.list_server_endpoints(&server_id))
    }

    pub fn upsert_server_endpoint(
        &self,
        server_id: &str,
        label: &str,
        base_url: &str,
        last_latency_ms: Option<u64>,
        updated_at: i64,
    ) -> Result<(), StoreError> {
        let server_id = server_id.to_string();
        let label = label.to_string();
        let base_url = base_url.to_string();
        self.exec_sync(move |db| {
            db.upsert_server_endpoint(&server_id, &label, &base_url, last_latency_ms, updated_at)
        })
    }

    pub fn update_server_endpoint_latency_in_profile(
        &self,
        profile_id: &str,
        server_id: &str,
        base_url: &str,
        latency_ms: Option<u64>,
        updated_at: i64,
    ) -> Result<bool, StoreError> {
        let profile_id = profile_id.to_string();
        let server_id = server_id.to_string();
        let base_url = base_url.to_string();
        self.exec_sync(move |db| {
            db.update_server_endpoint_latency_in_profile(
                &profile_id,
                &server_id,
                &base_url,
                latency_ms,
                updated_at,
            )
        })
    }

    pub fn remove_server_endpoint_for_server(
        &self,
        profile_id: &str,
        server_id: &str,
        endpoint_id: i64,
    ) -> Result<bool, StoreError> {
        let profile_id = profile_id.to_string();
        let server_id = server_id.to_string();
        self.exec_sync(move |db| {
            db.remove_server_endpoint_for_server(&profile_id, &server_id, endpoint_id)
        })
    }

    pub fn upsert_local_playback_progress(
        &self,
        record: &LocalPlaybackProgressRecord,
    ) -> Result<(), StoreError> {
        let record = record.clone();
        self.exec_sync(move |db| db.upsert_local_playback_progress(&record))
    }

    pub fn get_local_playback_progress(
        &self,
        server_id: &str,
        item_id: &str,
    ) -> Result<Option<LocalPlaybackProgressRecord>, StoreError> {
        let server_id = server_id.to_string();
        let item_id = item_id.to_string();
        self.exec_sync(move |db| db.get_local_playback_progress(&server_id, &item_id))
    }

    pub fn list_local_playback_progress(
        &self,
        server_id: &str,
    ) -> Result<Vec<LocalPlaybackProgressRecord>, StoreError> {
        let server_id = server_id.to_string();
        self.exec_sync(move |db| db.list_local_playback_progress(&server_id))
    }

    pub fn delete_local_playback_progress(
        &self,
        server_id: &str,
        item_id: &str,
    ) -> Result<(), StoreError> {
        let server_id = server_id.to_string();
        let item_id = item_id.to_string();
        self.exec_sync(move |db| db.delete_local_playback_progress(&server_id, &item_id))
    }

    pub fn clear_item_progress_and_offline_events(
        &self,
        server_id: &str,
        item_ids: &[String],
    ) -> Result<(), StoreError> {
        let server_id = server_id.to_string();
        let item_ids = item_ids.to_vec();
        self.exec_sync(move |db| db.clear_item_progress_and_offline_events(&server_id, &item_ids))
    }

    pub fn has_other_local_or_offline_progress(
        &self,
        server_id: &str,
        exclude_item_id: &str,
    ) -> Result<bool, StoreError> {
        let server_id = server_id.to_string();
        let exclude_item_id = exclude_item_id.to_string();
        self.exec_sync(move |db| {
            db.has_other_local_or_offline_progress(&server_id, &exclude_item_id)
        })
    }

    pub fn list_pending_offline_item_ids(
        &self,
        server_id: &str,
    ) -> Result<Vec<String>, StoreError> {
        let server_id = server_id.to_string();
        self.exec_sync(move |db| db.list_pending_offline_item_ids(&server_id))
    }

    pub fn upsert_item_ratings(
        &self,
        server_id: &str,
        entries: &[(String, f32)],
        updated_at: i64,
    ) -> Result<(), StoreError> {
        let server_id = server_id.to_string();
        let entries = entries.to_vec();
        self.exec_sync(move |db| db.upsert_item_ratings(&server_id, &entries, updated_at))
    }

    pub fn load_item_ratings_map(
        &self,
        server_id: &str,
        item_ids: &[String],
    ) -> Result<HashMap<String, f32>, StoreError> {
        let server_id = server_id.to_string();
        let item_ids = item_ids.to_vec();
        self.exec_sync(move |db| db.load_item_ratings_map(&server_id, &item_ids))
    }

    pub fn get_playback_track_memory(
        &self,
        server_id: &str,
        scope_key: &str,
    ) -> Result<Option<PlaybackTrackMemoryRecord>, StoreError> {
        let server_id = server_id.to_string();
        let scope_key = scope_key.to_string();
        self.exec_sync(move |db| db.get_playback_track_memory(&server_id, &scope_key))
    }

    pub fn upsert_playback_track_memory(
        &self,
        server_id: &str,
        scope_key: &str,
        patch: &PlaybackTrackMemoryPatch,
        updated_at: i64,
    ) -> Result<PlaybackTrackMemoryRecord, StoreError> {
        let server_id = server_id.to_string();
        let scope_key = scope_key.to_string();
        let patch = patch.clone();
        self.exec_sync(move |db| {
            db.upsert_playback_track_memory(&server_id, &scope_key, &patch, updated_at)
        })
    }

    pub fn get_series_skip_preference(
        &self,
        server_id: &str,
        series_id: &str,
    ) -> Result<Option<SeriesSkipPreferenceRecord>, StoreError> {
        let server_id = server_id.to_string();
        let series_id = series_id.to_string();
        self.exec_sync(move |db| db.get_series_skip_preference(&server_id, &series_id))
    }

    pub fn upsert_series_skip_preference_in_profile(
        &self,
        expected_profile_id: &str,
        record: &SeriesSkipPreferenceRecord,
    ) -> Result<(), StoreError> {
        let expected_profile_id = expected_profile_id.to_string();
        let record = record.clone();
        self.exec_sync(move |db| {
            db.upsert_series_skip_preference_in_profile(&expected_profile_id, &record)
        })
    }

    pub fn insert_playback_failure_sample(
        &self,
        sample: &PlaybackFailureSampleRecord,
        max_retained: usize,
    ) -> Result<i64, StoreError> {
        let sample = sample.clone();
        self.exec_sync(move |db| db.insert_playback_failure_sample(&sample, max_retained))
    }

    pub fn get_playback_diagnostics_snapshot(
        &self,
        recent_limit: usize,
    ) -> Result<PlaybackDiagnosticsSnapshot, StoreError> {
        self.exec_sync(move |db| db.get_playback_diagnostics_snapshot(recent_limit))
    }

    pub fn clear_playback_failure_samples(&self) -> Result<u32, StoreError> {
        self.exec_sync(|db| db.clear_playback_failure_samples())
    }
}

fn map_playback_track_memory_row(
    row: &rusqlite::Row<'_>,
) -> rusqlite::Result<PlaybackTrackMemoryRecord> {
    let audio_idx: Option<i64> = row.get(8)?;
    let sub_idx: Option<i64> = row.get(13)?;
    Ok(PlaybackTrackMemoryRecord {
        server_id: row.get(0)?,
        scope_key: row.get(1)?,
        media_source_id: row.get(2)?,
        media_source_name: row.get(3)?,
        media_source_badge: row.get(4)?,
        audio_language: row.get(5)?,
        audio_label: row.get(6)?,
        audio_codec: row.get(7)?,
        audio_track_index: audio_idx.and_then(|v| u32::try_from(v).ok()),
        subtitle_mode: row.get(9)?,
        subtitle_language: row.get(10)?,
        subtitle_label: row.get(11)?,
        subtitle_codec: row.get(12)?,
        subtitle_track_index: sub_idx.and_then(|v| u32::try_from(v).ok()),
        subtitle_external_id: row.get(14)?,
        updated_at: row.get(15)?,
    })
}

fn map_local_progress_row(
    row: &rusqlite::Row<'_>,
) -> rusqlite::Result<LocalPlaybackProgressRecord> {
    let pos_i64: i64 = row.get(2)?;
    let dur_i64: Option<i64> = row.get(3)?;
    let completed_int: i64 = row.get(4)?;
    let seq_i64: i64 = row.get(6)?;
    Ok(LocalPlaybackProgressRecord {
        server_id: row.get(0)?,
        item_id: row.get(1)?,
        position_ticks: pos_i64.max(0) as u64,
        duration_ticks: dur_i64
            .and_then(|v| u64::try_from(v).ok())
            .filter(|&v| v > 0),
        completed: completed_int != 0,
        updated_at: row.get(5)?,
        last_seq: seq_i64.max(0) as u64,
    })
}

fn scoped_profile_setting_key(profile_id: &str, raw_key: &str) -> String {
    if profile_id == DEFAULT_PROFILE_ID {
        raw_key.to_string()
    } else {
        format!("profile:{profile_id}:{raw_key}")
    }
}

fn read_profile_settings_tx(
    tx: &rusqlite::Transaction<'_>,
    profile_id: &str,
    keys: &[&str],
    device_key: &str,
) -> Result<ProfileSettingsSnapshot, StoreError> {
    let mut values = HashMap::with_capacity(keys.len());
    for &key in keys {
        let storage_key = scoped_profile_setting_key(profile_id, key);
        if let Some(val) = tx
            .query_row(
                "SELECT value FROM app_settings WHERE key = ?1 LIMIT 1",
                params![storage_key],
                |r| r.get::<_, String>(0),
            )
            .optional()?
        {
            values.insert(key.to_string(), val);
        }
    }
    let device_value = tx
        .query_row(
            "SELECT value FROM app_settings WHERE key = ?1 LIMIT 1",
            params![device_key],
            |r| r.get::<_, String>(0),
        )
        .optional()?;
    Ok(ProfileSettingsSnapshot {
        profile_id: profile_id.to_string(),
        values,
        device_value,
    })
}

fn write_profile_settings_tx(
    tx: &rusqlite::Transaction<'_>,
    profile_id: &str,
    entries: &[(&str, &str)],
    now: i64,
) -> Result<(), StoreError> {
    for &(key, value) in entries {
        let storage_key = scoped_profile_setting_key(profile_id, key);
        tx.execute(
            "INSERT INTO app_settings (key, value, updated_at)
             VALUES (?1, ?2, ?3)
             ON CONFLICT(key) DO UPDATE SET
               value = excluded.value,
               updated_at = excluded.updated_at",
            params![storage_key, value, now],
        )?;
    }
    Ok(())
}

fn escape_like_literal(raw: &str) -> String {
    let mut escaped = String::with_capacity(raw.len());
    for ch in raw.chars() {
        match ch {
            '\\' | '%' | '_' => {
                escaped.push('\\');
                escaped.push(ch);
            }
            _ => escaped.push(ch),
        }
    }
    escaped
}

fn resolve_active_profile_id_conn(conn: &Connection) -> Result<String, StoreError> {
    let found: Option<String> = conn
        .query_row(
            "SELECT id FROM local_profiles WHERE is_active = 1 LIMIT 1",
            [],
            |r| r.get(0),
        )
        .optional()?;
    Ok(found.unwrap_or_else(|| DEFAULT_PROFILE_ID.to_string()))
}

fn resolve_active_profile_id_tx(tx: &rusqlite::Transaction<'_>) -> Result<String, StoreError> {
    let found: Option<String> = tx
        .query_row(
            "SELECT id FROM local_profiles WHERE is_active = 1 LIMIT 1",
            [],
            |r| r.get(0),
        )
        .optional()?;
    Ok(found.unwrap_or_else(|| DEFAULT_PROFILE_ID.to_string()))
}

fn map_profile_row(row: &rusqlite::Row<'_>) -> rusqlite::Result<UserProfileRecord> {
    let active_int: i64 = row.get(2)?;
    Ok(UserProfileRecord {
        id: row.get(0)?,
        name: row.get(1)?,
        is_active: active_int != 0,
        created_at: row.get(3)?,
        updated_at: row.get(4)?,
    })
}

fn map_server_row(row: &rusqlite::Row<'_>) -> rusqlite::Result<ServerRecord> {
    let active_int: i64 = row.get(8)?;
    let raw_proxy: String = row.get(11)?;
    let clean_proxy = raw_proxy.trim();
    Ok(ServerRecord {
        id: row.get(0)?,
        server_type: row.get(1)?,
        name: row.get(2)?,
        base_url: row.get(3)?,
        user_id: row.get(4)?,
        username: row.get(5)?,
        access_token: row.get(6)?,
        auth_extra: row.get(7)?,
        proxy_url: if clean_proxy.is_empty() {
            None
        } else {
            Some(clean_proxy.to_string())
        },
        is_active: active_int != 0,
        created_at: row.get(9)?,
        updated_at: row.get(10)?,
    })
}

fn map_offline_event_row(row: &rusqlite::Row<'_>) -> rusqlite::Result<OfflinePlaybackEventRecord> {
    let pos_i64: i64 = row.get(7)?;
    let paused_int: i64 = row.get(8)?;
    let seq_i64: i64 = row.get(9)?;
    Ok(OfflinePlaybackEventRecord {
        id: row.get(0)?,
        server_id: row.get(1)?,
        item_id: row.get(2)?,
        media_source_id: row.get(3)?,
        play_session_id: row.get(4)?,
        client_session_id: row.get(5)?,
        event_kind: row.get(6)?,
        position_ticks: pos_i64.max(0) as u64,
        is_paused: paused_int != 0,
        seq: seq_i64.max(0) as u64,
        recorded_at: row.get(10)?,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn mk_server(id: &str, name: &str, ts: i64) -> ServerRecord {
        ServerRecord {
            id: id.into(),
            server_type: "emby".into(),
            name: name.into(),
            base_url: format!("https://{id}.example.com/"),
            user_id: "u1".into(),
            username: "tester".into(),
            access_token: "tok-test".into(),
            auth_extra: String::new(),
            proxy_url: None,
            is_active: true,
            created_at: ts,
            updated_at: ts,
        }
    }

    fn mk_event(
        server_id: &str,
        item_id: &str,
        source_id: &str,
        session_id: &str,
        kind: &str,
        pos_ticks: u64,
        seq: u64,
    ) -> OfflinePlaybackEventRecord {
        OfflinePlaybackEventRecord {
            id: 0,
            server_id: server_id.into(),
            item_id: item_id.into(),
            media_source_id: source_id.into(),
            play_session_id: session_id.into(),
            client_session_id: session_id.into(),
            event_kind: kind.into(),
            position_ticks: pos_ticks,
            is_paused: kind == "stopped",
            seq,
            recorded_at: 1_700_000_000 + seq as i64,
        }
    }

    #[test]
    fn upsert_switch_and_remove_promotes_fallback_active() {
        let store = EmbyStore::open_in_memory().unwrap();
        store
            .upsert_server_and_activate(&mk_server("s1", "Server One", 100))
            .unwrap();
        store
            .upsert_server_and_activate(&mk_server("s2", "Server Two", 200))
            .unwrap();

        let active = store.get_active_server().unwrap().unwrap();
        assert_eq!(active.id, "s2");
        assert_eq!(store.list_servers().unwrap().len(), 2);

        store.switch_active_server("s1").unwrap();
        assert_eq!(store.get_active_server().unwrap().unwrap().id, "s1");

        store.remove_server("s1").unwrap();
        let fallback = store.get_active_server().unwrap().unwrap();
        assert_eq!(fallback.id, "s2");
    }

    #[test]
    fn migration_is_idempotent_on_reopen_and_upgrades_from_v1() {
        let dir = std::env::temp_dir().join(format!("frama-store-v1v2-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let db_path = dir.join("frama.db");

        // Seed a V1 database directly to prove V1 -> V2 migration preserves existing rows.
        {
            let conn = Connection::open(&db_path).unwrap();
            conn.execute_batch(
                "CREATE TABLE servers (
                    id TEXT PRIMARY KEY, name TEXT NOT NULL, base_url TEXT NOT NULL,
                    user_id TEXT NOT NULL, username TEXT NOT NULL, access_token TEXT NOT NULL,
                    is_active INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL
                 );
                 CREATE TABLE offline_playback_events (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, server_id TEXT NOT NULL,
                    item_id TEXT NOT NULL, play_session_id TEXT NOT NULL,
                    event_kind TEXT NOT NULL, position_ticks INTEGER NOT NULL,
                    is_paused INTEGER NOT NULL DEFAULT 0, recorded_at INTEGER NOT NULL
                 );
                 INSERT INTO servers VALUES ('s1','Persisted','https://s1.test/','u1','t','tok',1,1,1);
                 INSERT INTO offline_playback_events VALUES (7,'s1','m1','ps1','stopped',50000,1,100);
                 PRAGMA user_version = 1;",
            )
            .unwrap();
        }

        {
            let store = EmbyStore::open(&db_path).unwrap();
            let servers = store.list_servers().unwrap();
            assert_eq!(servers.len(), 1);
            assert_eq!(servers[0].name, "Persisted");
            assert_eq!(servers[0].server_type, "emby");
            assert_eq!(servers[0].auth_extra, "");
            let events = store.list_pending_playback_events(10).unwrap();
            assert_eq!(events.len(), 1);
            assert_eq!(events[0].position_ticks, 50_000);
            assert_eq!(store.max_offline_event_seq().unwrap(), 7);
            assert_eq!(store.count_pending_playback_events().unwrap(), 1);
            store
                .set_setting("default_buffer_preset", "high_bitrate", 12345)
                .unwrap();
            assert_eq!(
                store
                    .get_setting("default_buffer_preset")
                    .unwrap()
                    .as_deref(),
                Some("high_bitrate")
            );
            store
                .upsert_server_endpoint("s1", "备用反代", "https://alt.s1.test/", Some(42), 12345)
                .unwrap();
            let eps = store.list_server_endpoints("s1").unwrap();
            assert_eq!(eps.len(), 1);
            assert_eq!(eps[0].last_latency_ms, Some(42));
            store
                .upsert_local_playback_progress(&LocalPlaybackProgressRecord {
                    server_id: "s1".into(),
                    item_id: "m1".into(),
                    position_ticks: 4_200_000_000,
                    duration_ticks: Some(12_000_000_000),
                    completed: false,
                    updated_at: 12345,
                    last_seq: 9,
                })
                .unwrap();
            let lp = store
                .get_local_playback_progress("s1", "m1")
                .unwrap()
                .unwrap();
            assert_eq!(lp.position_ticks, 4_200_000_000);
            assert_eq!(lp.duration_ticks, Some(12_000_000_000));
            store
                .upsert_item_ratings("s1", &[("m1".into(), 8.7), ("bad".into(), 0.0)], 12345)
                .unwrap();
            let cached = store
                .load_item_ratings_map("s1", &["m1".into(), "bad".into()])
                .unwrap();
            assert_eq!(cached.len(), 1);
            assert!((cached["m1"] - 8.7).abs() < 0.01);
            store
                .upsert_playback_track_memory(
                    "s1",
                    "item:m1",
                    &PlaybackTrackMemoryPatch {
                        update_media_source: true,
                        media_source_id: Some("src-4k".into()),
                        media_source_name: Some("4K HDR10".into()),
                        media_source_badge: Some("4K · HDR10".into()),
                        update_audio: true,
                        audio_language: Some("jpn".into()),
                        audio_label: Some("日语 · JPN · EAC3 · 6CH".into()),
                        audio_codec: Some("eac3".into()),
                        audio_track_index: Some(1),
                        ..Default::default()
                    },
                    12345,
                )
                .unwrap();
            // Partial subtitle update must preserve media source and audio memory.
            store
                .upsert_playback_track_memory(
                    "s1",
                    "item:m1",
                    &PlaybackTrackMemoryPatch {
                        update_subtitle: true,
                        subtitle_mode: Some("off".into()),
                        ..Default::default()
                    },
                    12346,
                )
                .unwrap();
        }
        // Reopening must remain idempotent and preserve V3/V4/V5/V7/V8 data.
        {
            let store = EmbyStore::open(&db_path).unwrap();
            assert_eq!(store.list_pending_playback_events(10).unwrap().len(), 1);
            assert_eq!(
                store
                    .get_setting("default_buffer_preset")
                    .unwrap()
                    .as_deref(),
                Some("high_bitrate")
            );
            assert_eq!(store.list_server_endpoints("s1").unwrap().len(), 1);
            let lp = store
                .get_local_playback_progress("s1", "m1")
                .unwrap()
                .unwrap();
            assert_eq!(lp.position_ticks, 4_200_000_000);
            let cached = store.load_item_ratings_map("s1", &["m1".into()]).unwrap();
            assert!((cached["m1"] - 8.7).abs() < 0.01);
            let mem = store
                .get_playback_track_memory("s1", "item:m1")
                .unwrap()
                .unwrap();
            assert_eq!(mem.media_source_id.as_deref(), Some("src-4k"));
            assert_eq!(mem.audio_language.as_deref(), Some("jpn"));
            assert_eq!(mem.audio_track_index, Some(1));
            assert_eq!(mem.subtitle_mode.as_deref(), Some("off"));
            // Switching media source clears stale per-file track indices while keeping language/label & subtitle off.
            let switched = store
                .upsert_playback_track_memory(
                    "s1",
                    "item:m1",
                    &PlaybackTrackMemoryPatch {
                        update_media_source: true,
                        media_source_id: Some("src-1080p".into()),
                        media_source_name: Some("1080P SDR".into()),
                        media_source_badge: Some("1080P".into()),
                        clear_track_indices_on_source_change: true,
                        ..Default::default()
                    },
                    12350,
                )
                .unwrap();
            assert_eq!(switched.media_source_id.as_deref(), Some("src-1080p"));
            assert_eq!(switched.audio_language.as_deref(), Some("jpn"));
            assert_eq!(switched.audio_track_index, None);
            assert_eq!(switched.subtitle_mode.as_deref(), Some("off"));
            store.delete_local_playback_progress("s1", "m1").unwrap();
            assert!(store
                .get_local_playback_progress("s1", "m1")
                .unwrap()
                .is_none());
        }
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn offline_queue_coalesces_by_seq_preserves_distinct_stopped_and_deletes_conditionally() {
        let store = EmbyStore::open_in_memory().unwrap();
        store
            .upsert_server_and_activate(&mk_server("s1", "S1", 1))
            .unwrap();

        // Newer progress updates older progress; late older seq must NOT regress position.
        store
            .enqueue_offline_playback_event(&mk_event(
                "s1", "m1", "src-a", "ps-1", "progress", 100, 10,
            ))
            .unwrap();
        store
            .enqueue_offline_playback_event(&mk_event(
                "s1", "m1", "src-a", "ps-1", "progress", 250, 12,
            ))
            .unwrap();
        store
            .enqueue_offline_playback_event(&mk_event(
                "s1", "m1", "src-a", "ps-1", "progress", 50, 11,
            ))
            .unwrap();

        let pending = store.list_pending_playback_events(10).unwrap();
        assert_eq!(pending.len(), 1);
        assert_eq!(pending[0].position_ticks, 250);
        assert_eq!(pending[0].seq, 12);

        // Conditional delete fails if a newer seq arrived while flushing.
        let id = pending[0].id;
        store
            .enqueue_offline_playback_event(&mk_event(
                "s1", "m1", "src-a", "ps-1", "progress", 300, 15,
            ))
            .unwrap();
        assert!(!store.delete_offline_event_if_unchanged(id, 12).unwrap());
        assert_eq!(store.list_pending_playback_events(10).unwrap()[0].seq, 15);

        // Stopped on ps-1 supersedes ps-1 progress, while a new session ps-2 after switching sources stays separate.
        store
            .enqueue_offline_playback_event(&mk_event(
                "s1", "m1", "src-a", "ps-1", "stopped", 310, 16,
            ))
            .unwrap();
        store
            .enqueue_offline_playback_event(&mk_event(
                "s1", "m1", "src-b", "ps-2", "progress", 320, 17,
            ))
            .unwrap();

        let both = store.list_pending_playback_events(10).unwrap();
        assert_eq!(both.len(), 2);
        assert_eq!(both[0].play_session_id, "ps-1");
        assert_eq!(both[0].event_kind, "stopped");
        assert_eq!(both[1].play_session_id, "ps-2");
        assert_eq!(both[1].event_kind, "progress");

        // Late progress for already-stopped ps-1 is ignored.
        store
            .enqueue_offline_playback_event(&mk_event(
                "s1", "m1", "src-a", "ps-1", "progress", 200, 14,
            ))
            .unwrap();
        assert_eq!(store.list_pending_playback_events(10).unwrap().len(), 2);

        // Online report supersedes older offline progress on ps-2 without touching ps-1 stopped.
        let pruned = store
            .prune_superseded_offline_events("s1", "m1", "src-b", "ps-2", 18)
            .unwrap();
        assert_eq!(pruned, 1);
        let remaining = store.list_pending_playback_events(10).unwrap();
        assert_eq!(remaining.len(), 1);
        assert_eq!(remaining[0].play_session_id, "ps-1");
    }

    #[test]
    fn v9_profiles_isolate_servers_and_cascade_delete_cleanly() {
        let store = EmbyStore::open_in_memory().unwrap();
        let initial_profiles = store.list_profiles().unwrap();
        assert_eq!(initial_profiles.len(), 1);
        assert_eq!(initial_profiles[0].id, DEFAULT_PROFILE_ID);
        assert!(initial_profiles[0].is_active);
        // Cannot delete the last remaining profile.
        assert!(store.delete_profile(DEFAULT_PROFILE_ID, 100).is_err());

        // Add server under default profile.
        store
            .upsert_server_and_activate(&mk_server("s-def", "Default Emby", 10))
            .unwrap();
        store
            .enqueue_offline_playback_event(&mk_event(
                "s-def", "m1", "src-1", "ps-1", "stopped", 100, 1,
            ))
            .unwrap();
        assert_eq!(store.list_servers().unwrap().len(), 1);
        assert_eq!(store.count_pending_playback_events().unwrap(), 1);

        // Create and switch to kids profile: servers and pending count are strictly isolated.
        let kids = store.create_profile("kids", "儿童空间", 20).unwrap();
        assert!(!kids.is_active);
        let active_kids = store.switch_active_profile("kids", 21).unwrap();
        assert!(active_kids.is_active);
        assert!(store.list_servers().unwrap().is_empty());
        assert!(store.get_active_server().unwrap().is_none());
        assert_eq!(store.count_pending_playback_events().unwrap(), 0);
        // Switching to a server belonging to another profile must fail.
        assert!(store.switch_active_server("s-def").is_err());

        store
            .upsert_server_and_activate(&mk_server("p:kids:s-kids", "Kids Emby", 30))
            .unwrap();
        store
            .set_setting("profile:kids:default_buffer_preset", "fast_start", 30)
            .unwrap();
        assert_eq!(store.list_servers().unwrap().len(), 1);

        // Deleting active kids profile cascades its server & profile-scoped settings and activates default.
        store.delete_profile("kids", 40).unwrap();
        assert_eq!(store.get_active_profile().unwrap().id, DEFAULT_PROFILE_ID);
        assert_eq!(store.list_servers().unwrap().len(), 1);
        assert_eq!(store.list_servers().unwrap()[0].id, "s-def");
        assert!(store.get_server_by_id("p:kids:s-kids").unwrap().is_none());
        assert!(store
            .get_setting("profile:kids:default_buffer_preset")
            .unwrap()
            .is_none());

        // P2-1: Deleting default profile clears legacy unprefixed preference keys while keeping device update_source_url,
        // and LIKE wildcard characters in a profile_id never delete sibling profiles' settings.
        store
            .set_setting("default_buffer_preset", "high_bitrate", 50)
            .unwrap();
        store
            .set_setting("update_source_url", "https://mirror.example.com/", 50)
            .unwrap();
        store.create_profile("wild_%", "通配测试", 51).unwrap();
        store
            .set_setting("profile:wild_%:default_buffer_preset", "fast_start", 51)
            .unwrap();
        store
            .set_setting("profile:wildAB:default_buffer_preset", "high_bitrate", 51)
            .unwrap();
        store.delete_profile("wild_%", 52).unwrap();
        assert!(store
            .get_setting("profile:wild_%:default_buffer_preset")
            .unwrap()
            .is_none());
        assert_eq!(
            store
                .get_setting("profile:wildAB:default_buffer_preset")
                .unwrap()
                .as_deref(),
            Some("high_bitrate")
        );

        store.create_profile("adult", "成人空间", 53).unwrap();
        store.delete_profile(DEFAULT_PROFILE_ID, 54).unwrap();
        assert!(store
            .get_setting("default_buffer_preset")
            .unwrap()
            .is_none());
        assert_eq!(
            store.get_setting("update_source_url").unwrap().as_deref(),
            Some("https://mirror.example.com/")
        );
    }

    #[test]
    fn drop_stale_offline_event_preserves_same_second_newer_local_progress() {
        let store = EmbyStore::open_in_memory().unwrap();
        store
            .upsert_server_and_activate(&mk_server("s1", "S1", 1))
            .unwrap();
        // Same-second regression (P1-02): stale offline event seq=10 and newer local progress seq=11
        // share the EXACT same epoch second (1_700_000_100).
        store
            .enqueue_offline_playback_event(&OfflinePlaybackEventRecord {
                id: 0,
                server_id: "s1".into(),
                item_id: "m1".into(),
                media_source_id: "src-1".into(),
                play_session_id: "ps-old".into(),
                client_session_id: "sess-old".into(),
                event_kind: "stopped".into(),
                position_ticks: 6_000_000_000, // 10 min
                is_paused: true,
                seq: 10,
                recorded_at: 1_700_000_100,
            })
            .unwrap();
        store
            .upsert_local_playback_progress(&LocalPlaybackProgressRecord {
                server_id: "s1".into(),
                item_id: "m1".into(),
                position_ticks: 18_000_000_000,
                duration_ticks: Some(36_000_000_000),
                completed: false,
                updated_at: 1_700_000_100, // identical second!
                last_seq: 11,
            })
            .unwrap();
        let pending = store.list_pending_playback_events(10).unwrap();
        assert_eq!(pending.len(), 1);
        let dropped = store
            .drop_stale_offline_event_and_maybe_clear_local(
                pending[0].id,
                pending[0].seq,
                "s1",
                "m1",
                pending[0].recorded_at,
            )
            .unwrap();
        assert!(dropped);
        assert!(store.list_pending_playback_events(10).unwrap().is_empty());
        let local = store
            .get_local_playback_progress("s1", "m1")
            .unwrap()
            .unwrap();
        assert_eq!(local.position_ticks, 18_000_000_000);
        assert_eq!(local.last_seq, 11);

        // Legacy row (last_seq = 0) with equal second is also conservatively preserved.
        store
            .enqueue_offline_playback_event(&OfflinePlaybackEventRecord {
                id: 0,
                server_id: "s1".into(),
                item_id: "m-legacy".into(),
                media_source_id: "src-1".into(),
                play_session_id: "ps-leg".into(),
                client_session_id: "sess-leg".into(),
                event_kind: "stopped".into(),
                position_ticks: 3_000_000_000,
                is_paused: true,
                seq: 12,
                recorded_at: 1_700_000_200,
            })
            .unwrap();
        store
            .upsert_local_playback_progress(&LocalPlaybackProgressRecord {
                server_id: "s1".into(),
                item_id: "m-legacy".into(),
                position_ticks: 9_000_000_000,
                duration_ticks: None,
                completed: false,
                updated_at: 1_700_000_200, // identical second, last_seq=0
                last_seq: 0,
            })
            .unwrap();
        let legacy_ev = store.list_pending_playback_events(10).unwrap();
        assert!(store
            .drop_stale_offline_event_and_maybe_clear_local(
                legacy_ev[0].id,
                legacy_ev[0].seq,
                "s1",
                "m-legacy",
                legacy_ev[0].recorded_at,
            )
            .unwrap());
        assert!(store
            .get_local_playback_progress("s1", "m-legacy")
            .unwrap()
            .is_some());
    }

    #[test]
    fn login_upsert_rejects_profile_swap_and_cross_profile_reparenting() {
        let store = EmbyStore::open_in_memory().unwrap();
        store
            .upsert_server_and_activate_in_profile(
                DEFAULT_PROFILE_ID,
                &mk_server("srv-shared-id", "Default Server", 10),
                Some("主线路"),
                10,
            )
            .unwrap();
        store.create_profile("kids", "儿童空间", 20).unwrap();
        store.switch_active_profile("kids", 21).unwrap();

        // P0-01a: Login captured for `default` completes after user switched to `kids` -> MUST reject.
        let swap_err = store.upsert_server_and_activate_in_profile(
            DEFAULT_PROFILE_ID,
            &mk_server("srv-from-default", "Default Late Login", 22),
            Some("主线路"),
            22,
        );
        assert!(swap_err.is_err());
        assert!(store.list_servers().unwrap().is_empty());

        // P0-01b: Attempting to upsert under `kids` using an existing `default` server ID -> MUST reject, never reparent.
        let reparent_err = store.upsert_server_and_activate_in_profile(
            "kids",
            &mk_server("srv-shared-id", "Hijack Attempt", 23),
            Some("主线路"),
            23,
        );
        assert!(reparent_err.is_err());
        assert!(store
            .get_server_by_id_in_profile(DEFAULT_PROFILE_ID, "srv-shared-id")
            .unwrap()
            .is_some());
        assert!(store
            .get_server_by_id_in_profile("kids", "srv-shared-id")
            .unwrap()
            .is_none());
    }

    #[test]
    fn offline_queue_isolates_reused_play_session_id_by_client_session_id() {
        let store = EmbyStore::open_in_memory().unwrap();
        store
            .upsert_server_and_activate(&mk_server("s1", "S1", 1))
            .unwrap();

        // P1-01: Two distinct local sessions (`sess-1`, `sess-2`) share the EXACT SAME remote `play_session_id`.
        // New session `sess-2` queues offline progress (seq=10), then old session `sess-1` receives a late
        // higher-seq STOPPED (seq=12). Old `sess-1` MUST NOT delete or overwrite `sess-2`'s queued progress!
        store
            .enqueue_offline_playback_event(&OfflinePlaybackEventRecord {
                id: 0,
                server_id: "s1".into(),
                item_id: "m1".into(),
                media_source_id: "src-1".into(),
                play_session_id: "ps-reused".into(),
                client_session_id: "frama-sess-2".into(),
                event_kind: "progress".into(),
                position_ticks: 5_000_000_000,
                is_paused: false,
                seq: 10,
                recorded_at: 1_700_000_010,
            })
            .unwrap();
        store
            .enqueue_offline_playback_event(&OfflinePlaybackEventRecord {
                id: 0,
                server_id: "s1".into(),
                item_id: "m1".into(),
                media_source_id: "src-1".into(),
                play_session_id: "ps-reused".into(),
                client_session_id: "frama-sess-1".into(),
                event_kind: "stopped".into(),
                position_ticks: 1_000_000_000,
                is_paused: true,
                seq: 12,
                recorded_at: 1_700_000_012,
            })
            .unwrap();

        let pending = store.list_pending_playback_events(10).unwrap();
        assert_eq!(
            pending.len(),
            2,
            "Both local sessions must coexist independently in SQLite"
        );
        assert!(pending
            .iter()
            .any(|e| e.client_session_id == "frama-sess-2" && e.event_kind == "progress"));
        assert!(pending
            .iter()
            .any(|e| e.client_session_id == "frama-sess-1" && e.event_kind == "stopped"));

        // Online prune for `frama-sess-1` MUST NOT prune `frama-sess-2` even with higher seq.
        let pruned_1 = store
            .prune_superseded_offline_events("s1", "m1", "src-1", "frama-sess-1", 20)
            .unwrap();
        assert_eq!(pruned_1, 1);
        let remaining = store.list_pending_playback_events(10).unwrap();
        assert_eq!(remaining.len(), 1);
        assert_eq!(remaining[0].client_session_id, "frama-sess-2");
        assert_eq!(remaining[0].position_ticks, 5_000_000_000);
    }

    #[test]
    fn v12_series_skip_preferences_isolate_profiles_and_clear_when_reset() {
        let store = EmbyStore::open_in_memory().unwrap();
        store
            .upsert_server_and_activate(&mk_server("s1", "S1", 1))
            .unwrap();
        store
            .upsert_series_skip_preference_in_profile(
                DEFAULT_PROFILE_ID,
                &SeriesSkipPreferenceRecord {
                    server_id: "s1".into(),
                    series_id: "series-9".into(),
                    intro_end_ms: Some(95_000),
                    outro_duration_ms: Some(120_000),
                    updated_at: 100,
                },
            )
            .unwrap();
        let loaded = store
            .get_series_skip_preference("s1", "series-9")
            .unwrap()
            .unwrap();
        assert_eq!(loaded.intro_end_ms, Some(95_000));
        assert_eq!(loaded.outro_duration_ms, Some(120_000));

        // Switching to another profile must reject writing to default's server.
        store.create_profile("kids", "儿童空间", 110).unwrap();
        store.switch_active_profile("kids", 111).unwrap();
        assert!(store
            .upsert_series_skip_preference_in_profile(
                "kids",
                &SeriesSkipPreferenceRecord {
                    server_id: "s1".into(),
                    series_id: "series-9".into(),
                    intro_end_ms: Some(60_000),
                    outro_duration_ms: None,
                    updated_at: 112,
                },
            )
            .is_err());

        // Resetting both fields to None deletes the row cleanly.
        store
            .switch_active_profile(DEFAULT_PROFILE_ID, 120)
            .unwrap();
        store
            .upsert_series_skip_preference_in_profile(
                DEFAULT_PROFILE_ID,
                &SeriesSkipPreferenceRecord {
                    server_id: "s1".into(),
                    series_id: "series-9".into(),
                    intro_end_ms: None,
                    outro_duration_ms: None,
                    updated_at: 121,
                },
            )
            .unwrap();
        assert!(store
            .get_series_skip_preference("s1", "series-9")
            .unwrap()
            .is_none());
    }

    #[test]
    fn encrypted_credentials_never_persist_plaintext_and_reject_tamper_or_row_swap() {
        let tmp = std::env::temp_dir().join(format!(
            "frama_store_enc_test_{}_{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        std::fs::create_dir_all(&tmp).unwrap();
        let db_path = tmp.join("enc.sqlite3");
        let key_hex = "1111111111111111111111111111111122222222222222222222222222222222";

        {
            let store = EmbyStore::open_with_key(&db_path, Some(key_hex)).unwrap();
            assert!(!store.credentials_reset_on_open());
            let mut s1 = mk_server("srv-a", "Emby A", 10);
            s1.access_token = "SECRET_TOKEN_ALPHA_12345".into();
            s1.auth_extra = r#"{"secret":"FNOS_EXTRA_999"}"#.into();
            let mut s2 = mk_server("srv-b", "Emby B", 20);
            s2.access_token = "SECRET_TOKEN_BETA_67890".into();
            s2.auth_extra = String::new();
            store.upsert_server_and_activate(&s1).unwrap();
            store.upsert_server_and_activate(&s2).unwrap();

            let loaded_a = store.get_server_by_id("srv-a").unwrap().unwrap();
            assert_eq!(loaded_a.access_token, "SECRET_TOKEN_ALPHA_12345");
            assert_eq!(loaded_a.auth_extra, r#"{"secret":"FNOS_EXTRA_999"}"#);
            let loaded_b = store.get_server_by_id("srv-b").unwrap().unwrap();
            assert_eq!(loaded_b.access_token, "SECRET_TOKEN_BETA_67890");
            assert_eq!(loaded_b.auth_extra, "");
        }

        // Inspect raw SQLite file directly: zero plaintext credentials on disk.
        let raw_conn = Connection::open(&db_path).unwrap();
        let (raw_tok_a, raw_extra_a): (String, String) = raw_conn
            .query_row(
                "SELECT access_token, auth_extra FROM servers WHERE id = 'srv-a'",
                [],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .unwrap();
        assert!(raw_tok_a.starts_with("enc:v1:"));
        assert!(raw_extra_a.starts_with("enc:v1:"));
        assert!(!raw_tok_a.contains("SECRET_TOKEN_ALPHA_12345"));
        assert!(!raw_extra_a.contains("FNOS_EXTRA_999"));

        let (raw_tok_b, raw_extra_b): (String, String) = raw_conn
            .query_row(
                "SELECT access_token, auth_extra FROM servers WHERE id = 'srv-b'",
                [],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .unwrap();
        assert!(raw_tok_b.starts_with("enc:v1:"));
        assert_eq!(raw_extra_b, "");

        // Opening encrypted DB without a key MUST fail closed at open() (P1-01).
        assert!(matches!(
            EmbyStore::open(&db_path),
            Err(StoreError::CredentialDecryptionFailed)
        ));

        // Cross-row ciphertext swap (copy srv-a's ciphertext into srv-b) MUST fail AAD check.
        raw_conn
            .execute(
                "UPDATE servers SET access_token = ?1 WHERE id = 'srv-b'",
                params![raw_tok_a],
            )
            .unwrap();
        drop(raw_conn);

        {
            let store = EmbyStore::open_with_key(&db_path, Some(key_hex)).unwrap();
            assert!(!store.credentials_reset_on_open());
            assert_eq!(
                store
                    .get_server_by_id("srv-a")
                    .unwrap()
                    .unwrap()
                    .access_token,
                "SECRET_TOKEN_ALPHA_12345"
            );
            assert!(matches!(
                store.get_server_by_id("srv-b"),
                Err(StoreError::CredentialDecryptionFailed)
            ));
        }

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn legacy_plaintext_db_upgrades_in_place_and_survives_profile_deletion() {
        let tmp = std::env::temp_dir().join(format!(
            "frama_store_legacy_upgrade_{}_{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        std::fs::create_dir_all(&tmp).unwrap();
        let db_path = tmp.join("legacy.sqlite3");
        let key_hex = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

        // 1. Create a legacy unencrypted DB with plaintext credentials across 2 profiles.
        {
            let legacy = EmbyStore::open(&db_path).unwrap();
            let mut s1 = mk_server("srv-legacy", "Legacy Emby", 10);
            s1.access_token = "LEGACY_PLAIN_TOK_001".into();
            s1.auth_extra = "LEGACY_EXTRA_001".into();
            legacy.upsert_server_and_activate(&s1).unwrap();
            legacy.create_profile("guest", "访客", 20).unwrap();
        }

        // 2. Reopen with encryption key -> transparently upgrades plaintext rows in place.
        {
            let upgraded = EmbyStore::open_with_key(&db_path, Some(key_hex)).unwrap();
            assert!(!upgraded.credentials_reset_on_open());
            let loaded = upgraded.get_server_by_id("srv-legacy").unwrap().unwrap();
            assert_eq!(loaded.access_token, "LEGACY_PLAIN_TOK_001");
            assert_eq!(loaded.auth_extra, "LEGACY_EXTRA_001");

            // Deleting another profile (or switching and deleting default) must NOT wipe the key canary.
            upgraded.delete_profile("guest", 30).unwrap();
        }

        // Verify disk rows are now encrypted and canary remains intact on reopen.
        {
            let raw_conn = Connection::open(&db_path).unwrap();
            let raw_tok: String = raw_conn
                .query_row(
                    "SELECT access_token FROM servers WHERE id = 'srv-legacy'",
                    [],
                    |r| r.get(0),
                )
                .unwrap();
            assert!(raw_tok.starts_with("enc:v1:"));
            assert!(!raw_tok.contains("LEGACY_PLAIN_TOK_001"));
        }
        {
            let reopened = EmbyStore::open_with_key(&db_path, Some(key_hex)).unwrap();
            assert!(!reopened.credentials_reset_on_open());
            assert_eq!(
                reopened
                    .get_server_by_id("srv-legacy")
                    .unwrap()
                    .unwrap()
                    .access_token,
                "LEGACY_PLAIN_TOK_001"
            );
            assert_eq!(
                reopened
                    .get_setting(crypto::CRED_VACUUM_PENDING_SETTING)
                    .unwrap(),
                None
            );
        }

        // P1-04 physical forensics: neither main DB nor WAL/SHM sidecar files may retain legacy plaintext bytes.
        for suffix in ["", "-wal", "-shm"] {
            let candidate = Path::new(&format!("{}{suffix}", db_path.display())).to_path_buf();
            if candidate.is_file() {
                let bytes = std::fs::read(&candidate).unwrap();
                let lossy = String::from_utf8_lossy(&bytes);
                assert!(
                    !lossy.contains("LEGACY_PLAIN_TOK_001"),
                    "legacy plaintext token leaked in physical SQLite file: {}",
                    candidate.display()
                );
            }
        }

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn sealed_db_blocks_plaintext_downgrade_disabled_open_and_survives_canary_corruption() {
        let tmp = std::env::temp_dir().join(format!(
            "frama_store_sealed_invariants_{}_{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        std::fs::create_dir_all(&tmp).unwrap();
        let db_path = tmp.join("sealed.sqlite3");
        let key_hex = "11223344556677889900aabbccddeeff11223344556677889900aabbccddeeff";

        {
            let store = EmbyStore::open_with_key(&db_path, Some(key_hex)).unwrap();
            let mut srv1 = mk_server("srv-healthy", "主服", 10);
            srv1.access_token = "HEALTHY_TOKEN_AAA".into();
            store.upsert_server_and_activate(&srv1).unwrap();
            let mut srv2 = mk_server("srv-other", "备服", 11);
            srv2.access_token = "OTHER_TOKEN_BBB".into();
            store.upsert_server_and_activate(&srv2).unwrap();
        }

        // P1-01: Opening a sealed encrypted DB without a key (Disabled) MUST fail closed.
        assert!(matches!(
            EmbyStore::open(&db_path),
            Err(StoreError::CredentialDecryptionFailed)
        ));

        // P1-03: Corrupting the canary row (and even corrupting srv-other in isolation) MUST NOT wipe srv-healthy!
        {
            let raw = Connection::open(&db_path).unwrap();
            raw.execute(
                "UPDATE app_settings SET value = 'enc:v1:corrupted_canary_payload' WHERE key = ?1",
                params![crypto::CRED_KEY_CANARY_SETTING],
            )
            .unwrap();
            raw.execute(
                "UPDATE servers SET access_token = 'enc:v1:corrupted_row_payload' WHERE id = 'srv-other'",
                [],
            )
            .unwrap();
            raw.execute(
                "INSERT INTO app_settings (key, value, updated_at) VALUES (?1, '1', 0)
                 ON CONFLICT(key) DO UPDATE SET value = '1'",
                params![crypto::CRED_VACUUM_PENDING_SETTING],
            )
            .unwrap();
        }
        {
            let recovered = EmbyStore::open_with_key(&db_path, Some(key_hex)).unwrap();
            assert!(
                !recovered.credentials_reset_on_open(),
                "canary corruption must NOT wipe healthy decryptable servers"
            );
            // srv-healthy survives completely intact!
            assert_eq!(
                recovered
                    .get_server_by_id("srv-healthy")
                    .unwrap()
                    .unwrap()
                    .access_token,
                "HEALTHY_TOKEN_AAA"
            );
            // srv-other remains isolated & fail-closed on read.
            assert!(matches!(
                recovered.get_server_by_id("srv-other"),
                Err(StoreError::CredentialDecryptionFailed)
            ));
            // Pending physical scrub marker was resumed & cleared cleanly.
            assert_eq!(
                recovered
                    .get_setting(crypto::CRED_VACUUM_PENDING_SETTING)
                    .unwrap(),
                None
            );
        }

        // P1-01: Injecting unprefixed plaintext or unknown enc:v2: into a sealed DB MUST fail closed on open.
        {
            let raw = Connection::open(&db_path).unwrap();
            raw.execute(
                "UPDATE servers SET access_token = 'DOWNGRADED_RAW_PLAIN' WHERE id = 'srv-other'",
                [],
            )
            .unwrap();
        }
        assert!(matches!(
            EmbyStore::open_with_key(&db_path, Some(key_hex)),
            Err(StoreError::CredentialDecryptionFailed)
        ));
        {
            let raw = Connection::open(&db_path).unwrap();
            raw.execute(
                "UPDATE servers SET access_token = 'enc:v2:future_unknown' WHERE id = 'srv-other'",
                [],
            )
            .unwrap();
        }
        assert!(matches!(
            EmbyStore::open_with_key(&db_path, Some(key_hex)),
            Err(StoreError::CredentialDecryptionFailed)
        ));

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn keystore_loss_rotation_recovers_cleanly_preserving_bookmarks_and_routes() {
        let tmp = std::env::temp_dir().join(format!(
            "frama_store_key_rotate_{}_{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        std::fs::create_dir_all(&tmp).unwrap();
        let db_path = tmp.join("rotate.sqlite3");
        let old_key = "0101010101010101010101010101010101010101010101010101010101010101";
        let new_key = "fefefefefefefefefefefefefefefefefefefefefefefefefefefefefefefefe";

        {
            let store = EmbyStore::open_with_key(&db_path, Some(old_key)).unwrap();
            let mut srv = mk_server("srv-tv", "客厅 Emby", 10);
            srv.access_token = "OLD_KEY_SECRET_TOKEN".into();
            store
                .upsert_server_and_activate_in_profile(
                    DEFAULT_PROFILE_ID,
                    &srv,
                    Some("默认线路"),
                    10,
                )
                .unwrap();
            store
                .upsert_server_endpoint(
                    "srv-tv",
                    "备用专线",
                    "https://backup.example.com",
                    Some(32),
                    11,
                )
                .unwrap();
        }

        // Without explicit permanent-rotation confirmation, opening with a mismatched key MUST
        // fail closed without wiping existing credentials (P1-02 / P1-03).
        assert!(matches!(
            EmbyStore::open_with_key(&db_path, Some(new_key)),
            Err(StoreError::CredentialDecryptionFailed)
        ));
        {
            let still_intact = EmbyStore::open_with_key(&db_path, Some(old_key)).unwrap();
            assert_eq!(
                still_intact
                    .get_server_by_id("srv-tv")
                    .unwrap()
                    .unwrap()
                    .access_token,
                "OLD_KEY_SECRET_TOKEN"
            );
        }

        // Simulate confirmed AndroidKeyStore permanent KEK invalidation/rotation:
        // host explicitly passes allow_rotation_recovery = true with the new master key.
        {
            let recovered =
                EmbyStore::open_with_key_recovery(&db_path, Some(new_key), true).unwrap();
            assert!(recovered.credentials_reset_on_open());

            // Bookmarks and routes MUST survive intact; unreadable ciphertexts wiped to empty.
            let servers = recovered.list_servers().unwrap();
            assert_eq!(servers.len(), 1);
            assert_eq!(servers[0].id, "srv-tv");
            assert_eq!(servers[0].name, "客厅 Emby");
            assert_eq!(servers[0].access_token, "");
            assert_eq!(servers[0].auth_extra, "");

            let routes = recovered.list_server_endpoints("srv-tv").unwrap();
            assert_eq!(routes.len(), 2);

            // Re-authenticating with the new key persists encrypted credentials cleanly.
            let mut relogin = servers[0].clone();
            relogin.access_token = "NEW_FRESH_TOKEN_777".into();
            recovered.upsert_server_and_activate(&relogin).unwrap();
            assert_eq!(
                recovered
                    .get_server_by_id("srv-tv")
                    .unwrap()
                    .unwrap()
                    .access_token,
                "NEW_FRESH_TOKEN_777"
            );
        }

        // Subsequent open with new_key has credentials_reset_on_open == false.
        {
            let steady = EmbyStore::open_with_key(&db_path, Some(new_key)).unwrap();
            assert!(!steady.credentials_reset_on_open());
            assert_eq!(
                steady
                    .get_server_by_id("srv-tv")
                    .unwrap()
                    .unwrap()
                    .access_token,
                "NEW_FRESH_TOKEN_777"
            );
        }

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[tokio::test]
    async fn db_actor_handles_concurrent_tokio_reads_writes_and_flushes_on_drop() {
        let tmp = std::env::temp_dir().join(format!(
            "frama_store_actor_concurrent_{}_{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        std::fs::create_dir_all(&tmp).unwrap();
        let db_path = tmp.join("actor.sqlite3");
        let key_hex = "3333333333333333333333333333333344444444444444444444444444444444";

        {
            let store = Arc::new(EmbyStore::open_with_key(&db_path, Some(key_hex)).unwrap());
            let srv = mk_server("srv-actor", "Actor Server", 1);
            store
                .run(move |db| db.upsert_server_and_activate(&srv))
                .await
                .unwrap();

            // 32 concurrent Tokio tasks hammering writes & reads via the single-writer DB actor.
            let mut handles = Vec::new();
            for i in 0..32u64 {
                let s = Arc::clone(&store);
                handles.push(tokio::spawn(async move {
                    let key = format!("actor_key_{i}");
                    let val = format!("actor_val_{i}");
                    let k2 = key.clone();
                    s.run(move |db| db.set_setting(&key, &val, i as i64))
                        .await
                        .unwrap();
                    let read_back = s.run(move |db| db.get_setting(&k2)).await.unwrap();
                    assert_eq!(
                        read_back.as_deref(),
                        Some(format!("actor_val_{i}").as_str())
                    );
                }));
            }
            for h in handles {
                h.await.unwrap();
            }
            // Drop `store` here -> must drain all queued writes and join cleanly.
        }

        // Reopen from disk and confirm all 32 concurrent writes persisted with zero data loss.
        let reopened = EmbyStore::open_with_key(&db_path, Some(key_hex)).unwrap();
        for i in 0..32u64 {
            let v = reopened
                .get_setting(&format!("actor_key_{i}"))
                .unwrap()
                .unwrap();
            assert_eq!(v, format!("actor_val_{i}"));
        }

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn v13_playback_failure_samples_retention_aggregation_and_clear() {
        let store = EmbyStore::open_in_memory().unwrap();
        let mk_sample = |category: &str, code: &str, ts: i64| PlaybackFailureSampleRecord {
            id: 0,
            failure_category: category.to_string(),
            error_code: code.to_string(),
            video_codec: Some("hevc".to_string()),
            audio_codec: Some("truehd".to_string()),
            container: Some("mkv".to_string()),
            hdr_format: Some("HDR10".to_string()),
            device_abi: "armeabi-v7a".to_string(),
            memory_tier: "low_32bit".to_string(),
            android_sdk: 29,
            used_local_relay: true,
            ass_libass_enabled: true,
            auto_frame_rate_enabled: false,
            recorded_at: ts,
        };

        // Insert 5 samples with max_retained = 3 -> oldest 2 must be pruned automatically.
        for i in 1..=5i64 {
            let cat = if i % 2 == 0 {
                "audio_sink"
            } else {
                "decoder_unsupported"
            };
            store
                .insert_playback_failure_sample(&mk_sample(cat, &format!("ERR_{i}"), 1000 + i), 3)
                .unwrap();
        }

        let snap = store.get_playback_diagnostics_snapshot(10).unwrap();
        assert_eq!(snap.total_samples, 3);
        assert_eq!(snap.recent_samples.len(), 3);
        assert_eq!(snap.recent_samples[0].error_code, "ERR_5");
        assert_eq!(snap.recent_samples[1].error_code, "ERR_4");
        assert_eq!(snap.recent_samples[2].error_code, "ERR_3");
        assert_eq!(snap.category_counts.len(), 2);
        assert_eq!(snap.category_counts[0].category, "decoder_unsupported");
        assert_eq!(snap.category_counts[0].count, 2);
        assert_eq!(snap.category_counts[1].category, "audio_sink");
        assert_eq!(snap.category_counts[1].count, 1);

        let cleared = store.clear_playback_failure_samples().unwrap();
        assert_eq!(cleared, 3);
        let empty = store.get_playback_diagnostics_snapshot(10).unwrap();
        assert_eq!(empty.total_samples, 0);
        assert!(empty.category_counts.is_empty());
        assert!(empty.recent_samples.is_empty());
    }

    #[test]
    fn expect_sealed_blocks_downgrade_even_when_all_db_seal_evidence_is_wiped() {
        let tmp = std::env::temp_dir().join(format!(
            "frama_store_expect_sealed_{}_{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        std::fs::create_dir_all(&tmp).unwrap();
        let db_path = tmp.join("sealed_strip.sqlite3");
        let key_hex = "22334455667788990011aabbccddeeff22334455667788990011aabbccddeeff";

        {
            let store = EmbyStore::open_with_key(&db_path, Some(key_hex)).unwrap();
            let mut srv = mk_server("srv-only", "单服", 10);
            srv.access_token = "REAL_ENCRYPTED_TOK".into();
            store.upsert_server_and_activate(&srv).unwrap();
        }

        // Attacker strips EVERY DB-internal seal indicator (canary + sealed marker + enc:v1: prefix)
        // and injects raw plaintext into the sole server row (P1-A).
        {
            let raw = Connection::open(&db_path).unwrap();
            raw.execute(
                "DELETE FROM app_settings WHERE key IN (?1, ?2)",
                params![
                    crypto::CRED_KEY_CANARY_SETTING,
                    crypto::CRED_SEALED_STATE_SETTING
                ],
            )
            .unwrap();
            raw.execute(
                "UPDATE servers SET access_token = 'FORGED_RAW_PLAINTEXT', auth_extra = '' WHERE id = 'srv-only'",
                [],
            )
            .unwrap();
        }

        // Host-trusted expect_sealed = true MUST refuse falling back to legacy plaintext migration!
        assert!(matches!(
            EmbyStore::open_with_key_options(&db_path, Some(key_hex), false, true),
            Err(StoreError::CredentialDecryptionFailed)
        ));
        // Even with allow_rotation_recovery = true, injected plaintext on an expect_sealed DB MUST be rejected!
        assert!(matches!(
            EmbyStore::open_with_key_options(&db_path, Some(key_hex), true, true),
            Err(StoreError::CredentialDecryptionFailed)
        ));
        // Disabled mode + expect_sealed = true MUST also fail closed.
        assert!(matches!(
            EmbyStore::open_with_key_options(&db_path, None, false, true),
            Err(StoreError::CredentialDecryptionFailed)
        ));

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn wal_checkpoint_blocked_by_reader_retains_vacuum_pending_until_next_open_completes_scrub() {
        let tmp = std::env::temp_dir().join(format!(
            "frama_store_wal_busy_{}_{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        std::fs::create_dir_all(&tmp).unwrap();
        let db_path = tmp.join("wal_busy.sqlite3");
        let key_hex = "99887766554433221100ffeeddccbbaa99887766554433221100ffeeddccbbaa";

        // 1. Create legacy plaintext DB with a distinctive secret token.
        {
            let legacy = EmbyStore::open(&db_path).unwrap();
            let mut srv = mk_server("srv-wal", "WAL测试服", 10);
            srv.access_token = "WAL_BLOCKED_LEGACY_SECRET_777".into();
            legacy.upsert_server_and_activate(&srv).unwrap();
        }

        // 2. Open a competing SQLite reader holding a live WAL read transaction so
        //    PRAGMA wal_checkpoint(TRUNCATE) reports busy=1 during initial migration (P1-D).
        let blocker = Connection::open(&db_path).unwrap();
        blocker.execute_batch("BEGIN;").unwrap();
        let _cnt: i64 = blocker
            .query_row("SELECT COUNT(1) FROM servers", [], |r| r.get(0))
            .unwrap();

        {
            let upgraded = EmbyStore::open_with_key(&db_path, Some(key_hex)).unwrap();
            assert_eq!(
                upgraded
                    .get_server_by_id("srv-wal")
                    .unwrap()
                    .unwrap()
                    .access_token,
                "WAL_BLOCKED_LEGACY_SECRET_777"
            );
            assert_eq!(
                upgraded
                    .get_setting(crypto::CRED_VACUUM_PENDING_SETTING)
                    .unwrap()
                    .as_deref(),
                Some("1"),
                "pending scrub marker MUST stay armed while WAL checkpoint was blocked by reader"
            );
        }

        // 3. Release competing read transaction and reopen -> scrub completes and clears pending marker!
        blocker.execute_batch("COMMIT;").unwrap();
        drop(blocker);

        {
            let scrubbed = EmbyStore::open_with_key(&db_path, Some(key_hex)).unwrap();
            assert_eq!(
                scrubbed
                    .get_setting(crypto::CRED_VACUUM_PENDING_SETTING)
                    .unwrap(),
                None,
                "pending scrub marker must clear once VACUUM + WAL truncate finish with busy=0"
            );
        }

        // 4. Physical byte scan across main DB and WAL/SHM sidecars confirms zero plaintext remnants.
        for suffix in ["", "-wal", "-shm"] {
            let candidate = Path::new(&format!("{}{suffix}", db_path.display())).to_path_buf();
            if candidate.is_file() {
                let bytes = std::fs::read(&candidate).unwrap();
                let lossy = String::from_utf8_lossy(&bytes);
                assert!(
                    !lossy.contains("WAL_BLOCKED_LEGACY_SECRET_777"),
                    "plaintext token still present after resumed scrub in {}",
                    candidate.display()
                );
            }
        }

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn list_server_summaries_keeps_healthy_servers_accessible_when_sibling_row_is_corrupted() {
        let tmp = std::env::temp_dir().join(format!(
            "frama_store_corrupt_sibling_{}_{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        std::fs::create_dir_all(&tmp).unwrap();
        let db_path = tmp.join("sibling.sqlite3");
        let key_hex = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789";

        {
            let store = EmbyStore::open_with_key(&db_path, Some(key_hex)).unwrap();
            let mut healthy = mk_server("srv-ok", "健康主服", 10);
            healthy.access_token = "HEALTHY_TOKEN_OK".into();
            store.upsert_server_and_activate(&healthy).unwrap();
            let mut bad = mk_server("srv-bad", "损坏备服", 11);
            bad.access_token = "BAD_TOKEN".into();
            store.upsert_server_and_activate(&bad).unwrap();
            store.switch_active_server("srv-ok").unwrap();
        }
        {
            let raw = Connection::open(&db_path).unwrap();
            raw.execute(
                "UPDATE servers SET access_token = 'enc:v1:corrupted_bytes' WHERE id = 'srv-bad'",
                [],
            )
            .unwrap();
        }

        let store = EmbyStore::open_with_key(&db_path, Some(key_hex)).unwrap();
        // Metadata summaries list BOTH servers so user can still select/use healthy server (P2-A).
        let summaries = store.list_server_summaries().unwrap();
        assert_eq!(summaries.len(), 2);
        assert!(summaries.iter().any(|s| s.id == "srv-ok" && s.is_active));
        assert!(summaries.iter().any(|s| s.id == "srv-bad"));
        // Strict credential reads still work for srv-ok and fail closed for srv-bad.
        assert_eq!(
            store
                .get_server_by_id("srv-ok")
                .unwrap()
                .unwrap()
                .access_token,
            "HEALTHY_TOKEN_OK"
        );
        assert!(matches!(
            store.get_server_by_id("srv-bad"),
            Err(StoreError::CredentialDecryptionFailed)
        ));

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn v14_per_server_proxy_migration_profile_isolation_relogin_preserve_and_non_destructive_import(
    ) {
        let tmp = std::env::temp_dir().join(format!(
            "frama_store_v14_proxy_{}_{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        std::fs::create_dir_all(&tmp).unwrap();
        let db_path = tmp.join("v14.sqlite3");

        // 1. Open fresh DB (migrates cleanly to V14) and verify default proxy_url is None.
        let store = EmbyStore::open(&db_path).unwrap();
        let mut s_alpha = mk_server("srv-alpha:u1", "alpha", 10);
        let mut s_beta = mk_server("srv-beta:u1", "beta", 11);
        store.upsert_server_and_activate(&s_alpha).unwrap();
        store.upsert_server_and_activate(&s_beta).unwrap();
        assert_eq!(
            store
                .get_server_by_id("srv-alpha:u1")
                .unwrap()
                .unwrap()
                .proxy_url,
            None
        );

        // 2. Configure proxy on srv-alpha only; srv-beta remains direct.
        let updated = store
            .update_server_proxy_in_profile(
                DEFAULT_PROFILE_ID,
                "srv-alpha:u1",
                Some("http://192.168.1.10:7890"),
                20,
            )
            .unwrap();
        assert_eq!(
            updated.proxy_url.as_deref(),
            Some("http://192.168.1.10:7890")
        );
        assert_eq!(
            store
                .get_server_by_id("srv-beta:u1")
                .unwrap()
                .unwrap()
                .proxy_url,
            None
        );

        // 3. Cross-profile update MUST fail with NotFound.
        let kids = store.create_profile("kids", "儿童", 21).unwrap();
        assert!(matches!(
            store.update_server_proxy_in_profile(
                &kids.id,
                "srv-alpha:u1",
                Some("http://192.168.1.10:9999"),
                22
            ),
            Err(StoreError::NotFound(_))
        ));

        // 4. Re-login upsert with proxy_url = None preserves existing server proxy (refreshing expired token).
        s_alpha.access_token = "tok-refreshed".into();
        s_alpha.proxy_url = None;
        s_alpha.updated_at = 30;
        store.upsert_server_and_activate(&s_alpha).unwrap();
        assert_eq!(
            store
                .get_server_by_id("srv-alpha:u1")
                .unwrap()
                .unwrap()
                .proxy_url
                .as_deref(),
            Some("http://192.168.1.10:7890")
        );

        // 5. Non-destructive transfer import: NEVER overwrites existing proxy on srv-alpha,
        //    but fills proxy on direct srv-beta.
        store
            .import_profile_transfer_in_tx(
                DEFAULT_PROFILE_ID,
                &[],
                "update_source_url",
                None,
                &[],
                &[
                    (
                        "srv-alpha:u1".to_string(),
                        "http://10.0.0.9:8888".to_string(),
                    ),
                    (
                        "srv-beta:u1".to_string(),
                        "http://192.168.1.10:7890".to_string(),
                    ),
                ],
                40,
            )
            .unwrap();
        assert_eq!(
            store
                .get_server_by_id("srv-alpha:u1")
                .unwrap()
                .unwrap()
                .proxy_url
                .as_deref(),
            Some("http://192.168.1.10:7890"),
            "import MUST NOT silently overwrite an existing user-configured proxy"
        );
        assert_eq!(
            store
                .get_server_by_id("srv-beta:u1")
                .unwrap()
                .unwrap()
                .proxy_url
                .as_deref(),
            Some("http://192.168.1.10:7890")
        );

        // 6. Explicit clear restores direct mode (None).
        s_beta.proxy_url = None;
        let cleared = store
            .update_server_proxy_in_profile(DEFAULT_PROFILE_ID, "srv-alpha:u1", None, 50)
            .unwrap();
        assert_eq!(cleared.proxy_url, None);

        // 7. Re-open persisted DB confirms V14 schema stays idempotent.
        drop(store);
        let reopened = EmbyStore::open(&db_path).unwrap();
        assert_eq!(
            reopened
                .get_server_by_id("srv-alpha:u1")
                .unwrap()
                .unwrap()
                .proxy_url,
            None
        );
        assert_eq!(
            reopened
                .get_server_by_id("srv-beta:u1")
                .unwrap()
                .unwrap()
                .proxy_url
                .as_deref(),
            Some("http://192.168.1.10:7890")
        );

        let _ = std::fs::remove_dir_all(&tmp);
    }
}
