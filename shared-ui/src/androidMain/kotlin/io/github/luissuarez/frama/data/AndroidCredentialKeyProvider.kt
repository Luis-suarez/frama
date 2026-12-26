package io.github.luissuarez.frama.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.MessageDigest
import java.security.ProviderException
import java.security.SecureRandom
import java.security.UnrecoverableKeyException
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class ManagedCredentialKey(
    val keyHex: String,
    /**
     * `true` while a confirmed permanent KEK rotation is pending Rust DB recovery confirmation.
     * Persisted on disk bound to [keyFingerprint] so process interruption before DB commit still
     * recovers idempotently on restart, and cleared ONLY by [AndroidCredentialKeyProvider.confirmDatabaseOpened].
     */
    val keyRotated: Boolean,
    /**
     * Host-trusted signal indicating this data directory has already been sealed with encrypted
     * credentials. Prevents downgrading to legacy plaintext migration even if all DB-internal
     * seal markers & ciphertexts are stripped (P1-A).
     */
    val expectSealed: Boolean,
    val keyFingerprint: String,
)

internal sealed interface KeyUnwrapResult {
    data class Success(val dek: ByteArray) : KeyUnwrapResult
    data class PermanentInvalidation(val reason: String) : KeyUnwrapResult
    data class TransientFailure(val reason: String, val cause: Throwable? = null) : KeyUnwrapResult
}

internal class CredentialKeyAccessException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/**
 * Abstracts platform key wrapping so unit tests can deterministically exercise
 * AndroidKeyStore normal operation, transient Keystore/I/O failures (MUST NOT rotate),
 * dual-file interrupted fallback upgrades, crash-safe pending rotation, and permanent KEK resets.
 */
internal interface CredentialKeyWrappingBackend {
    fun wrap(plainDek: ByteArray): ByteArray
    fun unwrap(wrappedBlob: ByteArray): KeyUnwrapResult
    fun resetMasterKey()
}

/**
 * Hardware-backed AndroidKeyStore AES-256-GCM key wrapper (no lock-screen requirement for TVs).
 * Strictly distinguishes confirmed permanent KEK invalidation from transient Keystore/binder/I/O
 * failures so temporary hiccups NEVER trigger destructive credential wipes (P1-02 / P2-B).
 */
