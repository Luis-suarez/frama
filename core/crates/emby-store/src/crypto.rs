use std::fmt;

use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine as _;
use chacha20poly1305::aead::{Aead, KeyInit, Payload};
use chacha20poly1305::{XChaCha20Poly1305, XNonce};
use rand::rngs::OsRng;
use rand::RngCore;
use rusqlite::{params, Connection, ErrorCode, OptionalExtension};

use crate::StoreError;

pub(crate) const CRED_PREFIX_ANY: &str = "enc:";
pub(crate) const CRED_PREFIX_V1: &str = "enc:v1:";
pub(crate) const CRED_KEY_CANARY_SETTING: &str = "frama_cred_key_canary_v1";
pub(crate) const CRED_SEALED_STATE_SETTING: &str = "frama_cred_sealed_v1";
pub(crate) const CRED_VACUUM_PENDING_SETTING: &str = "frama_cred_vacuum_pending_v1";
const CRED_CANARY_PLAINTEXT: &str = "frama-sqlite-cred-canary-v1";
const CRED_AAD_PREFIX: &str = "frama-store-cred-v1";
const XNONCE_LEN: usize = 24;

/// AEAD credential cipher protecting persisted server secrets (`access_token`, `auth_extra`)
/// inside SQLite using XChaCha20-Poly1305 with per-(server_id, column) associated data.
#[derive(Clone)]
pub(crate) enum CredentialCipher {
    /// Disabled mode (used only by non-keyed callers / legacy unencrypted databases).
    /// Fails closed whenever `expect_sealed` is true OR any DB sealed marker/canary/`enc:*` exists.
    Disabled,
    /// Enabled mode with a 32-byte key supplied by the host keystore (e.g. AndroidKeyStore).
    /// Once sealed (via DB markers OR host-trusted `expect_sealed`), non-empty plaintext or
    /// unknown `enc:*` prefixes are strictly rejected (fail-closed against downgrade tampering).
    XChaCha20([u8; 32]),
}

impl fmt::Debug for CredentialCipher {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Disabled => f.write_str("CredentialCipher::Disabled"),
            Self::XChaCha20(_) => f.write_str("CredentialCipher::XChaCha20(<redacted>)"),
        }
    }
}

impl CredentialCipher {
    pub(crate) fn from_key_bytes(key: [u8; 32]) -> Self {
        Self::XChaCha20(key)
    }

    pub(crate) fn from_optional_hex(key_hex: Option<&str>) -> Result<Self, StoreError> {
        match key_hex {
            None => Ok(Self::Disabled),
            Some(hex_str) => Ok(Self::from_key_bytes(parse_key_hex(hex_str)?)),
        }
    }

    pub(crate) fn is_enabled(&self) -> bool {
        matches!(self, Self::XChaCha20(_))
    }

    /// Encrypts a credential field for storage. Empty strings stay empty so optional fields
    /// such as Emby's unused `auth_extra` do not bloat storage or trigger unnecessary work.
    pub(crate) fn encrypt_field(
        &self,
        server_id: &str,
        column: &str,
        plaintext: &str,
    ) -> Result<String, StoreError> {
        if plaintext.is_empty() {
            return Ok(String::new());
        }
        match self {
            Self::Disabled => Ok(plaintext.to_string()),
            Self::XChaCha20(key) => {
                let cipher = XChaCha20Poly1305::new(key.into());
                let mut nonce_bytes = [0u8; XNONCE_LEN];
                OsRng.fill_bytes(&mut nonce_bytes);
                let aad = build_aad(server_id, column);
                let ciphertext = cipher
                    .encrypt(
                        XNonce::from_slice(&nonce_bytes),
                        Payload {
                            msg: plaintext.as_bytes(),
                            aad: aad.as_bytes(),
                        },
                    )
                    .map_err(|_| StoreError::CredentialEncryptionFailed)?;

                let mut blob = Vec::with_capacity(XNONCE_LEN + ciphertext.len());
                blob.extend_from_slice(&nonce_bytes);
                blob.extend_from_slice(&ciphertext);
                Ok(format!("{CRED_PREFIX_V1}{}", URL_SAFE_NO_PAD.encode(&blob)))
            }
        }
    }

