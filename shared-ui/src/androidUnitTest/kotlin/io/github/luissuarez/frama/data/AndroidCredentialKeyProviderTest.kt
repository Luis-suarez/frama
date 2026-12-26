package io.github.luissuarez.frama.data

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.security.GeneralSecurityException
import java.util.EnumSet
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class AndroidCredentialKeyProviderTest {

    private class FakeWrappingBackend(
        var keyVersion: Byte = 1,
        var failWrap: Boolean = false,
        var transientUnwrapFailuresRemaining: Int = 0,
        var failUnwrapPermanently: Boolean = false,
    ) : CredentialKeyWrappingBackend {
        var resetCalls = 0
        var unwrapCalls = 0

        override fun wrap(plainDek: ByteArray): ByteArray {
            if (failWrap) throw GeneralSecurityException("Simulated TEE unavailable")
            val out = ByteArray(1 + plainDek.size)
            out[0] = keyVersion
            for (i in plainDek.indices) {
                out[1 + i] = (plainDek[i].toInt() xor keyVersion.toInt()).toByte()
            }
            return out
        }

        override fun unwrap(wrappedBlob: ByteArray): KeyUnwrapResult {
            unwrapCalls++
            if (transientUnwrapFailuresRemaining > 0) {
                transientUnwrapFailuresRemaining--
                return KeyUnwrapResult.TransientFailure("Simulated temporary binder outage")
            }
            if (failUnwrapPermanently || wrappedBlob.isEmpty() || wrappedBlob[0] != keyVersion) {
                return KeyUnwrapResult.PermanentInvalidation("Simulated KEK wipe or tag mismatch")
            }
            val out = ByteArray(wrappedBlob.size - 1)
            for (i in out.indices) {
                out[i] = (wrappedBlob[1 + i].toInt() xor keyVersion.toInt()).toByte()
            }
            return KeyUnwrapResult.Success(out)
        }

        override fun resetMasterKey() {
            resetCalls++
            keyVersion = (keyVersion + 1).toByte()
        }
    }

    private fun newTempDir(): File = Files.createTempDirectory("frama-cred-key-test").toFile()

    @Test
    fun primaryPathCreatesStable64HexKeyAndPersistsSealedMarkerAfterConfirmation() {
        val dir = newTempDir()
        try {
            val backend = FakeWrappingBackend(keyVersion = 7)
            val provider = AndroidCredentialKeyProvider(dir, backend = backend, logWarn = {})
            val first = provider.getOrCreateManagedKey()
            assertEquals(64, first.keyHex.length)
            assertFalse(first.keyRotated)
            assertFalse(first.expectSealed)
            assertTrue(first.keyHex.all { it in '0'..'9' || it in 'a'..'f' })
            val wrappedFile = File(dir, ".frama_cred_key.bin")
            assertTrue(wrappedFile.isFile)
            assertFalse(File(dir, ".frama_cred_fallback.bin").isFile)
            val perms = Files.getPosixFilePermissions(wrappedFile.toPath())
            assertEquals(EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), perms)

            // Confirming Rust DB open seals the directory for all future launches (P1-A).
            provider.confirmDatabaseOpened(first)
            assertTrue(File(dir, ".frama_cred_db_sealed").isFile)

            val second = AndroidCredentialKeyProvider(dir, backend = backend, logWarn = {})
                .getOrCreateManagedKey()
            assertEquals(first.keyHex, second.keyHex)
            assertFalse(second.keyRotated)
            assertTrue(second.expectSealed)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun transientKeystoreFailurePreservesWrappedKeyAndKekWithoutRotating() {
        val dir = newTempDir()
        try {
            val backend = FakeWrappingBackend(keyVersion = 5)
            val provider = AndroidCredentialKeyProvider(dir, backend = backend, logWarn = {})
            val original = provider.getOrCreateManagedKey()
            provider.confirmDatabaseOpened(original)
            val wrappedFile = File(dir, ".frama_cred_key.bin")
            val originalEnvelopeBytes = wrappedFile.readBytes()

            backend.transientUnwrapFailuresRemaining = 2
            assertFailsWith<CredentialKeyAccessException> {
                AndroidCredentialKeyProvider(dir, backend = backend, logWarn = {})
                    .getOrCreateManagedKey()
            }
            assertEquals(0, backend.resetCalls)
            assertTrue(wrappedFile.isFile)
            assertTrue(originalEnvelopeBytes.contentEquals(wrappedFile.readBytes()))

            val recovered = AndroidCredentialKeyProvider(dir, backend = backend, logWarn = {})
                .getOrCreateManagedKey()
            assertEquals(original.keyHex, recovered.keyHex)
            assertFalse(recovered.keyRotated)
            assertEquals(0, backend.resetCalls)

            backend.transientUnwrapFailuresRemaining = 1
            val retried = AndroidCredentialKeyProvider(dir, backend = backend, logWarn = {})
                .getOrCreateManagedKey()
            assertEquals(original.keyHex, retried.keyHex)
            assertFalse(retried.keyRotated)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun crashAfterRotationPublishKeepsKeyRotatedPendingUntilDbRecoveryConfirms() {
        val dir = newTempDir()
        try {
            val backend = FakeWrappingBackend(keyVersion = 1)
            val p1 = AndroidCredentialKeyProvider(dir, backend = backend, logWarn = {})
            val oldKey = p1.getOrCreateManagedKey()
            p1.confirmDatabaseOpened(oldKey)

            // Permanent KEK wipe -> provider rotates key and persists generation-bound pending marker (P1-B).
            backend.keyVersion = 9
            val rotated = AndroidCredentialKeyProvider(dir, backend = backend, logWarn = {})
                .getOrCreateManagedKey()
            assertTrue(rotated.keyRotated)
            assertTrue(rotated.expectSealed)
            assertNotEquals(oldKey.keyHex, rotated.keyHex)
            assertTrue(File(dir, ".frama_cred_rotation_pending").isFile)

            // SIMULATE PROCESS CRASH BEFORE `confirmDatabaseOpened(rotated)` (Rust DB recovery never committed!).
            // On next launch, same rotated DEK is unwrapped and MUST STILL report keyRotated = true!
            val restartBeforeCommit = AndroidCredentialKeyProvider(dir, backend = backend, logWarn = {})
                .getOrCreateManagedKey()
            assertEquals(rotated.keyHex, restartBeforeCommit.keyHex)
            assertTrue(
                restartBeforeCommit.keyRotated,
                "Interrupted rotation before Rust DB commit MUST keep keyRotated=true across restarts",
            )

            // Now Rust DB recovery succeeds and calls confirmDatabaseOpened -> clears pending marker!
            AndroidCredentialKeyProvider(dir, backend = backend, logWarn = {})
                .confirmDatabaseOpened(restartBeforeCommit)
            assertFalse(File(dir, ".frama_cred_rotation_pending").isFile)

            // Subsequent steady-state boot now reports keyRotated = false.
            val steady = AndroidCredentialKeyProvider(dir, backend = backend, logWarn = {})
                .getOrCreateManagedKey()
            assertEquals(rotated.keyHex, steady.keyHex)
            assertFalse(steady.keyRotated)
            assertTrue(steady.expectSealed)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun interruptedFallbackUpgradeAndDualFileCoexistenceAlwaysPreserveValidDek() {
        val dir = newTempDir()
        try {
            val brokenBackend = FakeWrappingBackend(failWrap = true)
            val p1 = AndroidCredentialKeyProvider(dir, backend = brokenBackend, logWarn = {})
            val original = p1.getOrCreateManagedKey()
            p1.confirmDatabaseOpened(original)
            val fallbackFile = File(dir, ".frama_cred_fallback.bin")
            val wrappedFile = File(dir, ".frama_cred_key.bin")
            assertTrue(fallbackFile.isFile)
            assertFalse(wrappedFile.isFile)

            // Case 1: wrap succeeds but staged unwrap verification fails -> NEVER touches wrappedFile or deletes fallback!
            val halfBroken = FakeWrappingBackend(failWrap = false, failUnwrapPermanently = true)
            val kHalf = AndroidCredentialKeyProvider(dir, backend = halfBroken, logWarn = {})
                .getOrCreateManagedKey()
            assertEquals(original.keyHex, kHalf.keyHex)
            assertFalse(kHalf.keyRotated)
            assertTrue(fallbackFile.isFile)
            assertFalse(wrappedFile.isFile)

            // Case 2: Simulate crash leaving a corrupted wrappedFile coexisting alongside intact fallbackFile (P1-C).
            wrappedFile.writeBytes(byteArrayOf(0x01, 0x02, 0x03))
            val healthy = FakeWrappingBackend(keyVersion = 4, failWrap = false)
            val recovered = AndroidCredentialKeyProvider(dir, backend = healthy, logWarn = {})
                .getOrCreateManagedKey()
            assertEquals(original.keyHex, recovered.keyHex, "Intact fallback DEK MUST be preserved over bad wrappedFile")
            assertFalse(recovered.keyRotated)
            assertEquals(0, healthy.resetCalls)
            assertTrue(wrappedFile.isFile)
            assertFalse(fallbackFile.isFile)

            // Case 3: Subsequent boot reads straight from the verified Keystore wrapped envelope.
            val steady = AndroidCredentialKeyProvider(dir, backend = healthy, logWarn = {})
                .getOrCreateManagedKey()
            assertEquals(original.keyHex, steady.keyHex)
            assertFalse(steady.keyRotated)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun dualFileCoexistenceTransientIoErrorPreservesBothFilesKekAndDekWithoutRotating() {
        val dir = newTempDir()
        try {
            val brokenBackend = FakeWrappingBackend(failWrap = true)
            val p1 = AndroidCredentialKeyProvider(dir, backend = brokenBackend, logWarn = {})
            val original = p1.getOrCreateManagedKey()
            p1.confirmDatabaseOpened(original)

            val fallbackFile = File(dir, ".frama_cred_fallback.bin")
            val wrappedFile = File(dir, ".frama_cred_key.bin")
            val originalFallbackBytes = fallbackFile.readBytes()
            // Corrupt wrappedFile while fallbackFile still holds the real DEK, then inject transient IOException on fallback read (P1-01).
            wrappedFile.writeBytes(byteArrayOf(0x01, 0x02, 0x03))
            val healthy = FakeWrappingBackend(keyVersion = 4, failWrap = false)

            assertFailsWith<CredentialKeyAccessException> {
                AndroidCredentialKeyProvider(
                    storageDir = dir,
                    backend = healthy,
                    fileReader = { f ->
                        if (f.name == ".frama_cred_fallback.bin") {
                            throw IOException("Simulated transient EIO reading fallback key")
                        }
                        f.readBytes()
                    },
                    logWarn = {},
                ).getOrCreateManagedKey()
            }

            // KEK MUST NOT be reset, neither file deleted, and original fallback DEK bytes untouched!
            assertEquals(0, healthy.resetCalls)
            assertTrue(fallbackFile.isFile)
            assertTrue(wrappedFile.isFile)
            assertTrue(originalFallbackBytes.contentEquals(fallbackFile.readBytes()))
            assertFalse(File(dir, ".frama_cred_rotation_pending").isFile)

            // Once transient I/O clears, the exact original DEK is recovered with keyRotated = false!
            val recovered = AndroidCredentialKeyProvider(dir, backend = healthy, logWarn = {})
                .getOrCreateManagedKey()
            assertEquals(original.keyHex, recovered.keyHex)
            assertFalse(recovered.keyRotated)
            assertEquals(0, healthy.resetCalls)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun concurrentProviderInstancesOnSameDirectoryConvergeToSingleStableKey() {
        val dir = newTempDir()
        val pool = Executors.newFixedThreadPool(8)
        try {
            val backend = FakeWrappingBackend(keyVersion = 4)
            val tasks = List(16) {
                Callable {
                    AndroidCredentialKeyProvider(dir, backend = backend, logWarn = {})
                        .getOrCreateManagedKey()
                }
            }
            val results = pool.invokeAll(tasks).map { it.get() }
            val distinctKeys = results.map { it.keyHex }.toSet()
            assertEquals(1, distinctKeys.size, "Concurrent providers must converge to one DEK")
            assertTrue(results.none { it.keyRotated })
        } finally {
            pool.shutdownNow()
            dir.deleteRecursively()
        }
    }
}
