package io.github.luissuarez.frama.data

import kotlinx.coroutines.runBlocking
import uniffi.emby_core.AppPreferences
import uniffi.emby_core.CoreException
import uniffi.emby_core.DeviceInfo
import uniffi.emby_core.EmbyCore
import uniffi.emby_core.PlaybackFailureCategory
import uniffi.emby_core.PlaybackFailureSampleInput
import uniffi.emby_core.ServerKind
import uniffi.emby_core.coreVersion
import uniffi.emby_core.getBackendCapabilities
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * L2 real Rust <-> UniFFI <-> Kotlin JNA runtime contract test.
 *
 * Loads the real host-compiled `libemby_core.{so,dylib,dll}` via JNA and exercises live FFI
 * serialization, async Tokio dispatch, WAL DB actor persistence, credential encryption key
 * validation, encrypted config transfer, and typed `CoreException` error mapping.
 *
 * In CI (and when `-Dframa.requireNativeJnaTest=true` is passed), missing host native libs
 * fail the test hard so binding/ABI drift can never silently pass.
 */
class RustJnaRuntimeContractTest {

    private fun findHostNativeLib(): File? {
        val dirPath = System.getProperty("frama.nativeLibDir") ?: return null
        val dir = File(dirPath)
        if (!dir.isDirectory) return null
        return listOf("libemby_core.dylib", "libemby_core.so", "emby_core.dll")
            .map { File(dir, it) }
            .firstOrNull { it.isFile && it.length() > 0L }
    }

    private fun requireNativeLibOrSkip(): Boolean {
        val found = findHostNativeLib()
        if (found != null) return true
        val strict = System.getProperty("frama.requireNativeJnaTest")?.equals("true", ignoreCase = true) == true
        if (strict) {
            fail(
                "Host native libemby_core not found in '${System.getProperty("frama.nativeLibDir")}' " +
                    "while frama.requireNativeJnaTest=true. Build it via `cargo build --manifest-path core/Cargo.toml -p emby-core --lib`.",
            )
        }
        println("SKIP RustJnaRuntimeContractTest: host libemby_core not built locally.")
        return false
    }