    /// Decrypts a stored credential field strictly:
    /// - Empty values remain empty.
    /// - When encryption is enabled (`XChaCha20`), EVERY non-empty stored value MUST start with
    ///   `enc:v1:` and verify AEAD tag + `(server_id, column)` AAD. Unprefixed plaintext or
    ///   unknown `enc:*` versions are rejected (fail-closed against format downgrade).
    /// - When encryption is disabled (`Disabled`), any `enc:*` value is still rejected fail-closed.
    pub(crate) fn decrypt_field(
        &self,
        server_id: &str,
        column: &str,
        stored: &str,
    ) -> Result<String, StoreError> {
        if stored.is_empty() {
            return Ok(String::new());
        }
        match self {
            Self::Disabled => {
                if stored.starts_with(CRED_PREFIX_ANY) {
                    Err(StoreError::CredentialDecryptionFailed)
                } else {
                    Ok(stored.to_string())
                }
            }
            Self::XChaCha20(key) => {
                let Some(encoded) = stored.strip_prefix(CRED_PREFIX_V1) else {
                    return Err(StoreError::CredentialDecryptionFailed);
                };
                let blob = URL_SAFE_NO_PAD
                    .decode(encoded)
                    .map_err(|_| StoreError::CredentialDecryptionFailed)?;
                if blob.len() <= XNONCE_LEN {
                    return Err(StoreError::CredentialDecryptionFailed);
                }
                let (nonce_bytes, ciphertext) = blob.split_at(XNONCE_LEN);
                let cipher = XChaCha20Poly1305::new(key.into());
                let aad = build_aad(server_id, column);
                let plaintext_bytes = cipher
                    .decrypt(
                        XNonce::from_slice(nonce_bytes),
                        Payload {
                            msg: ciphertext,
                            aad: aad.as_bytes(),
                        },
                    )
                    .map_err(|_| StoreError::CredentialDecryptionFailed)?;
                String::from_utf8(plaintext_bytes)
                    .map_err(|_| StoreError::CredentialDecryptionFailed)
            }
        }
    }

