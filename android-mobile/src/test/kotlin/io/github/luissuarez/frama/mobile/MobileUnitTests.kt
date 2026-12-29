package io.github.luissuarez.frama.mobile

import io.github.luissuarez.frama.domain.OfflineDownloadRecord
import io.github.luissuarez.frama.domain.OfflineDownloadStatus
import io.github.luissuarez.frama.domain.ServerKind
import io.github.luissuarez.frama.domain.offlineIsolationKey
import io.github.luissuarez.frama.mobile.platform.LanServerDiscoveryManager
import io.github.luissuarez.frama.mobile.platform.LocalSubtitleStore
import io.github.luissuarez.frama.mobile.platform.MobileOfflineDownloadManager
import io.github.luissuarez.frama.mobile.ui.MobileTokens
import io.github.luissuarez.frama.mobile.ui.ParentalGateAction
import io.github.luissuarez.frama.mobile.ui.ParentalGateState
import io.github.luissuarez.frama.mobile.ui.formatDurationBadge
import io.github.luissuarez.frama.mobile.ui.formatMobileTimeMs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MobileUnitTests {

    @Test
    fun udpDiscoveryRejectsSpoofedPublicSenderOrLateralLanRedirectAndFormatsIpv6() {
        val good = LanServerDiscoveryManager.parseUdpDiscoveryPayload(
            rawJson = """{"Name":"Study Emby","Address":"http://192.168.1.20:8096"}""",
            verifiedSenderIp = "192.168.1.20",
        )
        assertNotNull(good)
        assertEquals(ServerKind.EMBY, good.serverKind)
        assertEquals("http://192.168.1.20:8096", good.url)

        // Malicious JSON pointing to public IP MUST fall back to verified private sender IP.
        val poisonedAddress = LanServerDiscoveryManager.parseUdpDiscoveryPayload(
            rawJson = """{"Name":"Jellyfin Home","Address":"http://8.8.8.8:8096"}""",
            verifiedSenderIp = "10.0.0.15",
        )
        assertNotNull(poisonedAddress)
        assertEquals(ServerKind.JELLYFIN, poisonedAddress.serverKind)
        assertEquals("http://10.0.0.15:8096", poisonedAddress.url)

        // Lateral LAN spoof: sender 192.168.1.20 claiming another LAN IP 192.168.1.99 MUST anchor to sender IP.
        val lateralSpoof = LanServerDiscoveryManager.parseUdpDiscoveryPayload(
            rawJson = """{"Name":"Spoofed NAS","Address":"https://192.168.1.99:8920"}""",
            verifiedSenderIp = "192.168.1.20",
        )
        assertNotNull(lateralSpoof)
        assertEquals("https://192.168.1.20:8920", lateralSpoof.url)

        // Private ULA IPv6 sender MUST wrap host in RFC 3986 brackets.
        val ipv6Sender = LanServerDiscoveryManager.parseUdpDiscoveryPayload(
            rawJson = """{"Name":"IPv6 Emby","Address":"http://[fd12:3456::1]:8096"}""",
            verifiedSenderIp = "fd12:3456::1",
        )
        assertNotNull(ipv6Sender)
        assertEquals("http://[fd12:3456::1]:8096", ipv6Sender.url)

        // Packet from public IP MUST be dropped completely.
        val publicSender = LanServerDiscoveryManager.parseUdpDiscoveryPayload(
            rawJson = """{"Name":"Evil","Address":"http://192.168.1.20:8096"}""",
            verifiedSenderIp = "1.1.1.1",
        )
        assertNull(publicSender)
    }

    @Test
    fun localSubtitleLanguageInferenceRecognizesCommonTags() {
        assertEquals("chi", LocalSubtitleStore.inferSubtitleLanguage("episode01.chs.ass"))
        assertEquals("chi", LocalSubtitleStore.inferSubtitleLanguage("星环边缘.简英双语"))
        assertEquals("eng", LocalSubtitleStore.inferSubtitleLanguage("movie.eng.srt"))
        assertEquals("jpn", LocalSubtitleStore.inferSubtitleLanguage("anime.jpn.ass"))
        assertEquals("und", LocalSubtitleStore.inferSubtitleLanguage("subtitle_track_1"))
    }

    @Test
    fun offlineRecordPreservesLastPositionAndMatchesEpisodeIsolationKey() {
        val key = offlineIsolationKey("personal", "srv-1", "neon-rain", "neon-s1e2")
        val rec = OfflineDownloadRecord(
            key = key,
            profileId = "personal",
            serverId = "srv-1",
            itemId = "neon-rain",
            episodeId = "neon-s1e2",
            mediaSourceId = "src-1",
            title = "雨夜回声",
            subtitle = "S1E2 · 霓虹回廊",
            posterUrl = null,
            localFilePath = "/tmp/offline_media/clip.mkv",
            status = OfflineDownloadStatus.COMPLETED,
            lastPositionMs = 24_500L,
        )
        assertEquals(24_500L, rec.lastPositionMs)
        assertEquals("neon-rain", rec.itemId)
        assertEquals("neon-s1e2", rec.episodeId)
        assertEquals(key, offlineIsolationKey(rec.profileId, rec.serverId, rec.itemId, rec.episodeId))
    }

    @Test
    fun parentalGateComputesExactArithmeticAnswer() {
        val gate = ParentalGateState(
            leftOperand = 7,
            rightOperand = 8,
            action = ParentalGateAction.EXIT_KIDS_MODE,
        )
        assertEquals(56, gate.expectedAnswer)
        assertEquals("7 × 8 = ?", gate.promptText)
    }

    @Test
    fun mobileDesignTokensEnforceWcagAaMutedColorAndFloatingCardBounds() {
        // Near-distance muted color must strictly be #8E8EA0 (NEVER TV #6E6E7D).
        assertEquals(0xFF8E8EA0u, MobileTokens.TextMuted.value shr 32)
        // Favorite rose must be #FF5B6E.
        assertEquals(0xFFFF5B6Eu, MobileTokens.FavoriteRose.value shr 32)
        // Side floating card bounds: 296..308dp width, 10..12dp margin, backdrop scrim <= 0.18 alpha.
        assertTrue(MobileTokens.LandscapeSideCardWidth.value in 296f..308f)
        assertTrue(MobileTokens.LandscapeSideCardMargin.value in 10f..12f)
        assertTrue(MobileTokens.PlayerCardBackdropScrim.alpha <= 0.18f)
    }

    @Test
    fun timeAndDurationFormattersWorkAccurately() {
        assertEquals("00:00", formatMobileTimeMs(0L))
        assertEquals("05:09", formatMobileTimeMs(309_000L))
        assertEquals("01:31:48", formatMobileTimeMs(5_508_000L))
        assertEquals("2 小时 28 分", formatDurationBadge(8_880_000L))
        assertEquals("52 分钟", formatDurationBadge(3_120_000L))
    }

    @Test
    fun parseContentRangeStartValidatesHttp206ResumeOffsets() {
        assertEquals(1024L, MobileOfflineDownloadManager.parseContentRangeStart("bytes 1024-2047/4096"))
        assertEquals(0L, MobileOfflineDownloadManager.parseContentRangeStart("bytes 0-99/100"))
        assertEquals(512L, MobileOfflineDownloadManager.parseContentRangeStart("BYTES 512-1023/*"))
        assertNull(MobileOfflineDownloadManager.parseContentRangeStart("bytes */4096"))
        assertNull(MobileOfflineDownloadManager.parseContentRangeStart("invalid-header"))
        assertNull(MobileOfflineDownloadManager.parseContentRangeStart(null))
    }
}