internal class AndroidKeyStoreWrappingBackend(
    private val keyAlias: String = DEFAULT_KEY_ALIAS,
) : CredentialKeyWrappingBackend {

    override fun wrap(plainDek: ByteArray): ByteArray {
        val secretKey = getOrCreateSecretKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        val iv = cipher.iv ?: error("AES/GCM cipher returned null IV")
        require(iv.size in 1..255) { "Unexpected GCM IV length: ${iv.size}" }
        val ciphertext = cipher.doFinal(plainDek)
        val out = ByteArray(2 + iv.size + ciphertext.size)
        out[0] = BLOB_VERSION
        out[1] = iv.size.toByte()
        System.arraycopy(iv, 0, out, 2, iv.size)
        System.arraycopy(ciphertext, 0, out, 2 + iv.size, ciphertext.size)
        return out
    }

    override fun unwrap(wrappedBlob: ByteArray): KeyUnwrapResult {
        if (wrappedBlob.size <= 2 || wrappedBlob[0] != BLOB_VERSION) {
            return KeyUnwrapResult.PermanentInvalidation("Unsupported wrapped credential key envelope version")
        }
        val ivLen = wrappedBlob[1].toInt() and 0xFF
        if (ivLen !in 12..32 || wrappedBlob.size <= 2 + ivLen + 16) {
            return KeyUnwrapResult.PermanentInvalidation("Corrupted wrapped credential key envelope length")
        }
        val iv = wrappedBlob.copyOfRange(2, 2 + ivLen)
        val ciphertext = wrappedBlob.copyOfRange(2 + ivLen, wrappedBlob.size)

        val keyStore = try {
            KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        } catch (t: Throwable) {
            return KeyUnwrapResult.TransientFailure("AndroidKeyStore service temporarily unavailable", t)
        }

        val existsFirst = try {
            keyStore.containsAlias(keyAlias)
        } catch (t: Throwable) {
            return KeyUnwrapResult.TransientFailure("AndroidKeyStore alias query failed transiently", t)
        }
        if (!existsFirst) {
            // Re-probe a freshly loaded KeyStore instance before declaring permanent TEE reset (P2-B).
            val existsSecond = try {
                val freshKs = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
                freshKs.containsAlias(keyAlias)
            } catch (t: Throwable) {
                return KeyUnwrapResult.TransientFailure("AndroidKeyStore alias re-probe failed transiently", t)
            }
            if (!existsSecond) {
                return KeyUnwrapResult.PermanentInvalidation("AndroidKeyStore master key alias confirmed missing")
            }
        }

        val secretKey = try {
            keyStore.getKey(keyAlias, null) as? SecretKey
        } catch (e: UnrecoverableKeyException) {
            // Only classify as permanent when root cause explicitly indicates permanent invalidation (P2-B).
            return if (e.cause is KeyPermanentlyInvalidatedException) {
                KeyUnwrapResult.PermanentInvalidation("AndroidKeyStore key permanently invalidated")
            } else {
                KeyUnwrapResult.TransientFailure("AndroidKeyStore key temporarily unrecoverable", e)
            }
        } catch (t: Throwable) {
            return KeyUnwrapResult.TransientFailure("AndroidKeyStore key fetch failed transiently", t)
        } ?: return KeyUnwrapResult.TransientFailure("AndroidKeyStore returned null SecretKey transiently")

        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
            KeyUnwrapResult.Success(cipher.doFinal(ciphertext))
        } catch (e: KeyPermanentlyInvalidatedException) {
            KeyUnwrapResult.PermanentInvalidation("AndroidKeyStore key permanently invalidated")
        } catch (e: AEADBadTagException) {
            KeyUnwrapResult.PermanentInvalidation("Wrapped credential key GCM tag verification failed")
        } catch (e: BadPaddingException) {
            KeyUnwrapResult.PermanentInvalidation("Wrapped credential key padding verification failed")
        } catch (e: ProviderException) {
            KeyUnwrapResult.TransientFailure("AndroidKeyStore provider error during unwrap", e)
        } catch (e: KeyStoreException) {
            KeyUnwrapResult.TransientFailure("AndroidKeyStore keystore error during unwrap", e)
        } catch (t: Throwable) {
            KeyUnwrapResult.TransientFailure("Unexpected transient failure during credential key unwrap", t)
        }
    }

    override fun resetMasterKey() {
        runCatching {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (ks.containsAlias(keyAlias)) {
                ks.deleteEntry(keyAlias)
            }
        }
    }

    private fun loadExistingSecretKey(): SecretKey? {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return ks.getKey(keyAlias, null) as? SecretKey
    }

    private fun getOrCreateSecretKey(): SecretKey {
        loadExistingSecretKey()?.let { return it }
        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val DEFAULT_KEY_ALIAS = "frama_sqlite_cred_kek_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val BLOB_VERSION: Byte = 1
        const val GCM_TAG_BITS = 128
    }
}

/**
 * Manages a stable 32-byte master key (64-char hex) for encrypting persisted server credentials
 * in Rust Core's SQLite database with crash-safe two-phase protocols:
 * - **P1-A (Host-trusted seal)**: persists `.frama_cred_db_sealed` once Rust confirms encrypted DB
 *   open, forbidding fallback to legacy plaintext migration on future opens.
 * - **P1-B (Crash-safe rotation)**: binds `.frama_cred_rotation_pending` to the new DEK's SHA-256
 *   fingerprint BEFORE publishing the rotated key, and clears it ONLY inside [confirmDatabaseOpened]
 *   after Rust commits recovery — so an interrupted rotation recovers idempotently across restarts.
 * - **P1-C (Stage-verify-publish & dual-file recovery)**: fallback upgrades write to a unique staged
 *   temp file, read back and verify unwrap byte-for-byte BEFORE atomically publishing `wrappedFile`.
 *   If both files ever coexist after a crash, explicit dual-file recovery preserves any valid DEK
 *   instead of performing destructive rotation.
 * - **P1-02 / P2-01**: cross-instance directory lock, owner-only `0600` permission checks, and strict
 *   preservation of KEK + wrapped envelope on transient Keystore/I/O failures.
 */