    /// Reconciles stored server credentials on DB open with strict fail-closed invariants:
    ///
    /// - **`expect_sealed`** (host-side trusted state independent of DB bytes): when `true`, the
    ///   DB is NEVER eligible for legacy plaintext migration even if DB-internal canary, sealed
    ///   marker, and ciphertext prefixes were all stripped (P1-A).
    /// - **`allow_rotation_recovery`**: controlled wipe of unreadable ciphertexts is ONLY permitted
    ///   when `allow_rotation_recovery == true` AND cross-validation finds zero decryptable rows.
    /// - **Physical scrubbing (P1-D)**: legacy plaintext upgrades & controlled wipes persist
    ///   `frama_cred_vacuum_pending_v1`, run `VACUUM` + verified `PRAGMA wal_checkpoint(TRUNCATE)`
    ///   checking `(busy == 0 && checkpointed >= log)`, and ONLY clear the pending marker once
    ///   truncation is proven complete (remaining armed if another reader blocked checkpoint).
    pub(crate) fn initialize_and_migrate_db(
        &self,
        conn: &mut Connection,
        allow_rotation_recovery: bool,
        expect_sealed: bool,
    ) -> Result<bool, StoreError> {
        conn.pragma_update(None, "secure_delete", "ON")?;

        if !self.is_enabled() {
            if expect_sealed {
                return Err(StoreError::CredentialDecryptionFailed);
            }
            let has_db_seal: bool = conn
                .query_row(
                    "SELECT 1 FROM app_settings WHERE key IN (?1, ?2) LIMIT 1",
                    params![CRED_KEY_CANARY_SETTING, CRED_SEALED_STATE_SETTING],
                    |_| Ok(true),
                )
                .optional()?
                .unwrap_or(false);
            if has_db_seal {
                return Err(StoreError::CredentialDecryptionFailed);
            }
            let has_encrypted_row: bool = conn
                .query_row(
                    "SELECT 1 FROM servers
                     WHERE access_token LIKE 'enc:%' OR auth_extra LIKE 'enc:%'
                     LIMIT 1",
                    [],
                    |_| Ok(true),
                )
                .optional()?
                .unwrap_or(false);
            if has_encrypted_row {
                return Err(StoreError::CredentialDecryptionFailed);
            }
            return Ok(false);
        }

        let mut need_physical_scrub = conn
            .query_row(
                "SELECT 1 FROM app_settings WHERE key = ?1 LIMIT 1",
                params![CRED_VACUUM_PENDING_SETTING],
                |_| Ok(true),
            )
            .optional()?
            .unwrap_or(false);

        let tx = conn.transaction()?;
        let existing_canary: Option<String> = tx
            .query_row(
                "SELECT value FROM app_settings WHERE key = ?1 LIMIT 1",
                params![CRED_KEY_CANARY_SETTING],
                |row| row.get(0),
            )
            .optional()?;
        let db_has_sealed_marker: bool = tx
            .query_row(
                "SELECT 1 FROM app_settings WHERE key = ?1 LIMIT 1",
                params![CRED_SEALED_STATE_SETTING],
                |_| Ok(true),
            )
            .optional()?
            .unwrap_or(false);

        let all_rows: Vec<(String, String, String)> = {
            let mut stmt = tx.prepare("SELECT id, access_token, auth_extra FROM servers")?;
            let rows = stmt.query_map([], |row| {
                Ok((
                    row.get::<_, String>(0)?,
                    row.get::<_, String>(1)?,
                    row.get::<_, String>(2)?,
                ))
            })?;
            let mut list = Vec::new();
            for row in rows {
                list.push(row?);
            }
            list
        };

        let mut enc_v1_valid = 0usize;
        let mut enc_v1_invalid = 0usize;
        let mut unknown_enc = 0usize;
        let mut plaintext_fields = 0usize;

        for (id, tok, extra) in &all_rows {
            for (col, val) in [
                ("access_token", tok.as_str()),
                ("auth_extra", extra.as_str()),
            ] {
                if val.is_empty() {
                    continue;
                }
                if val.starts_with(CRED_PREFIX_V1) {
                    if self.decrypt_field(id, col, val).is_ok() {
                        enc_v1_valid += 1;
                    } else {
                        enc_v1_invalid += 1;
                    }
                } else if val.starts_with(CRED_PREFIX_ANY) {
                    unknown_enc += 1;
                } else {
                    plaintext_fields += 1;
                }
            }
        }

        let canary_valid = existing_canary
            .as_deref()
            .and_then(|val| {
                self.decrypt_field("__canary__", CRED_KEY_CANARY_SETTING, val)
                    .ok()
            })
            .is_some_and(|plain| plain == CRED_CANARY_PLAINTEXT);

        let total_enc_fields = enc_v1_valid + enc_v1_invalid + unknown_enc;
        // Host-trusted `expect_sealed` AND independent DB seal marker both forbid falling back
        // into legacy plaintext migration even if canary & ciphertext prefixes are wiped (P1-A).
        let already_sealed = expect_sealed
            || db_has_sealed_marker
            || existing_canary.is_some()
            || total_enc_fields > 0;
        let mut credentials_reset = false;

        if already_sealed {
            if canary_valid {
                if plaintext_fields > 0 || unknown_enc > 0 {
                    return Err(StoreError::CredentialDecryptionFailed);
                }
                if !db_has_sealed_marker {
                    write_sealed_marker_tx(&tx)?;
                }
            } else if enc_v1_valid > 0 {
                // Cross-validation proved the current key decrypts real server rows:
                // canary was damaged/deleted in isolation -> NEVER wipe healthy servers!
                if plaintext_fields > 0 || unknown_enc > 0 {
                    return Err(StoreError::CredentialDecryptionFailed);
                }
                let repaired_canary = self.encrypt_field(
                    "__canary__",
                    CRED_KEY_CANARY_SETTING,
                    CRED_CANARY_PLAINTEXT,
                )?;
                write_canary_and_seal_tx(&tx, &repaired_canary)?;
            } else if enc_v1_invalid > 0 || unknown_enc > 0 {
                // Zero existing encrypted rows are readable by this key.
                // Perform controlled wipe ONLY when host keystore explicitly reported permanent rotation.
                if !allow_rotation_recovery {
                    return Err(StoreError::CredentialDecryptionFailed);
                }
                tx.execute("UPDATE servers SET access_token = '', auth_extra = ''", [])?;
                let new_canary = self.encrypt_field(
                    "__canary__",
                    CRED_KEY_CANARY_SETTING,
                    CRED_CANARY_PLAINTEXT,
                )?;
                write_canary_and_seal_tx(&tx, &new_canary)?;
                write_vacuum_pending_tx(&tx)?;
                need_physical_scrub = true;
                credentials_reset = true;
            } else {
                // Sealed DB with missing/corrupted canary and zero encrypted fields:
                // Reject any injected plaintext; allow canary rebuild ONLY on confirmed rotation
                // (or empty freshly-reset sealed DB with confirmed rotation).
                if plaintext_fields > 0 || !allow_rotation_recovery {
                    return Err(StoreError::CredentialDecryptionFailed);
                }
                let new_canary = self.encrypt_field(
                    "__canary__",
                    CRED_KEY_CANARY_SETTING,
                    CRED_CANARY_PLAINTEXT,
                )?;
                write_canary_and_seal_tx(&tx, &new_canary)?;
                credentials_reset = true;
            }
        } else {
            // One-time migration from legacy unencrypted database (only when NOT expect_sealed and
            // zero existing DB seal/canary/ciphertext).
            for (id, tok, extra) in &all_rows {
                let need_tok = !tok.is_empty();
                let need_extra = !extra.is_empty();
                if need_tok || need_extra {
                    let next_tok = self.encrypt_field(id, "access_token", tok)?;
                    let next_extra = self.encrypt_field(id, "auth_extra", extra)?;
                    tx.execute(
                        "UPDATE servers SET access_token = ?2, auth_extra = ?3 WHERE id = ?1",
                        params![id, next_tok, next_extra],
                    )?;
                }
            }
            let new_canary =
                self.encrypt_field("__canary__", CRED_KEY_CANARY_SETTING, CRED_CANARY_PLAINTEXT)?;
            write_canary_and_seal_tx(&tx, &new_canary)?;
            if plaintext_fields > 0 {
                write_vacuum_pending_tx(&tx)?;
                need_physical_scrub = true;
            }
        }

        tx.commit()?;

        // Physical page & WAL scrubbing runs outside the transaction (VACUUM cannot run in a tx).
        // We MUST inspect `PRAGMA wal_checkpoint(TRUNCATE)`'s `(busy, log, checkpointed)` return
        // row and ONLY remove `frama_cred_vacuum_pending_v1` once both VACUUM and WAL truncation
        // complete without busy contention (P1-D). If another SQLite reader blocks checkpointing,
        // the pending marker remains armed so the next launch completes scrubbing automatically.
        if need_physical_scrub {
            attempt_verified_physical_scrub(conn)?;
        }

        Ok(credentials_reset)
    }
}

