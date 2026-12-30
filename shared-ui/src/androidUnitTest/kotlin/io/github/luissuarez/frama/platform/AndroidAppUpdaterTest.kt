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

    @Test
    fun verifyApkArchiveIdentityRejectsCrossFlavorTvMobileOverwrite() {
        // Mobile app receiving TV APK MUST be rejected even with identical package & signer.
        val tvOverMobile = verifyApkArchiveIdentity(
            archivePackageName = "io.github.luissuarez.frama",
            expectedPackageName = "io.github.luissuarez.frama",
            archiveSigning = ApkSigningSet(currentSigners = setOf(certA)),
            installedSigning = ApkSigningSet(currentSigners = setOf(certA)),
            archiveFlavor = "tv",
            installedFlavor = "mobile",
        )
        assertNotNull(tvOverMobile)
        assertTrue(tvOverMobile.contains("不匹配"))

        // TV app receiving Mobile APK MUST be rejected.
        val mobileOverTv = verifyApkArchiveIdentity(
            archivePackageName = "io.github.luissuarez.frama",
            expectedPackageName = "io.github.luissuarez.frama",
            archiveSigning = ApkSigningSet(currentSigners = setOf(certA)),
            installedSigning = ApkSigningSet(currentSigners = setOf(certA)),
            archiveFlavor = "mobile",
            installedFlavor = "tv",
        )
        assertNotNull(mobileOverTv)

        // Mobile app receiving legacy APK without flavor metadata MUST be rejected (prevents legacy TV overwrite).
        val legacyOverMobile = verifyApkArchiveIdentity(
            archivePackageName = "io.github.luissuarez.frama",
            expectedPackageName = "io.github.luissuarez.frama",
            archiveSigning = ApkSigningSet(currentSigners = setOf(certA)),
            installedSigning = ApkSigningSet(currentSigners = setOf(certA)),
            archiveFlavor = null,
            installedFlavor = "mobile",
        )
        assertNotNull(legacyOverMobile)
        assertTrue(legacyOverMobile.contains("形态不匹配"))

        // Same flavor passes cleanly.
        assertNull(
            verifyApkArchiveIdentity(
                archivePackageName = "io.github.luissuarez.frama",
                expectedPackageName = "io.github.luissuarez.frama",
                archiveSigning = ApkSigningSet(currentSigners = setOf(certA)),
                installedSigning = ApkSigningSet(currentSigners = setOf(certA)),
                archiveFlavor = "mobile",
                installedFlavor = "mobile",
            ),
        )
    }

    @Test
    fun whitelistMediaDataSourceConfinesFileUrisToOfflineAndSubtitleDirs() {
        val tempFilesDir = kotlin.io.path.createTempDirectory("frama-whitelist-test").toFile()
        try {
            val offlineDir = java.io.File(tempFilesDir, "offline_media").apply { mkdirs() }
            val subDir = java.io.File(tempFilesDir, "local_subtitles").apply { mkdirs() }
            val dbDir = java.io.File(tempFilesDir.parentFile, "databases").apply { mkdirs() }

            val okMovie = java.io.File(offlineDir, "clip.mkv").apply { writeText("ok") }
            val okSub = java.io.File(subDir, "sub.ass").apply { writeText("ok") }
            val indexJson = java.io.File(offlineDir, "index.json").apply { writeText("{}") }
            val indexBackup = java.io.File(offlineDir, "index.json.bak").apply { writeText("{}") }
            val sneakyDb = java.io.File(offlineDir, "shadow.db").apply { writeText("sqlite") }
            val sneakyKey = java.io.File(subDir, "secret.key").apply { writeText("key") }
            val noExtFile = java.io.File(offlineDir, "README").apply { writeText("plain") }
            val tempPart = java.io.File(subDir, "index.json.tmp").apply { writeText("{}") }
            val incompletePart = java.io.File(offlineDir, "downloading.media.part").apply { writeText("partial") }
            val secretDb = java.io.File(dbDir, "emby.db").apply { writeText("secret") }
            val escapeTraversal = java.io.File(offlineDir, "../databases/emby.db")

            val allowedRoots = listOf(offlineDir, subDir)
            assertTrue(
                io.github.luissuarez.frama.player.isAllowedWhitelistedLocalFilePath(
                    scheme = "file",
                    rawPath = okMovie.absolutePath,
                    allowedRoots = allowedRoots,
                ),
            )
            assertTrue(
                io.github.luissuarez.frama.player.isAllowedWhitelistedLocalFilePath(
                    scheme = "file",
                    rawPath = okSub.absolutePath,
                    allowedRoots = allowedRoots,
                ),
            )
            kotlin.test.assertFalse(
                io.github.luissuarez.frama.player.isAllowedWhitelistedLocalFilePath(
                    scheme = "file",
                    rawPath = indexJson.absolutePath,
                    allowedRoots = allowedRoots,
                ),
            )
            kotlin.test.assertFalse(
                io.github.luissuarez.frama.player.isAllowedWhitelistedLocalFilePath(
                    scheme = "file",
                    rawPath = indexBackup.absolutePath,
                    allowedRoots = allowedRoots,
                ),
            )
            kotlin.test.assertFalse(
                io.github.luissuarez.frama.player.isAllowedWhitelistedLocalFilePath(
                    scheme = "file",
                    rawPath = sneakyDb.absolutePath,
                    allowedRoots = allowedRoots,
                ),
            )
            kotlin.test.assertFalse(
                io.github.luissuarez.frama.player.isAllowedWhitelistedLocalFilePath(
                    scheme = "file",
                    rawPath = sneakyKey.absolutePath,
                    allowedRoots = allowedRoots,
                ),
            )
            kotlin.test.assertFalse(
                io.github.luissuarez.frama.player.isAllowedWhitelistedLocalFilePath(
                    scheme = "file",
                    rawPath = noExtFile.absolutePath,
                    allowedRoots = allowedRoots,
                ),
            )
            kotlin.test.assertFalse(
                io.github.luissuarez.frama.player.isAllowedWhitelistedLocalFilePath(
                    scheme = "file",
                    rawPath = tempPart.absolutePath,
                    allowedRoots = allowedRoots,
                ),
            )
            kotlin.test.assertFalse(
                io.github.luissuarez.frama.player.isAllowedWhitelistedLocalFilePath(
                    scheme = "file",
                    rawPath = incompletePart.absolutePath,
                    allowedRoots = allowedRoots,
                ),
            )
            kotlin.test.assertFalse(
                io.github.luissuarez.frama.player.isAllowedWhitelistedLocalFilePath(
                    scheme = "file",
                    rawPath = secretDb.absolutePath,
                    allowedRoots = allowedRoots,
                ),
            )
            kotlin.test.assertFalse(
                io.github.luissuarez.frama.player.isAllowedWhitelistedLocalFilePath(
                    scheme = "file",
                    rawPath = escapeTraversal.absolutePath,
                    allowedRoots = allowedRoots,
                ),
            )
            kotlin.test.assertFalse(
                io.github.luissuarez.frama.player.isAllowedWhitelistedLocalFilePath(
                    scheme = "content",
                    rawPath = okMovie.absolutePath,
                    allowedRoots = allowedRoots,
                ),
            )
        } finally {
            tempFilesDir.deleteRecursively()
        }
    }

    @Test
    fun otaDownloadUrlAllowsHttpsAndVerifiedPrivateLanHttpOnly() {
        assertTrue(isAllowedOtaDownloadUrl("https://github.com/Luis-suarez/frama/releases/download/v0.2.0/app.apk"))
        assertTrue(isAllowedOtaDownloadUrl("http://192.168.1.20:8080/frama-arm64-v8a.apk"))
        assertTrue(isAllowedOtaDownloadUrl("http://10.0.0.5:8080/update.apk"))
        assertTrue(isAllowedOtaDownloadUrl("http://100.64.0.12:8080/update.apk"))

        kotlin.test.assertFalse(isAllowedOtaDownloadUrl("http://example.com/frama.apk"))
        kotlin.test.assertFalse(isAllowedOtaDownloadUrl("http://8.8.8.8/frama.apk"))
        kotlin.test.assertFalse(isAllowedOtaDownloadUrl("http://100.100.100.200/latest/meta-data/"))
        kotlin.test.assertFalse(isAllowedOtaDownloadUrl("http://169.254.169.254/latest/meta-data/"))
        kotlin.test.assertFalse(isAllowedOtaDownloadUrl("http://user:pass@192.168.1.20:8080/app.apk"))
        kotlin.test.assertFalse(isAllowedOtaDownloadUrl("https://user:pass@github.com/frama.apk"))
        kotlin.test.assertFalse(isAllowedOtaDownloadUrl("https://100.100.100.200/meta"))
        kotlin.test.assertFalse(isAllowedOtaDownloadUrl("https://169.254.169.254/meta"))
        kotlin.test.assertFalse(isAllowedOtaDownloadUrl("https://[fe80::1]/meta"))
        kotlin.test.assertFalse(isAllowedOtaDownloadUrl("https://[fe90::1]/meta"))
        kotlin.test.assertFalse(isAllowedOtaDownloadUrl("https://[febf::abcd]/meta"))
        kotlin.test.assertFalse(isAllowedOtaDownloadUrl("https://[::ffff:169.254.169.254]/meta"))
        kotlin.test.assertFalse(isAllowedOtaDownloadUrl("https://[::ffff:100.100.100.200]/meta"))
        kotlin.test.assertFalse(isAllowedOtaDownloadUrl("https://[::ffff:a9fe:a9fe]/meta"))
        kotlin.test.assertFalse(isAllowedOtaDownloadUrl("https://[::ffff:6464:64c8]/meta"))
        kotlin.test.assertFalse(isAllowedOtaDownloadUrl("https://[0:0:0:0:0:ffff:a9fe:a9fe]/meta"))
        kotlin.test.assertFalse(isAllowedOtaDownloadUrl("https://[fd00:ec2::254]/latest/meta-data/"))
        kotlin.test.assertFalse(isAllowedOtaDownloadUrl("https://2852039166/meta"))
        // 2-part & 3-part POSIX inet_aton IPv4 shorthand, FQDN trailing dot, loopback, IPv4-compat IPv6, NAT64
        kotlin.test.assertFalse(isAllowedOtaDownloadUrl("https://169.254.43518/meta"))
        kotlin.test.assertFalse(isAllowedOtaDownloadUrl("https://169.16689662/meta"))
        kotlin.test.assertFalse(isAllowedOtaDownloadUrl("https://100.100.25800/meta"))
        kotlin.test.assertFalse(isAllowedOtaDownloadUrl("https://169.254.169.254./meta"))
        kotlin.test.assertFalse(isAllowedOtaDownloadUrl("https://127.0.0.1/meta"))
        kotlin.test.assertFalse(isAllowedOtaDownloadUrl("https://localhost/meta"))
        kotlin.test.assertFalse(isAllowedOtaDownloadUrl("https://sub.localhost/meta"))
        kotlin.test.assertFalse(isAllowedOtaDownloadUrl("https://[::1]/meta"))
        kotlin.test.assertFalse(isAllowedOtaDownloadUrl("https://[::a9fe:a9fe]/meta"))
        kotlin.test.assertFalse(isAllowedOtaDownloadUrl("https://[64:ff9b::a9fe:a9fe]/meta"))
        kotlin.test.assertFalse(isAllowedOtaDownloadUrl("https://[64:ff9b:1::169.254.169.254]/meta"))
        kotlin.test.assertFalse(isAllowedOtaDownloadUrl("file:///sdcard/app.apk"))
        // DNS resolution guard blocks resolved loopback / link-local / NAT64 addresses
        assertTrue(isBlockedOtaResolvedAddress(java.net.InetAddress.getByName("169.254.169.254")))
        assertTrue(isBlockedOtaResolvedAddress(java.net.InetAddress.getByName("127.0.0.1")))
        assertTrue(isBlockedOtaResolvedAddress(java.net.InetAddress.getByName("::1")))
        kotlin.test.assertFalse(isBlockedOtaResolvedAddress(java.net.InetAddress.getByName("1.1.1.1")))
        // Legitimate domain containing digits should NOT be falsely blocked by substring match
        assertTrue(isAllowedOtaDownloadUrl("https://release-169.254.example.com/frama.apk"))
    }

    @Test
    fun buildRebuildTrackSnapshotPreservesManualTrackAndExplicitOffAcrossHotRebuild() {
        val basePlan = io.github.luissuarez.frama.player.PlaybackPlan(
            itemId = "ep-1",
            title = "Test",
            streamUrl = "http://192.168.1.10/video.mkv",
            playSessionId = "s-1",
            mediaSourceId = "src-1",
        )
        val catalog = io.github.luissuarez.frama.player.TrackCatalog(
            audioTracks = listOf(
                io.github.luissuarez.frama.player.TrackInfo(
                    id = "0:0",
                    label = "国语 AC3",
                    language = "zh",
                    codec = "audio/ac3",
                    isSelected = false,
                    streamIndex = 0,
                ),
                io.github.luissuarez.frama.player.TrackInfo(
                    id = "1:0",
                    label = "英语 DTS",
                    language = "en",
                    codec = "audio/vnd.dts",
                    isSelected = true,
                    streamIndex = 1,
                ),
            ),
            subtitleTracks = listOf(
                io.github.luissuarez.frama.player.TrackInfo(
                    id = "2:0",
                    label = "内封简中 ASS",
                    language = "zh",
                    codec = "text/x-ssa",
                    isSelected = false,
                    streamIndex = 2,
                    formatId = "0:2",
                    isAssSubtitle = true,
                ),
                io.github.luissuarez.frama.player.TrackInfo(
                    id = "3:0",
                    label = "外挂双语 ASS",
                    language = "und",
                    codec = "text/x-ssa",
                    isSelected = true,
                    streamIndex = 3,
                    formatId = "1:local-42",
                    isAssSubtitle = true,
                ),
            ),
        )
        val snappedTrack = io.github.luissuarez.frama.player.buildRebuildTrackSnapshotPlan(
            plan = basePlan,
            catalog = catalog,
            isTextTrackDisabled = false,
        )
        kotlin.test.assertEquals("en", snappedTrack.rememberedSelection?.audioLanguage)
        kotlin.test.assertEquals(1, snappedTrack.rememberedSelection?.audioTrackIndex)
        kotlin.test.assertEquals("track", snappedTrack.rememberedSelection?.subtitleMode)
        kotlin.test.assertEquals("local-42", snappedTrack.rememberedSelection?.subtitleExternalId)

        val snappedOff = io.github.luissuarez.frama.player.buildRebuildTrackSnapshotPlan(
            plan = basePlan,
            catalog = catalog.copy(
                subtitleTracks = catalog.subtitleTracks.map { it.copy(isSelected = false) },
            ),
            isTextTrackDisabled = true,
        )
        kotlin.test.assertEquals("off", snappedOff.rememberedSelection?.subtitleMode)
        assertNull(snappedOff.rememberedSelection?.subtitleExternalId)
    }
}