internal class AndroidCredentialKeyProvider(
    private val storageDir: File,
    private val backend: CredentialKeyWrappingBackend = AndroidKeyStoreWrappingBackend(),
    private val random: SecureRandom = SecureRandom(),
    private val fileReader: (File) -> ByteArray = { it.readBytes() },
    private val logWarn: (String) -> Unit = { msg -> runCatching { Log.w(TAG, msg) } },
) {
    private val wrappedFile = File(storageDir, WRAPPED_KEY_FILE)
    private val fallbackFile = File(storageDir, FALLBACK_KEY_FILE)
    private val rotationPendingFile = File(storageDir, ROTATION_PENDING_FILE)
    private val sealedMarkerFile = File(storageDir, DB_SEALED_MARKER_FILE)

    fun getOrCreateKeyHex(): String = getOrCreateManagedKey().keyHex

    fun getOrCreateManagedKey(): ManagedCredentialKey = withDirectoryLock {
        getOrCreateLocked()
    }

    /**
     * Called strictly AFTER `EmbyCore.newWithManagedCredentialKey(...)` succeeds:
     * 1. Persists the host-trusted DB sealed marker (`.frama_cred_db_sealed`, P1-A).
     * 2. Clears `.frama_cred_rotation_pending` ONLY when its stored fingerprint matches this
     *    confirmed key generation (P1-B).
     */
    fun confirmDatabaseOpened(key: ManagedCredentialKey) = withDirectoryLock {
        if (!sealedMarkerFile.isFile) {
            writeAtomicPrivate(sealedMarkerFile, SEALED_MARKER_BYTES)
        }
        val pendingFp = readPendingRotationFingerprint()
        if (pendingFp != null && pendingFp == key.keyFingerprint) {
            wipeAndDeleteStrict(rotationPendingFile)
        }
    }

    private inline fun <T> withDirectoryLock(block: () -> T): T {
        storageDir.mkdirs()
        val lockKey = runCatching { storageDir.canonicalFile.absolutePath }.getOrDefault(storageDir.absolutePath)
        val dirLock = dirLocks.computeIfAbsent(lockKey) { Any() }
        return synchronized(dirLock, block)
    }

    private fun getOrCreateLocked(): ManagedCredentialKey {
        val expectSealed = sealedMarkerFile.isFile

        // 0. Dual-file coexistence recovery (e.g. crash right after publishing wrappedFile before
        //    deleting fallbackFile): NEVER rotate destructively while a valid DEK exists (P1-C).
        if (wrappedFile.isFile && fallbackFile.isFile) {
            return resolveDualFileCoexistence(expectSealed)
        }

        // 1. Fallback-only path (previous boot ran on broken TEE): keep DEK stable and upgrade
        //    via stage -> verify unwrap -> atomic publish -> delete fallback.
        if (fallbackFile.isFile && !wrappedFile.isFile) {
            val existingFallback = readBytesOrThrowTransient(fallbackFile, "fallback credential key")
            if (existingFallback.size == DEK_BYTES) {
                tryStageVerifyAndPublishKeystoreUpgrade(existingFallback)
                return buildManagedKey(existingFallback, expectSealed)
            }
            logWarn("Fallback credential key file has invalid length; rotating cleanly")
            wipeAndDeleteBestEffort(fallbackFile)
            return mintAndPersistFreshKey(isConfirmedRotation = true, expectSealed = expectSealed)
        }

        // 2. Primary path: unwrap existing Keystore-protected DEK.
        if (wrappedFile.isFile) {
            val blob = readBytesOrThrowTransient(wrappedFile, "wrapped credential key")
            val attempt = unwrapWithSingleTransientRetry(blob)
            return when (attempt) {
                is KeyUnwrapResult.Success -> {
                    if (attempt.dek.size == DEK_BYTES) {
                        buildManagedKey(attempt.dek, expectSealed)
                    } else {
                        logWarn("Unwrapped credential DEK length corrupted; rotating to a fresh master key")
                        backend.resetMasterKey()
                        wipeAndDeleteBestEffort(wrappedFile)
                        mintAndPersistFreshKey(isConfirmedRotation = true, expectSealed = expectSealed)
                    }
                }

                is KeyUnwrapResult.TransientFailure -> {
                    logWarn("AndroidKeyStore temporarily unavailable (${attempt.reason}); preserving key without rotation")
                    throw CredentialKeyAccessException(
                        "AndroidKeyStore temporarily unavailable: ${attempt.reason}",
                        attempt.cause,
                    )
                }

                is KeyUnwrapResult.PermanentInvalidation -> {
                    logWarn("AndroidKeyStore credential key permanently invalidated (${attempt.reason}); rotating to a fresh master key")
                    backend.resetMasterKey()
                    wipeAndDeleteBestEffort(wrappedFile)
                    mintAndPersistFreshKey(isConfirmedRotation = true, expectSealed = expectSealed)
                }
            }
        }

        // 3. Clean first boot: generate fresh 32-byte DEK.
        //    If sealedMarkerFile already exists while BOTH key files disappeared externally, treat as
        //    confirmed key-loss rotation so recovery remains explicit and bounded.
        return mintAndPersistFreshKey(isConfirmedRotation = expectSealed, expectSealed = expectSealed)
    }

    private sealed interface FileReadAttempt {
        data class Loaded(val bytes: ByteArray) : FileReadAttempt
        data class TransientIo(val cause: IOException) : FileReadAttempt
    }

    private fun readFilePreservingIoError(file: File): FileReadAttempt = try {
        FileReadAttempt.Loaded(fileReader(file))
    } catch (io: IOException) {
        FileReadAttempt.TransientIo(io)
    }

    private fun resolveDualFileCoexistence(expectSealed: Boolean): ManagedCredentialKey {
        val fallbackAttempt = readFilePreservingIoError(fallbackFile)
        val wrappedAttempt = readFilePreservingIoError(wrappedFile)

        val fallbackDek = (fallbackAttempt as? FileReadAttempt.Loaded)
            ?.bytes
            ?.takeIf { it.size == DEK_BYTES }

        var wrappedTransientCause: Throwable? = null
        var wrappedConfirmedCorrupt = false

        when (wrappedAttempt) {
            is FileReadAttempt.TransientIo -> {
                wrappedTransientCause = wrappedAttempt.cause
            }

            is FileReadAttempt.Loaded -> {
                when (val unwrap = unwrapWithSingleTransientRetry(wrappedAttempt.bytes)) {
                    is KeyUnwrapResult.Success -> {
                        if (unwrap.dek.size == DEK_BYTES) {
                            if (fallbackDek != null && fallbackDek.contentEquals(unwrap.dek)) {
                                // Interrupted right after atomic publish before removing fallbackFile.
                                wipeAndDeleteBestEffort(fallbackFile)
                            }
                            return buildManagedKey(unwrap.dek, expectSealed)
                        }
                        wrappedConfirmedCorrupt = true
                    }

                    is KeyUnwrapResult.TransientFailure -> {
                        wrappedTransientCause = unwrap.cause ?: IllegalStateException(unwrap.reason)
                    }

                    is KeyUnwrapResult.PermanentInvalidation -> {
                        wrappedConfirmedCorrupt = true
                    }
                }
            }
        }

        // If fallbackFile holds an intact 32-byte DEK, preserve it unconditionally without rotation!
        if (fallbackDek != null) {
            if (wrappedConfirmedCorrupt) {
                logWarn("Coexisting wrapped key envelope invalid; recovering from intact fallback DEK")
                wipeAndDeleteBestEffort(wrappedFile)
                tryStageVerifyAndPublishKeystoreUpgrade(fallbackDek)
            }
            // If wrappedFile only hit a transient I/O or Keystore outage, keep wrappedFile & KEK untouched!
            return buildManagedKey(fallbackDek, expectSealed)
        }

        // NEVER rotate or delete files if EITHER file experienced an unresolved transient I/O or Keystore error (P1-01)!
        if (fallbackAttempt is FileReadAttempt.TransientIo) {
            logWarn("Transient I/O failure reading coexisting fallback key; preserving both files and KEK without rotation")
            throw CredentialKeyAccessException(
                "Transient I/O failure reading coexisting fallback credential key",
                fallbackAttempt.cause,
            )
        }
        if (wrappedTransientCause != null) {
            logWarn("Transient failure reading/unwrapping coexisting wrapped key; preserving both files and KEK without rotation")
            throw CredentialKeyAccessException(
                "Transient failure accessing coexisting wrapped credential key",
                wrappedTransientCause,
            )
        }

        // Both files were actually read cleanly from disk and confirmed permanently unusable.
        logWarn("Both wrapped and fallback credential key files are confirmed corrupted; rotating to a fresh master key")
        backend.resetMasterKey()
        wipeAndDeleteBestEffort(wrappedFile)
        wipeAndDeleteBestEffort(fallbackFile)
        return mintAndPersistFreshKey(isConfirmedRotation = true, expectSealed = expectSealed)
    }

    /**
     * Stage -> verify byte-for-byte unwrap on staged temp file -> atomic move to `wrappedFile` ->
     * delete `fallbackFile` (P1-C). Never publishes an unverified `wrappedFile`.
     */
    private fun tryStageVerifyAndPublishKeystoreUpgrade(existingDek: ByteArray) {
        val wrapped = runCatching { backend.wrap(existingDek) }.getOrNull() ?: return
        val stagedTmp = try {
            File.createTempFile(".frama-cred-upgrade-", ".tmp", storageDir)
        } catch (_: IOException) {
            return
        }
        var published = false
        try {
            restrictPermissionsOwnerOnlyStrict(stagedTmp)
            FileOutputStream(stagedTmp).use { fos ->
                fos.write(wrapped)
                fos.fd.sync()
            }
            restrictPermissionsOwnerOnlyStrict(stagedTmp)

            // Verify unwrap directly from the staged file BEFORE touching official wrappedFile!
            val stagedBytes = stagedTmp.readBytes()
            val check = backend.unwrap(stagedBytes)
            if (check !is KeyUnwrapResult.Success || !check.dek.contentEquals(existingDek)) {
                logWarn("Staged Keystore upgrade unwrap verification failed; keeping fallback credential key intact")
                return
            }

            moveAtomically(stagedTmp, wrappedFile)
            published = true
            restrictPermissionsOwnerOnlyStrict(wrappedFile)
            if (!wrappedFile.isFile || wrappedFile.length() != wrapped.size.toLong()) {
                logWarn("Published wrapped key file size check failed; retaining fallback key")
                return
            }
            if (!wipeAndDeleteStrict(fallbackFile)) {
                logWarn("Published verified wrapped key; fallback key cleanup deferred to dual-file recovery")
            }
        } catch (_: Throwable) {
            logWarn("Keystore upgrade interrupted before completion; fallback credential key remains intact")
        } finally {
            if (!published) {
                wipeAndDeleteBestEffort(stagedTmp)
            }
        }
    }

    private fun mintAndPersistFreshKey(
        isConfirmedRotation: Boolean,
        expectSealed: Boolean,
    ): ManagedCredentialKey {
        val freshDek = ByteArray(DEK_BYTES).also { random.nextBytes(it) }
        val fingerprint = fingerprintOf(freshDek)

        // Two-phase rotation persistence (P1-B): persist generation-bound pending marker BEFORE
        // publishing the new DEK so a crash before Rust commits DB recovery recovers idempotently.
        if (isConfirmedRotation) {
            writeAtomicPrivate(rotationPendingFile, fingerprint.toByteArray(Charsets.UTF_8))
        }

        val wrapped = runCatching { backend.wrap(freshDek) }.getOrNull()
        if (wrapped != null) {
            writeAtomicPrivate(wrappedFile, wrapped)
            wipeAndDeleteBestEffort(fallbackFile)
        } else {
            logWarn("AndroidKeyStore unavailable on device; using app-private 0600 fallback credential key")
            writeAtomicPrivate(fallbackFile, freshDek)
        }
        return ManagedCredentialKey(
            keyHex = freshDek.toLowerHex(),
            keyRotated = isConfirmedRotation,
            expectSealed = expectSealed,
            keyFingerprint = fingerprint,
        )
    }

    private fun buildManagedKey(dek: ByteArray, expectSealed: Boolean): ManagedCredentialKey {
        val fp = fingerprintOf(dek)
        val pendingFp = readPendingRotationFingerprint()
        val rotationStillPending = if (pendingFp != null) {
            if (pendingFp == fp) {
                true
            } else {
                // Stale pending file from a superseded/aborted pre-publish step -> clean up safely.
                wipeAndDeleteBestEffort(rotationPendingFile)
                false
            }
        } else {
            false
        }
        return ManagedCredentialKey(
            keyHex = dek.toLowerHex(),
            keyRotated = rotationStillPending,
            expectSealed = expectSealed,
            keyFingerprint = fp,
        )
    }

    private fun unwrapWithSingleTransientRetry(blob: ByteArray): KeyUnwrapResult {
        val first = backend.unwrap(blob)
        return if (first is KeyUnwrapResult.TransientFailure) {
            backend.unwrap(blob)
        } else {
            first
        }
    }

    private fun readBytesOrThrowTransient(file: File, label: String): ByteArray = try {
        fileReader(file)
    } catch (io: IOException) {
        throw CredentialKeyAccessException(
            "Transient I/O failure reading $label; preserving existing key material",
            io,
        )
    }

    private fun readPendingRotationFingerprint(): String? {
        if (!rotationPendingFile.isFile) return null
        return runCatching {
            rotationPendingFile.readText(Charsets.UTF_8).trim().takeIf { it.length == 64 }
        }.getOrNull()
    }

    private fun fingerprintOf(dek: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(dek).toLowerHex()

    private fun writeAtomicPrivate(target: File, data: ByteArray) {
        val tmp = File.createTempFile(".frama-cred-", ".tmp", storageDir)
        var moved = false
        try {
            restrictPermissionsOwnerOnlyStrict(tmp)
            FileOutputStream(tmp).use { fos ->
                fos.write(data)
                fos.fd.sync()
            }
            restrictPermissionsOwnerOnlyStrict(tmp)
            moveAtomically(tmp, target)
            moved = true
            restrictPermissionsOwnerOnlyStrict(target)
            if (!target.isFile || target.length() != data.size.toLong()) {
                throw IOException("Atomic write verification failed for ${target.name}")
            }
        } finally {
            if (!moved) {
                wipeAndDeleteBestEffort(tmp)
            }
        }
    }

    private fun moveAtomically(src: File, dst: File) {
        try {
            Files.move(
                src.toPath(),
                dst.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                src.toPath(),
                dst.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    private fun restrictPermissionsOwnerOnlyStrict(file: File) {
        val posixApplied = runCatching {
            Files.setPosixFilePermissions(
                file.toPath(),
                EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            )
            val perms = Files.getPosixFilePermissions(file.toPath())
            perms == EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
        }.getOrDefault(false)
        if (posixApplied) return

        val cleared = file.setReadable(false, false) &&
            file.setWritable(false, false) &&
            file.setExecutable(false, false)
        val ownerSet = file.setReadable(true, true) && file.setWritable(true, true)
        if (!cleared || !ownerSet) {
            throw IOException("Failed to restrict owner-only permissions on ${file.name}")
        }
    }

    private fun wipeAndDeleteStrict(file: File): Boolean = runCatching {
        if (!file.exists()) return@runCatching true
        if (file.isFile) {
            val len = file.length().coerceIn(0L, 4096L).toInt()
            if (len > 0) {
                FileOutputStream(file).use { fos ->
                    fos.write(ByteArray(len))
                    fos.fd.sync()
                }
            }
        }
        file.delete() || !file.exists()
    }.getOrDefault(false)

    private fun wipeAndDeleteBestEffort(file: File) {
        wipeAndDeleteStrict(file)
    }

    private fun ByteArray.toLowerHex(): String {
        val chars = CharArray(size * 2)
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            chars[i * 2] = HEX_DIGITS[v ushr 4]
            chars[i * 2 + 1] = HEX_DIGITS[v and 0x0F]
        }
        return String(chars)
    }

    private companion object {
        const val TAG = "FramaCredKey"
        const val DEK_BYTES = 32
        const val WRAPPED_KEY_FILE = ".frama_cred_key.bin"
        const val FALLBACK_KEY_FILE = ".frama_cred_fallback.bin"
        const val ROTATION_PENDING_FILE = ".frama_cred_rotation_pending"
        const val DB_SEALED_MARKER_FILE = ".frama_cred_db_sealed"
        val SEALED_MARKER_BYTES = "sealed:v1\n".toByteArray(Charsets.UTF_8)
        val HEX_DIGITS = "0123456789abcdef".toCharArray()
        val dirLocks = ConcurrentHashMap<String, Any>()
    }
}