fn write_sealed_marker_tx(tx: &rusqlite::Transaction<'_>) -> Result<(), StoreError> {
    tx.execute(
        "INSERT INTO app_settings (key, value, updated_at)
         VALUES (?1, '1', 0)
         ON CONFLICT(key) DO UPDATE SET value = '1'",
        params![CRED_SEALED_STATE_SETTING],
    )?;
    Ok(())
}

fn write_canary_and_seal_tx(
    tx: &rusqlite::Transaction<'_>,
    canary: &str,
) -> Result<(), StoreError> {
    tx.execute(
        "INSERT INTO app_settings (key, value, updated_at)
         VALUES (?1, ?2, 0)
         ON CONFLICT(key) DO UPDATE SET value = excluded.value",
        params![CRED_KEY_CANARY_SETTING, canary],
    )?;
    write_sealed_marker_tx(tx)
}

fn write_vacuum_pending_tx(tx: &rusqlite::Transaction<'_>) -> Result<(), StoreError> {
    tx.execute(
        "INSERT INTO app_settings (key, value, updated_at)
         VALUES (?1, '1', 0)
         ON CONFLICT(key) DO UPDATE SET value = '1'",
        params![CRED_VACUUM_PENDING_SETTING],
    )?;
    Ok(())
}

fn is_sqlite_busy_or_locked(err: &rusqlite::Error) -> bool {
    matches!(
        err.sqlite_error_code(),
        Some(ErrorCode::DatabaseBusy | ErrorCode::DatabaseLocked)
    )
}

