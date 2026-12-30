package io.github.luissuarez.frama.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MobileModelsTest {

    @Test
    fun offlineAndSubtitleIsolationKeysSeparateAllDimensions() {
        val k1 = offlineIsolationKey("personal", "srv-1", "item-1", "ep-1")
        val k2 = offlineIsolationKey("kids", "srv-1", "item-1", "ep-1")
        val k3 = offlineIsolationKey("personal", "srv-2", "item-1", "ep-1")
        val k4 = offlineIsolationKey("personal", "srv-1", "item-1", "ep-2")
        assertEquals(4, setOf(k1, k2, k3, k4).size)

        val s1 = subtitleIsolationKey("personal", "srv-1", "item-1", "ep-1", "src-1")
        val s2 = subtitleIsolationKey("personal", "srv-1", "item-1", "ep-1", "src-2")
        val s3 = subtitleIsolationKey("kids", "srv-1", "item-1", "ep-1", "src-1")
        assertNotEquals(s1, s2)
        assertNotEquals(s1, s3)
    }

    @Test
    fun skipCueEnforcesHalfOpenIntroWindowAndPreventsOvershoot() {
        // Before intro start -> null
        assertNull(computeSkipCueState(14_999L, 300_000L, 15_000L, 95_000L, 280_000L, true))
        // At exact intro start -> INTRO
        val atStart = computeSkipCueState(15_000L, 300_000L, 15_000L, 95_000L, 280_000L, true)
        assertNotNull(atStart)
        assertEquals(SkipCueKind.INTRO, atStart.kind)
        assertEquals(95_000L, atStart.targetPositionMs)
        // At exact intro end (half-open exclusive) -> null
        assertNull(computeSkipCueState(95_000L, 300_000L, 15_000L, 95_000L, 280_000L, true))
        // Intro end beyond video duration -> clamped strictly below durationMs - 1000
        val clamped = computeSkipCueState(10_000L, 60_000L, 5_000L, 95_000L, null, false)
        assertNotNull(clamped)
        assertEquals(59_000L, clamped.targetPositionMs)
        // Outro with next episode -> OUTRO_NEXT
        val outro = computeSkipCueState(281_000L, 300_000L, 15_000L, 95_000L, 280_000L, true)
        assertNotNull(outro)
        assertEquals(SkipCueKind.OUTRO_NEXT, outro.kind)
        // Outro without next episode -> null
        assertNull(computeSkipCueState(281_000L, 300_000L, 15_000L, 95_000L, 280_000L, false))
    }

    @Test
    fun privateLanIpGuardRejectsPublicLoopbackAndLinkLocal() {
        assertTrue(isAllowedPrivateLanIp("192.168.1.50"))
        assertTrue(isAllowedPrivateLanIp("10.0.0.12"))
        assertTrue(isAllowedPrivateLanIp("172.16.0.1"))
        assertTrue(isAllowedPrivateLanIp("172.31.255.254"))
        assertTrue(isAllowedPrivateLanIp("100.64.0.10"))
        assertTrue(isAllowedPrivateLanIp("100.127.255.1"))
        assertTrue(isAllowedPrivateLanIp("fd12:3456:789a::1"))

        assertFalse(isAllowedPrivateLanIp("8.8.8.8"))
        assertFalse(isAllowedPrivateLanIp("172.15.0.1"))
        assertFalse(isAllowedPrivateLanIp("172.32.0.1"))
        assertFalse(isAllowedPrivateLanIp("127.0.0.1"))
        assertFalse(isAllowedPrivateLanIp("169.254.169.254"))
        assertFalse(isAllowedPrivateLanIp("0.0.0.0"))
        assertFalse(isAllowedPrivateLanIp("::1"))
        assertFalse(isAllowedPrivateLanIp("fe80::1"))
        assertFalse(isAllowedPrivateLanIp("2001:4860:4860::8888"))
        assertFalse(isAllowedPrivateLanIp("evil.example.com"))
    }

    @Test
    fun clipboardParserExtractsProtocolUrlAndUsernameSafely() {
        val emby = parseClipboardServerText("https://cinema.home.example:8920  账号: alice_01  协议: Emby")
        assertNotNull(emby)
        assertEquals(ServerKind.EMBY, emby.serverKind)
        assertEquals("https://cinema.home.example:8920", emby.serverUrl)
        assertEquals("alice_01", emby.username)

        val jf = parseClipboardServerText("http://jellyfin-lab.lan.example:8096 user=bob")
        assertNotNull(jf)
        assertEquals(ServerKind.JELLYFIN, jf.serverKind)
        assertEquals("bob", jf.username)

        val fnos = parseClipboardServerText("飞牛影视 http://nas.home.example:5666")
        assertNotNull(fnos)
        assertEquals(ServerKind.FNOS, fnos.serverKind)

        // Embedded userinfo credentials in URL are cleanly stripped out of serverUrl and redacted in toString()
        val withCreds = parseClipboardServerText("https://alice:pw9988@cinema.home.example:8920")
        assertNotNull(withCreds)
        assertEquals("https://cinema.home.example:8920", withCreds.serverUrl)
        assertEquals("alice", withCreds.username)
        assertEquals("pw9988", withCreds.password)
        assertFalse(withCreds.toString().contains("pw9988"))

        // Chinese username + password line extraction
        val zhCreds = parseClipboardServerText("Emby https://home.example:8920 账号：影院管理员 密码：pass2026")
        assertNotNull(zhCreds)
        assertEquals("影院管理员", zhCreds.username)
        assertEquals("pass2026", zhCreds.password)
        assertFalse(zhCreds.toString().contains("pass2026"))

        assertNull(parseClipboardServerText("纯文本没有链接"))
    }

    @Test
    fun subtitleMimeResolutionCoversSupportedFormats() {
        assertEquals("ASS" to "text/x-ssa", subtitleMimeTypeForFilename("episode01.ASS"))
        assertEquals("SRT" to "application/x-subrip", subtitleMimeTypeForFilename("movie.zh.srt"))
        assertEquals("VTT" to "text/vtt", subtitleMimeTypeForFilename("track.vtt"))
        assertNull(subtitleMimeTypeForFilename("readme.txt"))
    }

    @Test
    fun assAvoidanceScaleDeductsLetterboxAndFitsRemainingWidthWithoutClipping() {
        // 20:9 Phone landscape: 2400x1080 display, 16:9 video -> 1920x1080 centered (240px letterbox on each side)
        // Right floating card avoidance = 840px -> overlap = 600px -> (1920 - 600 - 24)/1920 = 0.675 -> clamped 0.68f
        val phoneScale = io.github.luissuarez.frama.player.computeSafeAssAvoidanceScale(
            rootWidthPx = 2400,
            videoWidthPx = 1920,
            endPaddingPx = 840,
        )
        assertTrue(phoneScale in 0.67f..0.72f, "Expected ~0.68 scale for 20:9 phone, got $phoneScale")
        assertTrue(1920f * phoneScale <= 2400f - 840f + 1f)

        // 16:10 Tablet: 2560x1600 display, 16:9 video fills full 2560px width (0px letterbox)
        // Right floating card avoidance = 640px -> (2560 - 640 - 24)/2560 = 0.7406
        val tabletScale = io.github.luissuarez.frama.player.computeSafeAssAvoidanceScale(
            rootWidthPx = 2560,
            videoWidthPx = 2560,
            endPaddingPx = 640,
        )
        assertTrue(tabletScale in 0.73f..0.76f, "Expected ~0.74 scale for tablet, got $tabletScale")

        // No avoidance -> 1.0f exact
        assertEquals(
            1.0f,
            io.github.luissuarez.frama.player.computeSafeAssAvoidanceScale(
                rootWidthPx = 2400,
                videoWidthPx = 1920,
                endPaddingPx = 0,
            ),
        )
    }

    @Test
    fun friendlyAudioCodecFormatsRawRfc6381MimeStrings() {
        assertEquals("AAC", io.github.luissuarez.frama.player.formatFriendlyAudioCodec("mp4a.40.2", "audio/mp4a-latm"))
        assertEquals("EAC3", io.github.luissuarez.frama.player.formatFriendlyAudioCodec("ec-3", "audio/eac3"))
        assertEquals("AC3", io.github.luissuarez.frama.player.formatFriendlyAudioCodec("ac-3", "audio/ac3"))
        assertEquals("DTS", io.github.luissuarez.frama.player.formatFriendlyAudioCodec("dtse", "audio/vnd.dts"))
        assertEquals("Opus", io.github.luissuarez.frama.player.formatFriendlyAudioCodec("opus", "audio/opus"))
        assertEquals("FLAC", io.github.luissuarez.frama.player.formatFriendlyAudioCodec("flac", "audio/flac"))
    }

    @Test
    fun cellularQualityDefaultsTo1080p8MbpsProtection() {
        assertEquals(CellularQualityTier.P1080_8M, CellularQualityTier.fromStorageKey(null))
        assertEquals(CellularQualityTier.P1080_8M, CellularQualityTier.fromStorageKey(""))
        assertEquals(CellularQualityTier.P1080_8M, CellularQualityTier.fromStorageKey("unknown"))
        assertEquals(CellularQualityTier.ORIGINAL, CellularQualityTier.fromStorageKey("original"))
        assertEquals(CellularQualityTier.P720_3M, CellularQualityTier.fromStorageKey("720p"))
        assertEquals(8_000_000L, CellularQualityTier.P1080_8M.maxBitrateBps)
    }
}
