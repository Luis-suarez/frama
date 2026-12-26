package io.github.luissuarez.frama.platform

import kotlin.test.Test
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AndroidAppUpdaterTest {

    private val certA = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    private val certB = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
    private val certC = "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc"

    @Test
    fun stagingApkUsesApkExtensionAndStaysIsolatedFromFinalInstallerTarget() {
        assertTrue(AndroidAppUpdater.STAGING_APK_FILENAME.endsWith(".apk"))
        assertTrue(AndroidAppUpdater.FINAL_APK_FILENAME.endsWith(".apk"))
        assertNotEquals(AndroidAppUpdater.STAGING_APK_FILENAME, AndroidAppUpdater.FINAL_APK_FILENAME)

        val gen1 = AndroidAppUpdater.stagingApkFilename(1L)
        val gen2 = AndroidAppUpdater.stagingApkFilename(2L)
        assertTrue(gen1.endsWith(".apk"))
        assertTrue(gen2.endsWith(".apk"))
        assertNotEquals(gen1, gen2)
        assertNotEquals(gen1, AndroidAppUpdater.FINAL_APK_FILENAME)
    }

    @Test
    fun verifyApkArchiveIdentityAcceptsMatchingSingleSignerAndValidRotationLineage() {
        assertNull(
            verifyApkArchiveIdentity(
                archivePackageName = "io.github.luissuarez.frama",
                expectedPackageName = "io.github.luissuarez.frama",
                archiveSigning = ApkSigningSet(currentSigners = setOf(certA)),
                installedSigning = ApkSigningSet(currentSigners = setOf(certA)),
            ),
        )

        // Valid single-signer rotation: incoming APK signed with certB proves lineage from installed certA.
        assertNull(
            verifyApkArchiveIdentity(
                archivePackageName = "io.github.luissuarez.frama",
                expectedPackageName = "io.github.luissuarez.frama",
                archiveSigning = ApkSigningSet(
                    currentSigners = setOf(certB),
                    lineageHistory = setOf(certA, certB),
                    hasMultipleSigners = false,
                ),
                installedSigning = ApkSigningSet(currentSigners = setOf(certA)),
            ),
        )
    }

    @Test
    fun verifyApkArchiveIdentityRejectsForeignPackageName() {
        val err = verifyApkArchiveIdentity(
            archivePackageName = "com.evil.spoofed.app",
            expectedPackageName = "io.github.luissuarez.frama",
            archiveSigning = ApkSigningSet(currentSigners = setOf(certA)),
            installedSigning = ApkSigningSet(currentSigners = setOf(certA)),
        )
        assertNotNull(err)
        assertTrue(err.contains("io.github.luissuarez.frama"))
    }

    @Test
    fun verifyApkArchiveIdentityFailsClosedWhenEitherSignerSetIsEmpty() {
        val missingInstalled = verifyApkArchiveIdentity(
            archivePackageName = "io.github.luissuarez.frama",
            expectedPackageName = "io.github.luissuarez.frama",
            archiveSigning = ApkSigningSet(currentSigners = setOf(certA)),
            installedSigning = ApkSigningSet(currentSigners = emptySet()),
        )
        assertNotNull(missingInstalled)
        assertTrue(missingInstalled.contains("签名证书"))

        val missingArchive = verifyApkArchiveIdentity(
            archivePackageName = "io.github.luissuarez.frama",
            expectedPackageName = "io.github.luissuarez.frama",
            archiveSigning = ApkSigningSet(currentSigners = emptySet()),
            installedSigning = ApkSigningSet(currentSigners = setOf(certA)),
        )
        assertNotNull(missingArchive)
        assertTrue(missingArchive.contains("签名证书"))
    }

    @Test
    fun verifyApkArchiveIdentityRequiresExactSetEqualityForMultiSignerApks() {
        assertNull(
            verifyApkArchiveIdentity(
                archivePackageName = "io.github.luissuarez.frama",
                expectedPackageName = "io.github.luissuarez.frama",
                archiveSigning = ApkSigningSet(currentSigners = setOf(certA, certB), hasMultipleSigners = true),
                installedSigning = ApkSigningSet(currentSigners = setOf(certA, certB), hasMultipleSigners = true),
            ),
        )

        // Partial overlap {A, B} vs {A, C} MUST be rejected.
        val partialOverlap = verifyApkArchiveIdentity(
            archivePackageName = "io.github.luissuarez.frama",
            expectedPackageName = "io.github.luissuarez.frama",
            archiveSigning = ApkSigningSet(currentSigners = setOf(certA, certC), hasMultipleSigners = true),
            installedSigning = ApkSigningSet(currentSigners = setOf(certA, certB), hasMultipleSigners = true),
        )
        assertNotNull(partialOverlap)
        assertTrue(partialOverlap.contains("签名证书"))

        // Mismatched single signer without lineage continuity MUST be rejected.
        val mismatchErr = verifyApkArchiveIdentity(
            archivePackageName = "io.github.luissuarez.frama",
            expectedPackageName = "io.github.luissuarez.frama",
            archiveSigning = ApkSigningSet(currentSigners = setOf(certB)),
            installedSigning = ApkSigningSet(currentSigners = setOf(certA)),
        )
        assertNotNull(mismatchErr)
        assertTrue(mismatchErr.contains("签名证书"))
    }
}