/// Runs `PRAGMA wal_checkpoint(TRUNCATE)` and verifies the returned `(busy, log, checkpointed)` row.
/// Returns `Ok(true)` ONLY when `busy == 0` and all WAL frames were checkpointed and truncated.
fn run_verified_wal_truncate(conn: &Connection) -> Result<bool, StoreError> {
    let (busy, log_frames, checkpointed_frames): (i64, i64, i64) =
        conn.query_row("PRAGMA wal_checkpoint(TRUNCATE)", [], |row| {
            Ok((row.get(0)?, row.get(1)?, row.get(2)?))
        })?;
    Ok(busy == 0 && (log_frames <= 0 || checkpointed_frames >= log_frames))
}

/// Attempts full physical scrubbing (`PRAGMA wal_checkpoint(TRUNCATE)` -> `VACUUM` ->
/// `PRAGMA wal_checkpoint(TRUNCATE)`). If any step observes active reader contention (`busy != 0`
/// or `SQLITE_BUSY`/`SQLITE_LOCKED`), leaves `frama_cred_vacuum_pending_v1` armed for retry on
/// next open instead of silently clearing it.
fn attempt_verified_physical_scrub(conn: &mut Connection) -> Result<(), StoreError> {
    // Use a short busy_timeout during scrubbing so an external reader holding a snapshot surfaces
    // busy promptly instead of stalling app startup for 15 seconds, then restore 5000ms.
    let _ = conn.pragma_update(None, "busy_timeout", 250);
    let pre_ok = match run_verified_wal_truncate(conn) {
        Ok(ok) => ok,
        Err(StoreError::Sqlite(ref e)) if is_sqlite_busy_or_locked(e) => false,
        Err(e) => {
            let _ = conn.pragma_update(None, "busy_timeout", 5000);
            return Err(e);
        }
    };
    if !pre_ok {
        let _ = conn.pragma_update(None, "busy_timeout", 5000);
        return Ok(());
    }

    let vacuum_ok = match conn.execute_batch("VACUUM;") {
        Ok(()) => true,
        Err(ref e) if is_sqlite_busy_or_locked(e) => false,
        Err(e) => {
            let _ = conn.pragma_update(None, "busy_timeout", 5000);
            return Err(StoreError::Sqlite(e));
        }
    };
    if !vacuum_ok {
        let _ = conn.pragma_update(None, "busy_timeout", 5000);
        return Ok(());
    }

    let post_ok = match run_verified_wal_truncate(conn) {
        Ok(ok) => ok,
        Err(StoreError::Sqlite(ref e)) if is_sqlite_busy_or_locked(e) => false,
        Err(e) => {
            let _ = conn.pragma_update(None, "busy_timeout", 5000);
            return Err(e);
        }
    };
    let _ = conn.pragma_update(None, "busy_timeout", 5000);

    if post_ok {
        conn.execute(
            "DELETE FROM app_settings WHERE key = ?1",
            params![CRED_VACUUM_PENDING_SETTING],
        )?;
        let _ = run_verified_wal_truncate(conn);
    }
    Ok(())
}