    @Test
    fun realJnaHostLibraryExecutesCoreVersionCapabilitiesProfilesCryptoAndTransfer() = runBlocking {
        if (!requireNativeLibOrSkip()) return@runBlocking

        // 1. Top-level UniFFI functions over real JNA (allow SemVer pre-release suffixes like 0.2.0-rc.1)
        val ver = coreVersion()
        assertTrue(
            ver.matches(Regex("""\d+\.\d+\.\d+(-[0-9A-Za-z.]+)?""")),
            "Unexpected coreVersion over JNA: $ver",
        )

        val embyCaps = getBackendCapabilities(ServerKind.EMBY)
        assertTrue(embyCaps.supportsFavoriteToggle)
        assertTrue(embyCaps.supportsRemoteSubtitleSearch)
        assertFalse(embyCaps.supportsPinAuth)

        val plexCaps = getBackendCapabilities(ServerKind.PLEX)
        assertTrue(plexCaps.supportsPinAuth)
        assertFalse(plexCaps.supportsRemoteSubtitleSearch)

        val fnosCaps = getBackendCapabilities(ServerKind.FN_OS)
        assertTrue(fnosCaps.supportsFavoriteToggle)
        assertFalse(fnosCaps.supportsRemoteSubtitleSearch)

        val tmpDir = Files.createTempDirectory("frama-jna-l2-test").toFile()
        try {
            val devInfo = DeviceInfo(
                clientName = "Frama",
                deviceName = "HostJnaTest",
                deviceId = "dev-jna-l2",
                appVersion = ver,
            )

            // 2. Invalid or blank encryption key MUST map to typed CoreException without echoing input
            val badEx = assertFailsWith<CoreException.InvalidInput> {
                EmbyCore.newWithCredentialKey(
                    dataDir = tmpDir.absolutePath,
                    deviceInfo = devInfo,
                    credentialKeyHex = "INVALID_KEY_SENTINEL_1234",
                )
            }
            assertFalse(
                badEx.detail.contains("INVALID_KEY_SENTINEL_1234"),
                "Invalid credential key error must never echo input secret",
            )
            assertFailsWith<CoreException.InvalidInput> {
                EmbyCore.newWithCredentialKey(
                    dataDir = tmpDir.absolutePath,
                    deviceInfo = devInfo,
                    credentialKeyHex = "   ",
                )
            }

            // 3. Valid 64-hex key initializes WAL single-writer DB actor + credential cipher
            val keyHex = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
            val core = EmbyCore.newWithManagedCredentialKey(
                dataDir = tmpDir.absolutePath,
                deviceInfo = devInfo,
                credentialKeyHex = keyHex,
                keyRotated = false,
                expectSealed = false,
            )
            try {
                val initialProfiles = core.listProfiles()
                assertEquals(1, initialProfiles.size)
                assertTrue(initialProfiles[0].isActive)

                // 4. Async Tokio + DB Actor profile creation, preferences roundtrip, and encrypted export/import
                val kids = core.createProfile("儿童观影")
                assertEquals("儿童观影", kids.name)
                assertEquals(2, core.listProfiles().size)

                core.switchProfile(kids.id)
                val savedPrefs = core.saveAppPreferences(
                    AppPreferences(
                        defaultBufferPreset = "high_bitrate",
                        autoPlayNextEpisode = false,
                        autoSkipIntro = false,
                        subtitleScale = 1.32f,
                        subtitleBottomPadding = 0.12f,
                        subtitleStylePreset = "yellow_outline",
                        enableAssLibass = true,
                        enableLocalMediaRelay = true,
                        enableAutoFrameRate = true,
                        updateSourceUrl = null,
                        autoCheckUpdate = false,
                    ),
                )
                assertEquals("high_bitrate", savedPrefs.defaultBufferPreset)
                assertTrue(savedPrefs.enableAutoFrameRate)
                assertFalse(savedPrefs.autoCheckUpdate)
                core.dismissAppUpdate("v0.1.1")
                assertEquals(null, core.checkAppUpdateAuto("0.1.0", "armeabi-v7a"))
                val loadedPrefs = core.getAppPreferences()
                assertEquals("high_bitrate", loadedPrefs.defaultBufferPreset)
                assertFalse(loadedPrefs.autoPlayNextEpisode)
                assertTrue(loadedPrefs.enableAutoFrameRate)
                assertEquals("yellow_outline", loadedPrefs.subtitleStylePreset)

                val bundle = core.exportEncryptedConfig("frama-jna-pass-2026")
                assertTrue(bundle.startsWith("FRAMA-CFG-V1:"))

                // Switch back to default profile and import pure config over live JNA
                core.switchProfile(initialProfiles[0].id)
                val report = core.importEncryptedConfig(bundle, "frama-jna-pass-2026")
                assertEquals("儿童观影", report.sourceProfileName)
                assertTrue(report.preferencesApplied)
                val importedPrefs = core.getAppPreferences()
                assertEquals("high_bitrate", importedPrefs.defaultBufferPreset)
                assertTrue(importedPrefs.enableAutoFrameRate)

                assertEquals(0u, core.getOfflineQueueCount())
                assertTrue(core.listServers().isEmpty())

                // 5. Playback failure diagnostics roundtrip & strict allowlist rejection over live JNA
                val diagAfterRecord = core.recordPlaybackFailureSample(
                    PlaybackFailureSampleInput(
                        category = PlaybackFailureCategory.DECODER_UNSUPPORTED,
                        errorCode = "ERROR_CODE_DECODING_FAILED",
                        videoCodec = "video/hevc",
                        audioCodec = "https://leak.example.com/audio?api_key=SECRET",
                        container = "private/movie.mkv",
                        hdrFormat = "HDR10",
                        deviceAbi = "armeabi-v7a",
                        memoryTier = "low_32bit",
                        androidSdk = 29u,
                        usedLocalRelay = true,
                        assLibassEnabled = true,
                        autoFrameRateEnabled = true,
                    ),
                )
                assertEquals(1u, diagAfterRecord.totalSamples)
                assertEquals(100u, diagAfterRecord.libmpvThreshold)
                assertFalse(diagAfterRecord.thresholdReached)
                assertEquals(null, diagAfterRecord.recentSamples.first().audioCodec)
                assertEquals(null, diagAfterRecord.recentSamples.first().container)
                assertEquals("video/hevc", diagAfterRecord.recentSamples.first().videoCodec)

                // Adversarial hostnames & IPv4 strings MUST be rejected by strict finite allowlist.
                val diagAdv = core.recordPlaybackFailureSample(
                    PlaybackFailureSampleInput(
                        category = PlaybackFailureCategory.NETWORK_HTTP,
                        errorCode = "media.example.com",
                        videoCodec = "192.168.1.100",
                        audioCodec = "unknown_codec_xyz",
                        container = "A".repeat(64),
                        hdrFormat = "片名_HDR10",
                        deviceAbi = "arm64-v8a",
                        memoryTier = "standard",
                        androidSdk = 30u,
                        usedLocalRelay = false,
                        assLibassEnabled = false,
                        autoFrameRateEnabled = false,
                    ),
                )
                assertEquals(2u, diagAdv.totalSamples)
                assertEquals("UNKNOWN_ERROR", diagAdv.recentSamples.first().errorCode)
                assertEquals(null, diagAdv.recentSamples.first().videoCodec)
                assertEquals(null, diagAdv.recentSamples.first().audioCodec)
                assertEquals(null, diagAdv.recentSamples.first().container)
                assertEquals(null, diagAdv.recentSamples.first().hdrFormat)
                assertEquals(2u, core.clearPlaybackFailureSamples())
                assertEquals(0u, core.getPlaybackDiagnosticsSummary().totalSamples)

                // 6. Domain error mapping check over live JNA (including Phase-1 proxy validation)
                assertFailsWith<CoreException.InvalidInput> {
                    core.deleteProfile("non-existent-profile-id")
                }
                assertFailsWith<CoreException.InvalidInput> {
                    core.updateServerProxy("non-existent-server", "socks5://192.168.1.10:7890")
                }
                assertFailsWith<CoreException.InvalidInput> {
                    core.testServerProxy("non-existent-server", "http://192.168.1.10:7890")
                }
            } finally {
                core.close()
            }

            assertTrue(File(tmpDir, "frama.sqlite3").isFile, "SQLite DB file must be persisted on disk")
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