pub fn parse_key_hex(input: &str) -> Result<[u8; 32], StoreError> {
    let trimmed = input.trim();
    if trimmed.len() != 64 {
        return Err(StoreError::InvalidOperation(
            "credential key must be 64 hex characters (32 bytes)".to_string(),
        ));
    }
    let bytes = trimmed.as_bytes();
    let mut out = [0u8; 32];
    for i in 0..32 {
        let hi = decode_hex_nibble(bytes[i * 2])?;
        let lo = decode_hex_nibble(bytes[i * 2 + 1])?;
        out[i] = (hi << 4) | lo;
    }
    Ok(out)
}

fn decode_hex_nibble(b: u8) -> Result<u8, StoreError> {
    match b {
        b'0'..=b'9' => Ok(b - b'0'),
        b'a'..=b'f' => Ok(b - b'a' + 10),
        b'A'..=b'F' => Ok(b - b'A' + 10),
        _ => Err(StoreError::InvalidOperation(
            "credential key contains non-hex characters".to_string(),
        )),
    }
}

fn build_aad(server_id: &str, column: &str) -> String {
    format!("{CRED_AAD_PREFIX}:{server_id}:{column}")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cipher_roundtrip_aad_binding_rejects_downgrade_and_redacts_debug() {
        let key = [0x5Au8; 32];
        let cipher = CredentialCipher::from_key_bytes(key);
        let enc = cipher
            .encrypt_field("srv-1", "access_token", "MY_SECRET_TOKEN_999")
            .unwrap();
        assert!(enc.starts_with(CRED_PREFIX_V1));
        assert!(!enc.contains("MY_SECRET_TOKEN_999"));

        let dec = cipher.decrypt_field("srv-1", "access_token", &enc).unwrap();
        assert_eq!(dec, "MY_SECRET_TOKEN_999");

        // Enabled cipher MUST reject unprefixed plaintext & unknown prefix versions (P1-01).
        assert!(matches!(
            cipher.decrypt_field("srv-1", "access_token", "INJECTED_PLAINTEXT_TOKEN"),
            Err(StoreError::CredentialDecryptionFailed)
        ));
        assert!(matches!(
            cipher.decrypt_field("srv-1", "access_token", "enc:v2:unknownpayload"),
            Err(StoreError::CredentialDecryptionFailed)
        ));

        // Cross-row or cross-column ciphertext swap MUST fail AEAD verification.
        assert!(matches!(
            cipher.decrypt_field("srv-2", "access_token", &enc),
            Err(StoreError::CredentialDecryptionFailed)
        ));
        assert!(matches!(
            cipher.decrypt_field("srv-1", "auth_extra", &enc),
            Err(StoreError::CredentialDecryptionFailed)
        ));

        // Disabled cipher MUST fail closed on any enc:* ciphertext (never return ciphertext as token).
        assert!(matches!(
            CredentialCipher::Disabled.decrypt_field("srv-1", "access_token", &enc),
            Err(StoreError::CredentialDecryptionFailed)
        ));
        assert!(matches!(
            CredentialCipher::Disabled.decrypt_field("srv-1", "access_token", "enc:v2:foo"),
            Err(StoreError::CredentialDecryptionFailed)
        ));

        // Debug must never reveal raw key bytes.
        let dbg = format!("{cipher:?}");
        assert!(dbg.contains("<redacted>"));
        assert!(!dbg.contains("90, 90"));
    }

    #[test]
    fn parse_key_hex_validates_length_and_charset_without_echoing_secret() {
        let good = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        let bytes = parse_key_hex(good).unwrap();
        assert_eq!(bytes[0], 0x01);
        assert_eq!(bytes[31], 0xef);

        let err_short = parse_key_hex("deadbeef").unwrap_err().to_string();
        assert!(!err_short.contains("deadbeef"));

        let bad_hex = "zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz";
        let err_bad = parse_key_hex(bad_hex).unwrap_err().to_string();
        assert!(!err_bad.contains("zzzz"));
    }
}
