package io.github.luissuarez.frama.mobile

import io.github.luissuarez.frama.domain.EpisodeItem
import io.github.luissuarez.frama.domain.FramaError
import io.github.luissuarez.frama.domain.MediaCard
import io.github.luissuarez.frama.domain.OfflineDownloadRecord
import io.github.luissuarez.frama.domain.OfflineDownloadStatus
import io.github.luissuarez.frama.domain.RememberedTrackSelection
import io.github.luissuarez.frama.domain.SeasonInfo
import io.github.luissuarez.frama.domain.ServerKind
import io.github.luissuarez.frama.domain.isAllowedPrivateLanIp
import io.github.luissuarez.frama.domain.offlineIsolationKey
import io.github.luissuarez.frama.domain.parseClipboardServerText
import io.github.luissuarez.frama.mobile.platform.LanServerDiscoveryManager
import io.github.luissuarez.frama.mobile.platform.LocalSubtitleStore
import io.github.luissuarez.frama.domain.sortOfflineEpisodeRecords
import io.github.luissuarez.frama.mobile.platform.MobileOfflineDownloadManager
import io.github.luissuarez.frama.mobile.platform.MobilePreferencesStore
import io.github.luissuarez.frama.mobile.ui.LibrarySortOption
import io.github.luissuarez.frama.mobile.ui.MobileAppStateHolder
import io.github.luissuarez.frama.mobile.ui.MobileTokens
import io.github.luissuarez.frama.mobile.ui.ParentalGateAction
import io.github.luissuarez.frama.mobile.ui.ParentalGateState
import io.github.luissuarez.frama.mobile.ui.computeGestureBrightnessFraction
import io.github.luissuarez.frama.mobile.ui.computeGestureVolumeIndex
import io.github.luissuarez.frama.mobile.ui.formatDurationBadge
import io.github.luissuarez.frama.mobile.ui.formatMobileTimeMs
import io.github.luissuarez.frama.mobile.ui.isValidTvPairQrUrl
import io.github.luissuarez.frama.player.SubtitleTrackResolution
import io.github.luissuarez.frama.player.TrackInfo
import io.github.luissuarez.frama.player.resolveInitialSubtitleTrack
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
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

    @Test
    fun httpResumeRejectsMismatched206OffsetAndTruncatedStreams() {
        // Exact offset match appends cleanly
        assertTrue(MobileOfflineDownloadManager.resolveHttpResumeAppendMode(206, 4096L, 4096L))
        // Server returning byte 0 restarts cleanly from start
        assertFalse(MobileOfflineDownloadManager.resolveHttpResumeAppendMode(206, 4096L, 0L))
        // HTTP 200 always restarts cleanly from start
        assertFalse(MobileOfflineDownloadManager.resolveHttpResumeAppendMode(200, 4096L, null))
        // Missing or mismatched Content-Range on HTTP 206 MUST fail closed instead of corrupting .part
        assertFailsWith<IllegalStateException> {
            MobileOfflineDownloadManager.resolveHttpResumeAppendMode(206, 4096L, null)
        }
        assertFailsWith<IllegalStateException> {
            MobileOfflineDownloadManager.resolveHttpResumeAppendMode(206, 4096L, 2048L)
        }
        // Truncated stream MUST NOT promote to COMPLETED
        assertFalse(MobileOfflineDownloadManager.isDownloadComplete(writtenBytes = 500_000L, expectedTotalBytes = 1_000_000L))
        assertFalse(MobileOfflineDownloadManager.isDownloadComplete(writtenBytes = 0L, expectedTotalBytes = null))
        assertTrue(MobileOfflineDownloadManager.isDownloadComplete(writtenBytes = 1_000_000L, expectedTotalBytes = 1_000_000L))
        assertTrue(MobileOfflineDownloadManager.isDownloadComplete(writtenBytes = 512_000L, expectedTotalBytes = null))
    }

    @Test
    fun volumeAndBrightnessGesturesAdvanceSmoothlyWithoutTruncationDeadlock() {
        // Simulate continuous slow upward swipe on a standard 15-step Android volume device
        val stageHeightPx = 1080f
        val maxVol = 15
        var maxReached = 0
        for (dy in 0..720 step 20) {
            val idx = computeGestureVolumeIndex(
                startFraction = 0f,
                deltaUpPx = dy.toFloat(),
                stageHeightPx = stageHeightPx,
                maxVolume = maxVol,
            )
            assertTrue(idx >= maxReached, "Volume must be monotonically non-decreasing on upward swipe")
            maxReached = idx
        }
        assertEquals(15, maxReached, "Upward swipe across 65% stage height MUST reach full 15/15 volume")

        // Low-light brightness adjustment starts smoothly from system 8% instead of jumping to 55%
        val slightUp = computeGestureBrightnessFraction(
            startFraction = 0.08f,
            deltaUpPx = 40f,
            stageHeightPx = stageHeightPx,
        )
        assertTrue(slightUp in 0.10f..0.18f, "Expected gentle brightness rise from 0.08f, got $slightUp")
    }

    @Test
    fun offlineEpisodeAutoPlaySortsNumericallyAcrossTenPlusEpisodes() {
        fun fakeRec(epId: String, season: Int?, ep: Int?, subtitle: String) = OfflineDownloadRecord(
            key = "p::s::series::$epId",
            profileId = "p",
            serverId = "s",
            itemId = "series",
            episodeId = epId,
            mediaSourceId = "src",
            title = "Series",
            subtitle = subtitle,
            posterUrl = null,
            localFilePath = "/tmp/$epId.media",
            seasonNumber = season,
            episodeNumber = ep,
        )
        val unsorted = listOf(
            fakeRec("ep10", 1, 10, "S1E10 · Finale"),
            fakeRec("ep2", 1, 2, "S1E2 · Second"),
            fakeRec("ep201", null, null, "S2E1 · New Season"),
            fakeRec("ep1", 1, 1, "S1E1 · Pilot"),
            fakeRec("ep11", null, null, "S1E11 · Epilogue"),
        )
        val sorted = sortOfflineEpisodeRecords(unsorted).map { it.episodeId }
        assertEquals(
            listOf("ep1", "ep2", "ep10", "ep11", "ep201"),
            sorted,
            "Multi-episode offline queue MUST order numerically instead of lexicographical S1E1 -> S1E10 -> S1E2",
        )
    }

    @Test
    fun parentalPinHashUsesRandomSaltedPbkdf2AndVerifiesAccurately() {
        val h1 = MobilePreferencesStore.hashParentalPin("2580")
        val h2 = MobilePreferencesStore.hashParentalPin("2580")
        val h3 = MobilePreferencesStore.hashParentalPin("1234")
        assertTrue(h1.startsWith("pbkdf2_v2:"))
        assertTrue(h2.startsWith("pbkdf2_v2:"))
        assertTrue(h1 != h2, "Distinct random salts must yield distinct PBKDF2 hashes")
        assertTrue(h1 != h3)
        assertTrue(MobilePreferencesStore.verifyParentalPinHash("2580", h1))
        assertTrue(MobilePreferencesStore.verifyParentalPinHash("2580", h2))
        assertFalse(MobilePreferencesStore.verifyParentalPinHash("1234", h1))
        assertTrue(MobilePreferencesStore.verifyParentalPinHash("1234", h3))
    }

    @Test
    fun cellularBitrateCapErrorDistinguishesNetworkOutagesFromUnsupportedMedia() {
        // Offline / tunnel loss MUST NEVER show Original-Quality bypass (keeps auto-resume intact)
        assertFalse(
            MobileAppStateHolder.isCellularBitrateCapError(
                FramaError.UnsupportedMedia("服务器不支持转码"),
                isOnline = false,
            ),
        )
        assertFalse(
            MobileAppStateHolder.isCellularBitrateCapError(
                FramaError.Network("连接超时: timeout while contacting server"),
                isOnline = true,
            ),
        )
        assertFalse(
            MobileAppStateHolder.isCellularBitrateCapError(
                RuntimeException("HTTP 502 Bad Gateway"),
                isOnline = true,
            ),
        )
        // Genuine direct-play bitrate cap while online MUST expose Original-Quality bypass
        assertTrue(
            MobileAppStateHolder.isCellularBitrateCapError(
                FramaError.UnsupportedMedia("当前服务器未开启转码，无法在 8 Mbps 限码下播放"),
                isOnline = true,
            ),
        )
        assertTrue(
            MobileAppStateHolder.isCellularBitrateCapError(
                IllegalStateException("超过 5G 限码码率限制，请切换原画直出"),
                isOnline = true,
            ),
        )
    }

    @Test
    fun multiSeasonOrderingSkipsSeasonZeroSpecialsAndPicksActiveEpisode() {
        val rawSeasons = listOf(
            SeasonInfo(id = "s0", title = "特别篇", seasonNumber = 0, posterUrl = null),
            SeasonInfo(id = "s2", title = "第 2 季", seasonNumber = 2, posterUrl = null),
            SeasonInfo(id = "s1", title = "第 1 季", seasonNumber = 1, posterUrl = null),
        )
        val ordered = MobileAppStateHolder.orderSeasonsForResume(rawSeasons)
        assertEquals(listOf("s1", "s2", "s0"), ordered.map { it.id })

        val s2Eps = listOf(
            EpisodeItem("s2e1", "Ep 1", 2, 1, null, null, 2_400_000L, 0L, 100.0),
            EpisodeItem("s2e2", "Ep 2", 2, 2, null, null, 2_400_000L, 620_000L, 25.8),
            EpisodeItem("s2e3", "Ep 3", 2, 3, null, null, 2_400_000L, 0L, 0.0),
        )
        assertEquals("s2e2", MobileAppStateHolder.pickBestEpisodeFromList(s2Eps)?.id)
    }

    @Test
    fun lanIpGuardRejectsAlibabaMetadataEndpointInsideCgnat() {
        assertFalse(isAllowedPrivateLanIp("100.100.100.200"))
        assertFalse(isAllowedPrivateLanIp("169.254.169.254"))
        assertTrue(isAllowedPrivateLanIp("100.64.0.1"))
        assertTrue(isAllowedPrivateLanIp("192.168.1.20"))
    }

    @Test
    fun clipboardParserRecognizesPlexUrlWithDefaultPort() {
        val parsed = parseClipboardServerText("Plex 主服 http://192.168.1.50:32400")
        assertNotNull(parsed)
        assertEquals(ServerKind.PLEX, parsed!!.serverKind)
        assertEquals("http://192.168.1.50:32400", parsed.serverUrl)
    }

    @Test
    fun importedLocalSubtitleSelectsExactExternalIdWithExactSourceMatch() {
        val tracks = listOf(
            TrackInfo(
                id = "t-default",
                label = "English",
                language = "en",
                codec = "subrip",
                isSelected = true,
                formatId = "emb-0",
            ),
            TrackInfo(
                id = "t-local",
                label = "ep02.srt (本地 SRT)",
                language = null,
                codec = "subrip",
                isSelected = false,
                formatId = "local-sub-42",
            ),
        )
        val remembered = RememberedTrackSelection(
            exactSourceMatch = true,
            audioTrackIndex = 2,
            audioLanguage = "en",
            subtitleMode = "track",
            subtitleLabel = "ep02.srt",
            subtitleExternalId = "local-sub-42",
        )
        val res = resolveInitialSubtitleTrack(tracks, remembered, fallbackLanguage = "zh")
        assertEquals(SubtitleTrackResolution.Select("t-local", exactMatch = true), res)
    }

    @Test
    fun crossLibraryMergeSortsGloballyAndExtractsRealGenres() {
        val cards = listOf(
            MediaCard("m1", "Alpha", null, "Movie", 2022, 8.1f, null, null, null, genres = listOf("科幻", "动作")),
            MediaCard("s1", "Beta", null, "Series", 2025, 9.4f, null, null, null, genres = listOf("科幻", "悬疑")),
            MediaCard("m2", "Gamma", null, "Movie", 2020, 8.9f, null, null, null, genres = listOf("科幻")),
        )
        val byRatingDesc = MobileAppStateHolder.sortMergedLibraryItems(cards, LibrarySortOption.RATING, ascending = false)
        assertEquals(listOf("s1", "m2", "m1"), byRatingDesc.map { it.id })

        val byYearAsc = MobileAppStateHolder.sortMergedLibraryItems(cards, LibrarySortOption.YEAR, ascending = true)
        assertEquals(listOf("m2", "m1", "s1"), byYearAsc.map { it.id })

        val genres = MobileAppStateHolder.extractAvailableGenres(cards)
        assertEquals("科幻", genres.first())
        assertTrue(genres.containsAll(listOf("科幻", "动作", "悬疑")))
    }

    @Test
    fun tvPairQrUrlValidatorAcceptsLanPairLinksAndRejectsUnrelatedQr() {
        assertTrue(isValidTvPairQrUrl("http://192.168.1.25:8080/pair/abcd1234"))
        assertTrue(isValidTvPairQrUrl("https://tv.home.local:8443/pair/tok_9988"))
        assertFalse(isValidTvPairQrUrl("https://example.com/menu"))
        assertFalse(isValidTvPairQrUrl("WIFI:T:WPA;S:HomeWifi;P:secret;;"))
        assertFalse(isValidTvPairQrUrl("http://192.168.1.25:8080/pair/ab"))
        assertFalse(isValidTvPairQrUrl("http://192.168.1.25:8080/pair/abc/extra"))
        assertFalse(isValidTvPairQrUrl("not a url /pair/123456"))
    }

    @Test
    fun mergingMediaPeriodPrefixedExternalSubtitleWinsOverEmbeddedChineseTrack() {
        val tracks = listOf(
            TrackInfo(
                id = "t-emb-zh",
                label = "简英双语特效字幕 (ASS) · ZH · ASS",
                language = "zh",
                codec = "text/x-ssa",
                isSelected = true,
                formatId = "0:4",
                isAssSubtitle = true,
            ),
            TrackInfo(
                id = "t-local-und",
                label = "S01E02.ass (ASS · 本地) · UND · ASS",
                language = "und",
                codec = "text/x-ssa",
                isSelected = false,
                formatId = "1:local-sub-42",
                isAssSubtitle = true,
            ),
            TrackInfo(
                id = "t-remote-zh",
                label = "极地雪峰简中精校 · ZH · SRT",
                language = "zh",
                codec = "application/x-subrip",
                isSelected = false,
                formatId = "2:ext-99",
            ),
        )
        // Media3 MergingMediaPeriod rewrites external Format.id to "<periodIndex>:<id>"
        val rememberedLocal = RememberedTrackSelection(
            exactSourceMatch = true,
            subtitleMode = "track",
            subtitleLabel = "S01E02.ass",
            subtitleLanguage = "und",
            subtitleExternalId = "local-sub-42",
        )
        assertEquals(
            SubtitleTrackResolution.Select("t-local-und", exactMatch = true),
            resolveInitialSubtitleTrack(tracks, rememberedLocal, fallbackLanguage = "chi"),
        )

        val rememberedRemote = RememberedTrackSelection(
            exactSourceMatch = true,
            subtitleMode = "track",
            subtitleLabel = "极地雪峰简中精校",
            subtitleLanguage = "zh",
            subtitleExternalId = "ext-99",
        )
        assertEquals(
            SubtitleTrackResolution.Select("t-remote-zh", exactMatch = true),
            resolveInitialSubtitleTrack(tracks, rememberedRemote, fallbackLanguage = "chi"),
        )
        assertEquals("S01E02", MobileAppStateHolder.formatSeasonEpisodeCode(1, 2))
        assertEquals("S12E10", MobileAppStateHolder.formatSeasonEpisodeCode(12, 10))
    }

    @Test
    fun extractCompactLumaPlaneHandlesStridedRowsWithoutFinalPadding() {
        val width = 4
        val height = 3
        val rowStride = 6
        // Real Qualcomm/Samsung CameraX HAL quirk: final scanline omits trailing 2 padding bytes!
        val src = ByteArray(rowStride * (height - 1) + width)
        for (r in 0 until height) {
            for (c in 0 until width) {
                src[r * rowStride + c] = (r * 10 + c + 1).toByte()
            }
        }
        val compact = io.github.luissuarez.frama.mobile.platform.extractCompactLumaPlane(
            src = src,
            width = width,
            height = height,
            rowStride = rowStride,
            pixelStride = 1,
        )
        assertNotNull(compact)
        assertEquals(width * height, compact!!.size)
        for (r in 0 until height) {
            for (c in 0 until width) {
                assertEquals((r * 10 + c + 1).toByte(), compact[r * width + c])
            }
        }
        // Truncated buffer returns null cleanly instead of throwing OOB
        assertNull(
            io.github.luissuarez.frama.mobile.platform.extractCompactLumaPlane(
                src = ByteArray(5),
                width = width,
                height = height,
                rowStride = rowStride,
            ),
        )
    }

    @Test
    fun privateLanIpValidatorRejectsLeadingZerosMalformedIpv6AndAwsImdsV6() {
        assertTrue(isAllowedPrivateLanIp("10.0.0.1"))
        assertTrue(isAllowedPrivateLanIp("192.168.1.50"))
        assertTrue(isAllowedPrivateLanIp("172.16.0.9"))
        assertTrue(isAllowedPrivateLanIp("100.64.0.10"))
        assertTrue(isAllowedPrivateLanIp("fd12:3456:789a::1"))
        assertTrue(isAllowedPrivateLanIp("fc00::10"))

        assertFalse(isAllowedPrivateLanIp("010.0.0.1"))
        assertFalse(isAllowedPrivateLanIp("0192.168.1.1"))
        assertFalse(isAllowedPrivateLanIp("100.100.100.200"))
        assertFalse(isAllowedPrivateLanIp("169.254.169.254"))
        assertFalse(isAllowedPrivateLanIp("fd00:ec2::254"))
        assertFalse(isAllowedPrivateLanIp("fd00:xyz::1"))
        assertFalse(isAllowedPrivateLanIp("fd00:1:2:3:4:5:6:7:8"))
        assertFalse(isAllowedPrivateLanIp("fe80::1"))
        assertFalse(isAllowedPrivateLanIp("::1"))
    }

    @Test
    fun interleaveLibraryBatchesMergesNewestAcrossLibrariesInsteadOfBucketConcatenation() {
        val movies = listOf(
            MediaCard("m1", "Movie 1", null, "Movie", 2025, 8.5f, null, null, null),
            MediaCard("m2", "Movie 2", null, "Movie", 2024, 8.1f, null, null, null),
        )
        val series = listOf(
            MediaCard("s1", "Series 1", null, "Series", 2025, 9.2f, null, null, null),
            MediaCard("s2", "Series 2", null, "Series", 2024, 8.8f, null, null, null),
        )
        val merged = MobileAppStateHolder.interleaveLibraryBatches(listOf(movies, series))
        assertEquals(listOf("m1", "s1", "m2", "s2"), merged.map { it.id })
    }

    @Test
    fun matchPreferredOfflineMediaSourceIdInheritsLightweightEditionAcrossEpisodes() {
        val sources = listOf(
            io.github.luissuarez.frama.domain.MediaSourceSummary(
                id = "ep3-4k",
                name = "4K REMUX 原盘",
                container = "mkv",
                sizeBytes = 25_000_000_000L,
                bitrate = 65_000_000L,
                videoBadge = "4K · HEVC · HDR10",
                supportsDirectPlay = true,
                supportsDirectStream = true,
            ),
            io.github.luissuarez.frama.domain.MediaSourceSummary(
                id = "ep3-1080",
                name = "移动轻量版",
                container = "mp4",
                sizeBytes = 1_400_000_000L,
                bitrate = 4_500_000L,
                videoBadge = "1080p · H264",
                supportsDirectPlay = true,
                supportsDirectStream = true,
            ),
        )
        assertEquals(
            "ep3-1080",
            MobileOfflineDownloadManager.matchPreferredOfflineMediaSourceId(
                sources = sources,
                preferredName = "移动轻量版",
                preferredBadge = "1080p · H264",
            ),
        )
        // Badge-only fallback when episode filenames differ slightly
        assertEquals(
            "ep3-1080",
            MobileOfflineDownloadManager.matchPreferredOfflineMediaSourceId(
                sources = sources,
                preferredName = "S01E01.1080p.WEB",
                preferredBadge = "1080p · H264",
            ),
        )
        // Unmatched preference falls back cleanly to null (Rust default resolution)
        assertNull(
            MobileOfflineDownloadManager.matchPreferredOfflineMediaSourceId(
                sources = sources,
                preferredName = "720p 老旧版",
                preferredBadge = "720p · AV1",
            ),
        )
    }

    @Test
    fun classifyHttp416ResumeActionPromotesExactFullPartAndRestartsOversizedPart() {
        assertEquals(
            MobileOfflineDownloadManager.Http416ResumeAction.PROMOTE_COMPLETE,
            MobileOfflineDownloadManager.classifyHttp416ResumeAction(
                resumeOffset = 10_485_760L,
                contentRangeTotal = 10_485_760L,
            ),
        )
        assertEquals(
            MobileOfflineDownloadManager.Http416ResumeAction.RESTART_FROM_ZERO,
            MobileOfflineDownloadManager.classifyHttp416ResumeAction(
                resumeOffset = 12_000_000L,
                contentRangeTotal = 10_485_760L,
            ),
        )
        assertEquals(
            MobileOfflineDownloadManager.Http416ResumeAction.RESTART_FROM_ZERO,
            MobileOfflineDownloadManager.classifyHttp416ResumeAction(
                resumeOffset = 5_000_000L,
                contentRangeTotal = null,
            ),
        )
    }

    @Test
    fun formatFriendlyPlaybackErrorHidesRawExoErrorCodeNames() {
        val msg = io.github.luissuarez.frama.mobile.ui.formatFriendlyPlaybackError(
            rawUiError = null,
            engineErrorMessage = "播放失败（ERROR_CODE_IO_BAD_HTTP_STATUS）：Response code: 502",
            failureCategory = io.github.luissuarez.frama.domain.PlaybackFailureCategory.NETWORK_HTTP,
        )
        assertNotNull(msg)
        assertFalse(msg!!.contains("ERROR_CODE_"))
        assertTrue(msg.contains("网络") || msg.contains("服务器"))

        val unknownMsg = io.github.luissuarez.frama.mobile.ui.formatFriendlyPlaybackError(
            rawUiError = null,
            engineErrorMessage = "播放失败（ERROR_CODE_UNSPECIFIED）：unexpected",
            failureCategory = io.github.luissuarez.frama.domain.PlaybackFailureCategory.UNKNOWN,
        )
        assertNotNull(unknownMsg)
        assertFalse(unknownMsg!!.contains("ERROR_CODE_"))
    }

    @Test
    fun evaluateNetworkTransitionRecoversAfterWifiOutageOntoMetered5G() {
        // Wi-Fi -> Lost -> 5G: MUST fire BOTH metered guard AND network recovery (queue flush / error auto-heal)
        val wifiOutageTo5G = io.github.luissuarez.frama.platform.evaluateNetworkTransition(
            isUnmetered = false,
            wasMetered = false,
            hadOutage = true,
        )
        assertTrue(wifiOutageTo5G.notifyMeteredEntered)
        assertFalse(wifiOutageTo5G.notifyUnmetered)
        assertTrue(wifiOutageTo5G.notifyRecovered)

        // Seamless Wi-Fi -> 5G without outage: enforce metered guard only
        val seamlessWifiTo5G = io.github.luissuarez.frama.platform.evaluateNetworkTransition(
            isUnmetered = false,
            wasMetered = false,
            hadOutage = false,
        )
        assertTrue(seamlessWifiTo5G.notifyMeteredEntered)
        assertFalse(seamlessWifiTo5G.notifyUnmetered)
        assertFalse(seamlessWifiTo5G.notifyRecovered)

        // 5G -> Lost -> 5G: recover without re-triggering metered-entered banner
        val fiveGOutageTo5G = io.github.luissuarez.frama.platform.evaluateNetworkTransition(
            isUnmetered = false,
            wasMetered = true,
            hadOutage = true,
        )
        assertFalse(fiveGOutageTo5G.notifyMeteredEntered)
        assertFalse(fiveGOutageTo5G.notifyUnmetered)
        assertTrue(fiveGOutageTo5G.notifyRecovered)

        // 5G -> Wi-Fi: resume unmetered downloads & recover
        val fiveGToWifi = io.github.luissuarez.frama.platform.evaluateNetworkTransition(
            isUnmetered = true,
            wasMetered = true,
            hadOutage = false,
        )
        assertFalse(fiveGToWifi.notifyMeteredEntered)
        assertTrue(fiveGToWifi.notifyUnmetered)
        assertTrue(fiveGToWifi.notifyRecovered)
    }

    @Test
    fun sanitizeKidsAuthorizedLibraryIdsClearsCrossServerAndDeletedLibraries() {
        // Switching server from srvA -> srvB must wipe stale srvA library IDs completely
        assertEquals(
            emptySet<String>(),
            MobileAppStateHolder.sanitizeKidsAuthorizedLibraryIds(
                candidateIds = setOf("lib-a1", "lib-a2"),
                availableLibraryIds = setOf("lib-b1", "lib-b2"),
                authorizedServerId = "srv-a",
                targetServerId = "srv-b",
            ),
        )
        // Same server after remote library deletion must drop zombie IDs and preserve live IDs
        assertEquals(
            setOf("lib-a1"),
            MobileAppStateHolder.sanitizeKidsAuthorizedLibraryIds(
                candidateIds = setOf("lib-a1", "lib-deleted"),
                availableLibraryIds = setOf("lib-a1", "lib-a3"),
                authorizedServerId = "srv-a",
                targetServerId = "srv-a",
            ),
        )
    }

    @Test
    fun computeMobileSrtSubtitleBottomPaddingDecouplesFromAssLiftWhileKeepingTvUnchanged() {
        val mobileLandscapeSrt = io.github.luissuarez.frama.player.computeMobileSrtSubtitleBottomPadding(
            baseFraction = 0.08f,
            controlsOverlayLift = 0.36f,
            isMobileDevice = true,
            fontScale = 1.0f,
        )
        assertTrue(
            mobileLandscapeSrt in 0.24f..0.26f,
            "Mobile SRT lift should clear the double-row dock cleanly (actual=$mobileLandscapeSrt)",
        )
        val mobileLandscapeSrt130 = io.github.luissuarez.frama.player.computeMobileSrtSubtitleBottomPadding(
            baseFraction = 0.08f,
            controlsOverlayLift = 0.36f,
            isMobileDevice = true,
            fontScale = 1.3f,
        )
        assertTrue(
            mobileLandscapeSrt130 in 0.265f..0.275f,
            "Mobile 1.3x SRT lift should give bilingual two-line captions extra margin above dock (actual=$mobileLandscapeSrt130)",
        )

        val tvLegacySrt = io.github.luissuarez.frama.player.computeMobileSrtSubtitleBottomPadding(
            baseFraction = 0.08f,
            controlsOverlayLift = 0.36f,
            isMobileDevice = false,
            fontScale = 1.3f,
        )
        assertEquals(0.36f, tvLegacySrt, 0.001f)
    }

    @Test
    fun shouldAutoEnterMobilePipRejectsErrorEndedAndPausedStates() {
        assertTrue(
            MobileMainActivity.shouldAutoEnterMobilePip(
                inPlayer = true,
                hasPlayerError = false,
                playWhenReady = true,
                transport = io.github.luissuarez.frama.player.TransportState.PLAYING,
                audioOnlyMode = false,
                autoPipEnabled = true,
            ),
        )
        assertFalse(
            MobileMainActivity.shouldAutoEnterMobilePip(
                inPlayer = true,
                hasPlayerError = true,
                playWhenReady = true,
                transport = io.github.luissuarez.frama.player.TransportState.ERROR,
                audioOnlyMode = false,
                autoPipEnabled = true,
            ),
        )
        assertFalse(
            MobileMainActivity.shouldAutoEnterMobilePip(
                inPlayer = true,
                hasPlayerError = false,
                playWhenReady = true,
                transport = io.github.luissuarez.frama.player.TransportState.ENDED,
                audioOnlyMode = false,
                autoPipEnabled = true,
            ),
        )
        assertFalse(
            MobileMainActivity.shouldAutoEnterMobilePip(
                inPlayer = true,
                hasPlayerError = false,
                playWhenReady = true,
                transport = io.github.luissuarez.frama.player.TransportState.PAUSED,
                audioOnlyMode = false,
                autoPipEnabled = true,
            ),
        )
    }

    @Test
    fun resolveEffectiveEpisodeResumeMsAndPickBestEpisodeMergeOfflineProgress() {
        val offlineDone = OfflineDownloadRecord(
            key = "p1::s1::show::ep2",
            profileId = "p1",
            serverId = "s1",
            itemId = "show",
            episodeId = "ep2",
            mediaSourceId = "ms1",
            title = "星环纪元",
            subtitle = "S01E02",
            posterUrl = null,
            localFilePath = "/tmp/ep2.media",
            durationMs = 1_200_000L,
            lastPositionMs = 300_000L,
            status = OfflineDownloadStatus.COMPLETED,
        )
        assertEquals(
            300_000L,
            MobileAppStateHolder.resolveEffectiveEpisodeResumeMs(cloudResumeMs = 0L, offlineRecord = offlineDone),
        )
        val ep1 = EpisodeItem(
            id = "ep1",
            title = "第 1 集",
            seasonNumber = 1,
            episodeNumber = 1,
            overview = null,
            posterUrl = null,
            durationMs = 1_200_000L,
            resumePositionMs = 0L,
            playedPercentage = null,
        )
        val ep2 = EpisodeItem(
            id = "ep2",
            title = "第 2 集",
            seasonNumber = 1,
            episodeNumber = 2,
            overview = null,
            posterUrl = null,
            durationMs = 1_200_000L,
            resumePositionMs = 0L,
            playedPercentage = null,
        )
        // Offline / Kids Readonly Borrow: ep1 finished offline (98%), ep2 in progress offline (300s) -> picks ep2!
        val picked = MobileAppStateHolder.pickBestEpisodeFromList(
            episodes = listOf(ep1, ep2),
            offlineResumeByEpisodeId = mapOf("ep1" to 1_180_000L, "ep2" to 300_000L),
        )
        assertEquals("ep2", picked?.id)
    }

    @Test
    fun clampParentalLockoutRemainingMsGuardsAgainstWallClockJumps() {
        assertEquals(
            30_000L,
            MobileAppStateHolder.clampParentalLockoutRemainingMs(
                lockoutUntilWallMs = 1_000_000L + 3_600_000L,
                nowWallMs = 1_000_000L,
            ),
        )
        assertEquals(
            0L,
            MobileAppStateHolder.clampParentalLockoutRemainingMs(
                lockoutUntilWallMs = 999_000L,
                nowWallMs = 1_000_000L,
            ),
        )
        assertEquals(
            12_500L,
            MobileAppStateHolder.clampParentalLockoutRemainingMs(
                lockoutUntilWallMs = 1_012_500L,
                nowWallMs = 1_000_000L,
            ),
        )
    }

    @Test
    fun parseClipboardServerTextPreservesFullIpv6LiteralDisplayHint() {
        val parsed = io.github.luissuarez.frama.domain.parseClipboardServerText(
            "https://[240e:390:1234::1]:8920",
        )
        assertNotNull(parsed)
        assertEquals("https://[240e:390:1234::1]:8920", parsed!!.serverUrl)
        assertEquals("Emby · 240e:390:1234::1", parsed.displayNameHint)

        // Portless IPv6 literal MUST preserve closing `]` (never stripped as trailing punctuation)
        val portlessV6 = io.github.luissuarez.frama.domain.parseClipboardServerText(
            "https://[2001:db8::10]",
        )
        assertNotNull(portlessV6)
        assertEquals("https://[2001:db8::10]", portlessV6!!.serverUrl)
        assertEquals("Emby · 2001:db8::10", portlessV6.displayNameHint)

        // Outer bracket wrapper around IPv6 URL strips ONLY unmatched outer `]`
        val wrappedV6 = io.github.luissuarez.frama.domain.parseClipboardServerText(
            "[http://[fd00::1]]",
        )
        assertNotNull(wrappedV6)
        assertEquals("http://[fd00::1]", wrappedV6!!.serverUrl)

        // Bare host:port / IPv4:port / [IPv6]:port without scheme
        val bareLan = io.github.luissuarez.frama.domain.parseClipboardServerText("192.168.1.10:8096")
        assertNotNull(bareLan)
        assertEquals("http://192.168.1.10:8096", bareLan!!.serverUrl)

        val bareTls = io.github.luissuarez.frama.domain.parseClipboardServerText("nas.home.example:8920")
        assertNotNull(bareTls)
        assertEquals("https://nas.home.example:8920", bareTls!!.serverUrl)

        val bareV6 = io.github.luissuarez.frama.domain.parseClipboardServerText("[fd00::1]:8096")
        assertNotNull(bareV6)
        assertEquals("http://[fd00::1]:8096", bareV6!!.serverUrl)
    }

    @Test
    fun matchesImportedServerHintRejectsCrossServerAndProtocolMismatch() {
        val hintEmby = io.github.luissuarez.frama.domain.ImportedServerHint(
            name = "客厅 Emby",
            serverKind = ServerKind.EMBY,
            baseUrl = "https://cinema.home.example:8920",
            username = "alice",
            endpointUrls = listOf("http://nas.home.example:8096"),
        )
        // Same server on backup endpoint matches
        assertTrue(
            MobileAppStateHolder.matchesImportedServerHint(
                hint = hintEmby,
                request = io.github.luissuarez.frama.domain.ServerLoginRequest(
                    serverKind = ServerKind.EMBY,
                    serverUrl = "http://nas.home.example:8096/",
                    username = "alice",
                    password = "pw",
                ),
            ),
        )
        // Switched to different server or protocol MUST be rejected
        assertFalse(
            MobileAppStateHolder.matchesImportedServerHint(
                hint = hintEmby,
                request = io.github.luissuarez.frama.domain.ServerLoginRequest(
                    serverKind = ServerKind.JELLYFIN,
                    serverUrl = "https://cinema.home.example:8920",
                    username = "alice",
                    password = "pw",
                ),
            ),
        )
        assertFalse(
            MobileAppStateHolder.matchesImportedServerHint(
                hint = hintEmby,
                request = io.github.luissuarez.frama.domain.ServerLoginRequest(
                    serverKind = ServerKind.EMBY,
                    serverUrl = "https://other.home.example:8920",
                    username = "bob",
                    password = "pw",
                ),
            ),
        )
    }

    @Test
    fun encryptedImportSecondaryRoutesAndPendingQueueRemovalPreserveMultiServerMigration() {
        val secondary = MobileAppStateHolder.extractSecondaryImportEndpointUrls(
            primaryUrl = "https://cinema.home.example:8920/",
            candidateUrls = listOf(
                "https://cinema.home.example:8920",
                "http://nas.home.example:8096/",
                "https://[240e:390:1234::1]:8920",
                "http://nas.home.example:8096",
                "ftp://ignored.invalid",
            ),
        )
        assertEquals(
            listOf("http://nas.home.example:8096", "https://[240e:390:1234::1]:8920"),
            secondary,
        )

        val h1 = io.github.luissuarez.frama.domain.ImportedServerHint(
            name = "Emby 主服",
            serverKind = ServerKind.EMBY,
            baseUrl = "https://cinema.home.example:8920",
            username = "alice",
            endpointUrls = listOf("http://nas.home.example:8096"),
        )
        val h2 = io.github.luissuarez.frama.domain.ImportedServerHint(
            name = "Jellyfin 备服",
            serverKind = ServerKind.JELLYFIN,
            baseUrl = "http://nas.home.example:8096",
            username = "bob",
            endpointUrls = emptyList(),
        )
        val remaining = MobileAppStateHolder.removeLoggedInImportHint(
            pending = listOf(h1, h2),
            loggedInRequest = io.github.luissuarez.frama.domain.ServerLoginRequest(
                serverKind = ServerKind.EMBY,
                serverUrl = "https://cinema.home.example:8920/",
                username = "alice",
                password = "secret",
            ),
            matchedHint = h1,
        )
        assertEquals(listOf(h2), remaining)
    }

    @Test
    fun offlineDownloadStaleCanceledWorkerNeverMarksNewQueuedAttemptAsFailed() {
        // Stale worker (attempt 1) wakes up with IOException("Canceled") AFTER attempt 2 queued
        assertFalse(
            io.github.luissuarez.frama.mobile.platform.MobileOfflineDownloadManager.shouldRecordOfflineDownloadFailure(
                jobActive = false,
                currentAttemptId = 2L,
                myAttemptId = 1L,
                isCurrentActiveJob = false,
                currentStatus = io.github.luissuarez.frama.domain.OfflineDownloadStatus.QUEUED,
            ),
        )
        // Even if coroutineContext.isActive hasn't flipped yet, attemptId mismatch blocks FAILED overwrite
        assertFalse(
            io.github.luissuarez.frama.mobile.platform.MobileOfflineDownloadManager.shouldRecordOfflineDownloadFailure(
                jobActive = true,
                currentAttemptId = 2L,
                myAttemptId = 1L,
                isCurrentActiveJob = false,
                currentStatus = io.github.luissuarez.frama.domain.OfflineDownloadStatus.QUEUED,
            ),
        )
        // Genuine active worker failure on the current attempt IS recorded
        assertTrue(
            io.github.luissuarez.frama.mobile.platform.MobileOfflineDownloadManager.shouldRecordOfflineDownloadFailure(
                jobActive = true,
                currentAttemptId = 2L,
                myAttemptId = 2L,
                isCurrentActiveJob = true,
                currentStatus = io.github.luissuarez.frama.domain.OfflineDownloadStatus.DOWNLOADING,
            ),
        )
    }

    @Test
    fun trailingNetworkRecoveryGuardSkipsSpuriousFireWhenOfflineAgain() {
        assertFalse(
            io.github.luissuarez.frama.platform.shouldFireTrailingRecovery(
                registered = true,
                hasInternetNow = false,
            ),
        )
        assertFalse(
            io.github.luissuarez.frama.platform.shouldFireTrailingRecovery(
                registered = false,
                hasInternetNow = true,
            ),
        )
        assertTrue(
            io.github.luissuarez.frama.platform.shouldFireTrailingRecovery(
                registered = true,
                hasInternetNow = true,
            ),
        )
    }

    @Test
    fun offlineDownloadDispositionReplacesSourceOnSwitchAndNeverSplicesPartFiles() {
        // Switching from COMPLETED source A to source B MUST trigger full replacement, never silent ALREADY_COMPLETED
        assertEquals(
            io.github.luissuarez.frama.mobile.platform.MobileOfflineDownloadManager.ExistingOfflineDisposition.REPLACE_SOURCE_AND_DOWNLOAD,
            io.github.luissuarez.frama.mobile.platform.MobileOfflineDownloadManager.resolveExistingOfflineDownloadDisposition(
                existingStatus = OfflineDownloadStatus.COMPLETED,
                existingCompletedReadable = true,
                existingActiveJob = false,
                existingSourceId = "src-4k",
                requestedSourceId = "src-1080p",
            ),
        )
        // Switching from PAUSED source A (with `.part` on disk) to source B MUST trigger replacement to wipe `.part`
        assertEquals(
            io.github.luissuarez.frama.mobile.platform.MobileOfflineDownloadManager.ExistingOfflineDisposition.REPLACE_SOURCE_AND_DOWNLOAD,
            io.github.luissuarez.frama.mobile.platform.MobileOfflineDownloadManager.resolveExistingOfflineDownloadDisposition(
                existingStatus = OfflineDownloadStatus.PAUSED,
                existingCompletedReadable = false,
                existingActiveJob = false,
                existingSourceId = "src-4k",
                requestedSourceId = "src-1080p",
            ),
        )
        // Same COMPLETED source returns ALREADY_COMPLETED cleanly (no false "enqueued" toast)
        assertEquals(
            io.github.luissuarez.frama.mobile.platform.MobileOfflineDownloadManager.ExistingOfflineDisposition.ALREADY_COMPLETED,
            io.github.luissuarez.frama.mobile.platform.MobileOfflineDownloadManager.resolveExistingOfflineDownloadDisposition(
                existingStatus = OfflineDownloadStatus.COMPLETED,
                existingCompletedReadable = true,
                existingActiveJob = false,
                existingSourceId = "src-4k",
                requestedSourceId = "src-4k",
            ),
        )
        // Active job on same source returns ALREADY_ACTIVE
        assertEquals(
            io.github.luissuarez.frama.mobile.platform.MobileOfflineDownloadManager.ExistingOfflineDisposition.ALREADY_ACTIVE,
            io.github.luissuarez.frama.mobile.platform.MobileOfflineDownloadManager.resolveExistingOfflineDownloadDisposition(
                existingStatus = OfflineDownloadStatus.DOWNLOADING,
                existingCompletedReadable = false,
                existingActiveJob = true,
                existingSourceId = "src-4k",
                requestedSourceId = "src-4k",
            ),
        )
        // Resuming PAUSED on same source continues cleanly
        assertEquals(
            io.github.luissuarez.frama.mobile.platform.MobileOfflineDownloadManager.ExistingOfflineDisposition.START_OR_RESUME,
            io.github.luissuarez.frama.mobile.platform.MobileOfflineDownloadManager.resolveExistingOfflineDownloadDisposition(
                existingStatus = OfflineDownloadStatus.PAUSED,
                existingCompletedReadable = false,
                existingActiveJob = false,
                existingSourceId = "src-4k",
                requestedSourceId = "src-4k",
            ),
        )
    }

    @Test
    fun parseClipboardServerTextHandlesChinesePunctuationColonPrefixedBareAddressesAndPortlessIpv6() {
        val cnColonIpv4 = io.github.luissuarez.frama.domain.parseClipboardServerText(
            "地址：192.168.1.10:8096 账号：demo",
        )
        assertNotNull(cnColonIpv4)
        assertEquals("http://192.168.1.10:8096", cnColonIpv4!!.serverUrl)
        assertEquals("demo", cnColonIpv4.username)

        val asciiColonDomain = io.github.luissuarez.frama.domain.parseClipboardServerText(
            "服务器:emby.home.example:8920",
        )
        assertNotNull(asciiColonDomain)
        assertEquals("https://emby.home.example:8920", asciiColonDomain!!.serverUrl)

        val cnWrappedParens = io.github.luissuarez.frama.domain.parseClipboardServerText(
            "（https://cinema.home.example:8920）",
        )
        assertNotNull(cnWrappedParens)
        assertEquals("https://cinema.home.example:8920", cnWrappedParens!!.serverUrl)

        val cnSemicolon = io.github.luissuarez.frama.domain.parseClipboardServerText(
            "https://cinema.home.example:8920；账号：demo",
        )
        assertNotNull(cnSemicolon)
        assertEquals("https://cinema.home.example:8920", cnSemicolon!!.serverUrl)
        assertEquals("demo", cnSemicolon.username)

        val barePortlessV6 = io.github.luissuarez.frama.domain.parseClipboardServerText(
            "地址：[2001:db8::10]",
        )
        assertNotNull(barePortlessV6)
        assertEquals("http://[2001:db8::10]", barePortlessV6!!.serverUrl)
        assertEquals("Emby · 2001:db8::10", barePortlessV6.displayNameHint)

        val cnQuotes = io.github.luissuarez.frama.domain.parseClipboardServerText("“192.168.1.10:8096”")
        assertNotNull(cnQuotes)
        assertEquals("http://192.168.1.10:8096", cnQuotes!!.serverUrl)

        val cnCornerBracket = io.github.luissuarez.frama.domain.parseClipboardServerText("「nas.local:8096」")
        assertNotNull(cnCornerBracket)
        assertEquals("http://nas.local:8096", cnCornerBracket!!.serverUrl)

        val adjacentCjk = io.github.luissuarez.frama.domain.parseClipboardServerText("地址192.168.1.10:8096")
        assertNotNull(adjacentCjk)
        assertEquals("http://192.168.1.10:8096", adjacentCjk!!.serverUrl)
    }

    @Test
    fun shouldRebuildOnlineSessionOnSeekOrResumeGuardsEndedAndTerminatedOnlineStreams() {
        // Terminated / ENDED online sessions MUST rebuild a fresh clientSessionId on seek or resume
        assertTrue(
            MobileAppStateHolder.shouldRebuildOnlineSessionOnSeekOrResume(
                isOffline = false,
                isSessionTerminated = true,
                transport = io.github.luissuarez.frama.player.TransportState.ENDED,
            ),
        )
        assertTrue(
            MobileAppStateHolder.shouldRebuildOnlineSessionOnSeekOrResume(
                isOffline = false,
                isSessionTerminated = true,
                transport = io.github.luissuarez.frama.player.TransportState.READY,
            ),
        )
        assertTrue(
            MobileAppStateHolder.shouldRebuildOnlineSessionOnSeekOrResume(
                isOffline = false,
                isSessionTerminated = false,
                transport = io.github.luissuarez.frama.player.TransportState.ENDED,
            ),
        )
        // Active online session does normal fast in-place seek
        assertFalse(
            MobileAppStateHolder.shouldRebuildOnlineSessionOnSeekOrResume(
                isOffline = false,
                isSessionTerminated = false,
                transport = io.github.luissuarez.frama.player.TransportState.PLAYING,
            ),
        )
        // Offline playback NEVER triggers online session rebuild
        assertFalse(
            MobileAppStateHolder.shouldRebuildOnlineSessionOnSeekOrResume(
                isOffline = true,
                isSessionTerminated = true,
                transport = io.github.luissuarez.frama.player.TransportState.ENDED,
            ),
        )
    }

    @Test
    fun isSwitchingOfflinePreferredVersionDetectsMultiEditionSeasonSwitch() {
        val existing4k = OfflineDownloadRecord(
            key = "p1::s1::show::ep1",
            profileId = "p1",
            serverId = "s1",
            itemId = "show",
            episodeId = "ep1",
            mediaSourceId = "src-4k",
            mediaSourceName = "4K REMUX 原盘",
            title = "星环纪元",
            subtitle = "S01E01",
            posterUrl = null,
            localFilePath = "/tmp/ep1.media",
            videoBadge = "4K HDR10 · HEVC",
            status = OfflineDownloadStatus.COMPLETED,
        )
        // Explicit source ID switch
        assertTrue(
            io.github.luissuarez.frama.mobile.platform.MobileOfflineDownloadManager.isSwitchingOfflinePreferredVersion(
                existing = existing4k,
                requestedSourceId = "src-1080p",
                preferredSourceName = null,
                preferredSourceBadge = null,
            ),
        )
        // Sibling episode season cache switch via preferredSourceName / badge (no explicit epSourceId)
        assertTrue(
            io.github.luissuarez.frama.mobile.platform.MobileOfflineDownloadManager.isSwitchingOfflinePreferredVersion(
                existing = existing4k,
                requestedSourceId = null,
                preferredSourceName = "移动轻量版 · 1080p",
                preferredSourceBadge = "1080p · H264",
            ),
        )
        // Same edition stays untouched
        assertFalse(
            io.github.luissuarez.frama.mobile.platform.MobileOfflineDownloadManager.isSwitchingOfflinePreferredVersion(
                existing = existing4k,
                requestedSourceId = null,
                preferredSourceName = "4K REMUX 原盘",
                preferredSourceBadge = "4K HDR10 · HEVC",
            ),
        )
        // Single-version or unspecified preference does not falsely block local offline hit
        assertFalse(
            io.github.luissuarez.frama.mobile.platform.MobileOfflineDownloadManager.isSwitchingOfflinePreferredVersion(
                existing = existing4k,
                requestedSourceId = null,
                preferredSourceName = null,
                preferredSourceBadge = null,
            ),
        )
    }

    @Test
    fun pickBestEpisodeFromListPrefersOfflineProgressAheadOfCloud() {
        val ep1 = io.github.luissuarez.frama.domain.EpisodeItem(
            id = "ep-1",
            title = "第一集",
            seasonNumber = 1,
            episodeNumber = 1,
            overview = null,
            posterUrl = null,
            durationMs = 1_000_000L,
            resumePositionMs = 0L,
            playedPercentage = 0.0,
        )
        val ep2 = io.github.luissuarez.frama.domain.EpisodeItem(
            id = "ep-2",
            title = "第二集",
            seasonNumber = 1,
            episodeNumber = 2,
            overview = null,
            posterUrl = null,
            durationMs = 1_000_000L,
            resumePositionMs = 0L,
            playedPercentage = 0.0,
        )
        val ep3 = io.github.luissuarez.frama.domain.EpisodeItem(
            id = "ep-3",
            title = "第三集",
            seasonNumber = 1,
            episodeNumber = 3,
            overview = null,
            posterUrl = null,
            durationMs = 1_000_000L,
            resumePositionMs = 0L,
            playedPercentage = 0.0,
        )
        // Offline subway watch completed ep-1 (>=95%) and progressed mid-way into ep-2 before sync
        val pickedInProgress = MobileAppStateHolder.pickBestEpisodeFromList(
            episodes = listOf(ep1, ep2, ep3),
            offlineResumeByEpisodeId = mapOf(
                "ep-1" to 970_000L,
                "ep-2" to 420_000L,
            ),
        )
        assertEquals("ep-2", pickedInProgress?.id)

        // When both ep-1 and ep-2 are completed offline, advance directly to unplayed ep-3
        val pickedNextUnplayed = MobileAppStateHolder.pickBestEpisodeFromList(
            episodes = listOf(ep1, ep2, ep3),
            offlineResumeByEpisodeId = mapOf(
                "ep-1" to 980_000L,
                "ep-2" to 960_000L,
            ),
        )
        assertEquals("ep-3", pickedNextUnplayed?.id)
    }

    @Test
    fun offlineIndexAtomicWriteCreatesBackupAndPreventsSweepOnDoubleCorruption() {
        val dir = java.nio.file.Files.createTempDirectory("frama-offline-idx-test").toFile()
        try {
            val primary = java.io.File(dir, "index.json")
            val backup = java.io.File(dir, "index.json.bak")

            val strictArrayParser: (String) -> List<String> = { raw ->
                val trimmed = raw.trim()
                require(trimmed.startsWith("[") && trimmed.endsWith("]")) { "Invalid JSON array" }
                Regex("\"key\":\"([^\"]+)\"").findAll(trimmed).map { it.groupValues[1] }.toList()
            }

            // Fresh install: no index files -> neither corrupted nor recovered
            val fresh = io.github.luissuarez.frama.mobile.platform.MobileOfflineDownloadManager
                .readIndexPayloadWithBackupFallback(primary, backup, strictArrayParser)
            assertFalse(fresh.corrupted)
            assertFalse(fresh.recoveredFromBackup)
            assertNull(fresh.value)

            // Write snapshot v1 then v2 -> v1 is preserved in index.json.bak
            io.github.luissuarez.frama.mobile.platform.MobileOfflineDownloadManager
                .writeIndexPayloadAtomically(
                    primary,
                    backup,
                    """[{"key":"k1"}]""",
                    isValidPayload = { runCatching { strictArrayParser(it) }.isSuccess },
                )
            io.github.luissuarez.frama.mobile.platform.MobileOfflineDownloadManager
                .writeIndexPayloadAtomically(
                    primary,
                    backup,
                    """[{"key":"k1"},{"key":"k2"}]""",
                    isValidPayload = { runCatching { strictArrayParser(it) }.isSuccess },
                )
            assertTrue(primary.isFile)
            assertTrue(backup.isFile)

            // Corrupt primary index.json -> automatically falls back to valid index.json.bak
            primary.writeText("{truncated-json", Charsets.UTF_8)
            val recovered = io.github.luissuarez.frama.mobile.platform.MobileOfflineDownloadManager
                .readIndexPayloadWithBackupFallback(primary, backup, strictArrayParser)
            assertFalse(recovered.corrupted)
            assertTrue(recovered.recoveredFromBackup)
            assertEquals(listOf("k1"), recovered.value)

            // Corrupt BOTH primary and backup -> signals corrupted=true so startup NEVER wipes media files
            backup.writeText("{also-broken", Charsets.UTF_8)
            val broken = io.github.luissuarez.frama.mobile.platform.MobileOfflineDownloadManager
                .readIndexPayloadWithBackupFallback(primary, backup, strictArrayParser)
            assertTrue(broken.corrupted)
            assertNull(broken.value)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun resolveCellularResumeMediaSourceIdReleasesHighBitratePinWhenLighterEditionExists() {
        val src4k = io.github.luissuarez.frama.domain.MediaSourceSummary(
            id = "src-4k",
            name = "4K Remux",
            container = "mkv",
            sizeBytes = null,
            bitrate = 25_000_000L,
            videoBadge = "4K HDR10",
            supportsDirectPlay = true,
            supportsDirectStream = true,
        )
        val src720 = io.github.luissuarez.frama.domain.MediaSourceSummary(
            id = "src-720p",
            name = "移动轻量版",
            container = "mkv",
            sizeBytes = null,
            bitrate = 2_500_000L,
            videoBadge = "720p H264",
            supportsDirectPlay = true,
            supportsDirectStream = true,
        )
        val multiPlan = io.github.luissuarez.frama.player.PlaybackPlan(
            itemId = "m1",
            title = "Test",
            streamUrl = "https://media.example/stream",
            playSessionId = "ps1",
            mediaSourceId = "src-4k",
            mediaSources = listOf(src4k, src720),
        )
        // Multi-edition exceeding 8 Mbps cap -> return null so Rust Core auto-downscales to 720p direct play
        assertNull(
            MobileAppStateHolder.resolveCellularResumeMediaSourceId(
                plan = multiPlan,
                fallbackSourceId = "src-4k",
                cellularCapBps = 8_000_000L,
            ),
        )
        // Already playing the lightweight edition within cap -> keep pinned
        assertEquals(
            "src-720p",
            MobileAppStateHolder.resolveCellularResumeMediaSourceId(
                plan = multiPlan.copy(mediaSourceId = "src-720p"),
                fallbackSourceId = "src-720p",
                cellularCapBps = 8_000_000L,
            ),
        )
        // Single-edition video -> preserve source ID for server transcode negotiation
        assertEquals(
            "src-4k",
            MobileAppStateHolder.resolveCellularResumeMediaSourceId(
                plan = multiPlan.copy(mediaSources = listOf(src4k)),
                fallbackSourceId = "src-4k",
                cellularCapBps = 8_000_000L,
            ),
        )
    }

    @Test
    fun resolveOfflinePlaybackStartPositionMsHonorsCloudCompletedVsLocalBookmark() {
        // Finished on living-room TV -> reset stale local 30-min offline bookmark to 0
        assertEquals(
            0L,
            MobileAppStateHolder.resolveOfflinePlaybackStartPositionMs(
                startFromBeginning = false,
                localResumeMs = 1_800_000L,
                cloudState = MobileAppStateHolder.CloudResumeState.Completed,
            ),
        )
        // Cloud in-progress ahead of local -> merge forward
        assertEquals(
            2_400_000L,
            MobileAppStateHolder.resolveOfflinePlaybackStartPositionMs(
                startFromBeginning = false,
                localResumeMs = 1_800_000L,
                cloudState = MobileAppStateHolder.CloudResumeState.InProgress(2_400_000L),
            ),
        )
        // Offline / unknown cloud state -> preserve local offline bookmark
        assertEquals(
            1_800_000L,
            MobileAppStateHolder.resolveOfflinePlaybackStartPositionMs(
                startFromBeginning = false,
                localResumeMs = 1_800_000L,
                cloudState = MobileAppStateHolder.CloudResumeState.Unknown,
            ),
        )
        // Explicit restart always starts at 0
        assertEquals(
            0L,
            MobileAppStateHolder.resolveOfflinePlaybackStartPositionMs(
                startFromBeginning = true,
                localResumeMs = 1_800_000L,
                cloudState = MobileAppStateHolder.CloudResumeState.InProgress(2_400_000L),
            ),
        )
    }

    @Test
    fun ptNasCrossEpisodeEditionMatchingIgnoresEpisodeCodeAndFloatingBitrate() {
        val cachedEp2WebDl = OfflineDownloadRecord(
            key = "default::srv1::series1::ep2",
            profileId = "default",
            serverId = "srv1",
            itemId = "series1",
            episodeId = "ep2",
            mediaSourceId = "src-ep2-1080p",
            mediaSourceName = "Severance.S01E02.Half.Loop.1080p.WEB-DL.DDP5.1.H.264-GROUP.mkv",
            title = "S01E02",
            subtitle = null,
            posterUrl = null,
            localFilePath = "/tmp/ep2.media",
            videoBadge = "1080p · H264 · 7.9 Mbps",
            status = OfflineDownloadStatus.COMPLETED,
        )
        // Same edition across episodes with different S01E01 vs S01E02, episode title, and bitrate -> NOT switching!
        assertFalse(
            MobileOfflineDownloadManager.isSwitchingOfflinePreferredVersion(
                existing = cachedEp2WebDl,
                requestedSourceId = null,
                preferredSourceName = "Severance.S01E01.Good.News.1080p.WEB-DL.DDP5.1.H.264-GROUP.mkv",
                preferredSourceBadge = "1080p · H264 · 8.2 Mbps",
            ),
        )
        // Switching to 4K DV REMUX edition -> MUST detect switch!
        assertTrue(
            MobileOfflineDownloadManager.isSwitchingOfflinePreferredVersion(
                existing = cachedEp2WebDl,
                requestedSourceId = null,
                preferredSourceName = "Severance.S01E01.Good.News.2160p.UHD.BluRay.REMUX.DV.HEVC-GROUP.mkv",
                preferredSourceBadge = "4K · HEVC · DV · 64.5 Mbps",
            ),
        )
        // Same resolution/codec but distinct language/cut keyword ("国语配音版" vs "日语原声版") -> MUST detect switch!
        val cachedJpAudio = cachedEp2WebDl.copy(
            mediaSourceName = "鬼灭之刃 第02集 日语原声版 1080p",
            videoBadge = "1080p · H264 · 8.0 Mbps",
        )
        assertTrue(
            MobileOfflineDownloadManager.isSwitchingOfflinePreferredVersion(
                existing = cachedJpAudio,
                requestedSourceId = null,
                preferredSourceName = "鬼灭之刃 第01集 国语配音版 1080p",
                preferredSourceBadge = "1080p · H264 · 8.1 Mbps",
            ),
        )
        assertFalse(
            MobileOfflineDownloadManager.isSwitchingOfflinePreferredVersion(
                existing = cachedJpAudio,
                requestedSourceId = null,
                preferredSourceName = "鬼灭之刃 第01集 日语原声版 1080p",
                preferredSourceBadge = "1080p · H264 · 8.4 Mbps",
            ),
        )

        // Scoring matcher for "Cache Season" / episode handoff picks 1080p WEB-DL despite S01E01 vs S01E02 & bitrate drift!
        val ep2Sources = listOf(
            io.github.luissuarez.frama.domain.MediaSourceSummary(
                id = "src-ep2-4k",
                name = "Severance.S01E02.Half.Loop.2160p.UHD.BluRay.REMUX.DV.HEVC-GROUP.mkv",
                container = "mkv",
                sizeBytes = 32_000_000_000L,
                bitrate = 65_100_000L,
                videoBadge = "4K · HEVC · DV · 65.1 Mbps",
                supportsDirectPlay = true,
                supportsDirectStream = true,
            ),
            io.github.luissuarez.frama.domain.MediaSourceSummary(
                id = "src-ep2-1080p",
                name = "Severance.S01E02.Half.Loop.1080p.WEB-DL.DDP5.1.H.264-GROUP.mkv",
                container = "mkv",
                sizeBytes = 3_800_000_000L,
                bitrate = 7_900_000L,
                videoBadge = "1080p · H264 · 7.9 Mbps",
                supportsDirectPlay = true,
                supportsDirectStream = true,
            ),
        )
        assertEquals(
            "src-ep2-1080p",
            MobileOfflineDownloadManager.matchPreferredOfflineMediaSourceId(
                sources = ep2Sources,
                preferredName = "Severance.S01E01.Good.News.1080p.WEB-DL.DDP5.1.H.264-GROUP.mkv",
                preferredBadge = "1080p · H264 · 8.2 Mbps",
            ),
        )
    }

    @Test
    fun resolveRestoredOfflineRecordStatePromotesCompletedMediaAfterCrashWindow() {
        // Force-killed right after `.part -> .media` rename before index.json flushed COMPLETED -> promote to COMPLETED!
        val promoted = MobileOfflineDownloadManager.resolveRestoredOfflineRecordState(
            parsedStatus = OfflineDownloadStatus.DOWNLOADING,
            finalFileReadable = true,
            finalFileLength = 512_000_000L,
            partFileExists = false,
            partFileLength = 0L,
            storedBytes = 490_000_000L,
            totalBytes = 512_000_000L,
        )
        assertEquals(OfflineDownloadStatus.COMPLETED, promoted.status)
        assertEquals(512_000_000L, promoted.downloadedBytes)
        assertEquals(512_000_000L, promoted.totalBytes)
        assertTrue(promoted.promotedToCompleted)

        // Truncated `.media` that does NOT match expected totalBytes -> MUST remain PAUSED!
        val truncated = MobileOfflineDownloadManager.resolveRestoredOfflineRecordState(
            parsedStatus = OfflineDownloadStatus.DOWNLOADING,
            finalFileReadable = true,
            finalFileLength = 100_000L,
            partFileExists = false,
            partFileLength = 0L,
            storedBytes = 100_000L,
            totalBytes = 512_000_000L,
        )
        assertEquals(OfflineDownloadStatus.PAUSED, truncated.status)
        assertFalse(truncated.promotedToCompleted)

        // Normal interrupted download with `.part` still on disk -> PAUSED with latest `.part` byte length!
        val paused = MobileOfflineDownloadManager.resolveRestoredOfflineRecordState(
            parsedStatus = OfflineDownloadStatus.DOWNLOADING,
            finalFileReadable = false,
            finalFileLength = 0L,
            partFileExists = true,
            partFileLength = 250_000_000L,
            storedBytes = 200_000_000L,
            totalBytes = 512_000_000L,
        )
        assertEquals(OfflineDownloadStatus.PAUSED, paused.status)
        assertEquals(250_000_000L, paused.downloadedBytes)
        assertFalse(paused.promotedToCompleted)
    }

    @Test
    fun priorityOverrideDistinguishesBluRayRemuxFromBdripAndHandlesUnderscoresAndWordBoundaries() {
        val remuxSig = MobileOfflineDownloadManager.extractEditionSignature(
            name = "Show_S01E01_2160p.UHD.BluRay.REMUX.DV.HDR10.H.265-Group.mkv",
            badge = "4K · HEVC · 64.2 Mbps",
        )
        val bdripSig = MobileOfflineDownloadManager.extractEditionSignature(
            name = "Show_S01E01_2160p.UHD.BluRay.x265.HDR10-Group.mkv",
            badge = "4K · HEVC · 18.0 Mbps",
        )
        assertEquals("4k", remuxSig.resolution)
        assertEquals("remux", remuxSig.source)
        assertEquals("dv", remuxSig.dynamicRange)
        assertEquals("hevc", remuxSig.codec)
        assertEquals("bluray", bdripSig.source)
        assertFalse(remuxSig.normalizedName.contains("s01e01"))

        val cachedBdrip = OfflineDownloadRecord(
            key = "default::srv1::series1::ep2",
            profileId = "default",
            serverId = "srv1",
            itemId = "series1",
            episodeId = "ep2",
            mediaSourceId = "src-ep2-bdrip",
            mediaSourceName = "Show_S01E02_2160p.UHD.BluRay.x265.HDR10-Group.mkv",
            title = "S01E02",
            subtitle = null,
            posterUrl = null,
            localFilePath = "/tmp/ep2.media",
            videoBadge = "4K · HEVC · 17.8 Mbps",
            status = OfflineDownloadStatus.COMPLETED,
        )
        // BluRay.REMUX vs BluRay.x265 MUST be detected as switching editions (never hijacked!).
        assertTrue(
            MobileOfflineDownloadManager.isSwitchingOfflinePreferredVersion(
                existing = cachedBdrip,
                requestedSourceId = null,
                preferredSourceName = "Show_S01E01_2160p.UHD.BluRay.REMUX.DV.HDR10.H.265-Group.mkv",
                preferredSourceBadge = "4K · HEVC · 64.2 Mbps",
            ),
        )

        // Underscore naming + HD.1080p + reversed HDR10.DV vs DV.HDR10 + English subtitle words
        // ("Elite", "Climax", "Automobile") must NOT false-trigger distinct keywords or conflict!
        val cachedEp2Elite = cachedBdrip.copy(
            mediaSourceName = "Show_S01E02_Elite_Climax_HD.1080p.WEB-DL.HDR10.DV.H.264.mkv",
            videoBadge = "1080p · H264 · 7.9 Mbps",
        )
        val eliteSig = MobileOfflineDownloadManager.extractEditionSignature(
            cachedEp2Elite.mediaSourceName,
            cachedEp2Elite.videoBadge,
        )
        assertEquals("1080p", eliteSig.resolution)
        assertEquals("dv", eliteSig.dynamicRange)
        assertTrue(eliteSig.distinctKeywords.isEmpty())
        assertFalse(
            MobileOfflineDownloadManager.isSwitchingOfflinePreferredVersion(
                existing = cachedEp2Elite,
                requestedSourceId = null,
                preferredSourceName = "Show_S01E01_Automobile_1080p.WEB-DL.DV.HDR10.H.264.mkv",
                preferredSourceBadge = "1080p · H264 · 8.3 Mbps",
            ),
        )
    }

    @Test
    fun offlineCellularCapCompatibilityReusesLightweightCacheUnder5GAndRejects4kRemux() {
        val cached1080p = OfflineDownloadRecord(
            key = "default::srv1::m1::-",
            profileId = "default",
            serverId = "srv1",
            itemId = "m1",
            episodeId = null,
            mediaSourceId = "src-1080p",
            mediaSourceName = "Movie.1080p.WEB-DL.H264.mkv",
            title = "Movie",
            subtitle = null,
            posterUrl = null,
            localFilePath = "/tmp/m1.media",
            totalBytes = 2_250_000_000L, // ~5 Mbps for 60 min
            durationMs = 3_600_000L,
            videoBadge = "1080p · H264 · 5.0 Mbps",
            status = OfflineDownloadStatus.COMPLETED,
        )
        val cached4kRemux = cached1080p.copy(
            mediaSourceId = "src-4k",
            mediaSourceName = "Movie.2160p.UHD.BluRay.REMUX.DV.HEVC.mkv",
            totalBytes = 27_000_000_000L, // ~60 Mbps for 60 min
            videoBadge = "4K · HEVC · 60.0 Mbps",
        )
        assertTrue(
            MobileOfflineDownloadManager.isOfflineRecordCompatibleWithCellularCap(
                cached1080p,
                cellularCapBps = 8_000_000L,
            ),
        )
        assertFalse(
            MobileOfflineDownloadManager.isOfflineRecordCompatibleWithCellularCap(
                cached4kRemux,
                cellularCapBps = 8_000_000L,
            ),
        )
    }

    @Test
    fun offlineRewatchOfAlreadyWatchedMoviePreservesLocalBookmarkOnReconnect() {
        // Movie was ALREADY watched on cloud when cached (`cloudCompletedBaseline = true`):
        // offline rewatch progress (42 min) MUST survive reconnect even though cloud stays Completed!
        assertEquals(
            2_520_000L,
            MobileAppStateHolder.resolveOfflinePlaybackStartPositionMs(
                startFromBeginning = false,
                localResumeMs = 2_520_000L,
                cloudState = MobileAppStateHolder.CloudResumeState.Completed,
                cloudCompletedBaseline = true,
            ),
        )
        // Movie was unwatched when cached (`cloudCompletedBaseline = false`), then finished on TV:
        // stale local bookmark resets to 00:00.
        assertEquals(
            0L,
            MobileAppStateHolder.resolveOfflinePlaybackStartPositionMs(
                startFromBeginning = false,
                localResumeMs = 1_800_000L,
                cloudState = MobileAppStateHolder.CloudResumeState.Completed,
                cloudCompletedBaseline = false,
            ),
        )
    }

    @Test
    fun normalizeSystemBrightnessFractionPreventsOledDarkRoomSpike() {
        // Android 11+ float brightness takes precedence (0.06 stays 0.06).
        assertEquals(
            0.06f,
            io.github.luissuarez.frama.mobile.ui.normalizeSystemBrightnessFraction(
                systemFloatBrightness = 0.06f,
                systemIntBrightness = 200,
                deviceMaxIntBrightness = 4095,
            ),
            0.0001f,
        )
        // Legacy integer reading on a 4095-max OLED panel at raw=200 (~4.9%) clamps cleanly to 0.05f,
        // instead of mis-scaling by 255 and blinding the user at 78.4%!
        assertEquals(
            0.05f,
            io.github.luissuarez.frama.mobile.ui.normalizeSystemBrightnessFraction(
                systemFloatBrightness = null,
                systemIntBrightness = 200,
                deviceMaxIntBrightness = 4095,
            ),
            0.0001f,
        )
    }

    @Test
    fun udpDiscoveryHonorsProbeKindAndCustomHttpsPort() {
        val customNameJellyfin = """{"Name":"客厅私人影院","Address":"https://192.168.1.20:8443"}"""
        val parsed = io.github.luissuarez.frama.mobile.platform.LanServerDiscoveryManager.parseUdpDiscoveryPayload(
            rawJson = customNameJellyfin,
            verifiedSenderIp = "192.168.1.20",
            defaultKind = io.github.luissuarez.frama.domain.ServerKind.JELLYFIN,
        )
        assertNotNull(parsed)
        assertEquals(io.github.luissuarez.frama.domain.ServerKind.JELLYFIN, parsed!!.serverKind)
        assertEquals("https://192.168.1.20:8443", parsed.url)
        assertEquals(8443, parsed.port)
    }

    @Test
    fun isActivePlanWithinCellularCapGatesHighBitrateAndUnknownBitrateStreams() {
        val src4k = io.github.luissuarez.frama.domain.MediaSourceSummary(
            id = "src-4k",
            name = "4K REMUX",
            container = "mkv",
            sizeBytes = null,
            bitrate = 60_000_000L,
            videoBadge = "4K",
            supportsDirectPlay = true,
            supportsDirectStream = true,
        )
        val src720 = src4k.copy(id = "src-720", name = "720p", bitrate = 4_500_000L, videoBadge = "720p")
        val srcUnknown = src4k.copy(id = "src-unk", name = "Unknown", bitrate = null)
        val basePlan = io.github.luissuarez.frama.player.PlaybackPlan(
            itemId = "m1",
            title = "Movie",
            streamUrl = "https://media.example/stream",
            playSessionId = "ps1",
            mediaSourceId = "src-4k",
            mediaSources = listOf(src4k, src720, srcUnknown),
        )
        assertFalse(MobileAppStateHolder.isActivePlanWithinCellularCap(basePlan, 8_000_000L))
        assertTrue(MobileAppStateHolder.isActivePlanWithinCellularCap(basePlan.copy(mediaSourceId = "src-720"), 8_000_000L))
        assertFalse(MobileAppStateHolder.isActivePlanWithinCellularCap(basePlan.copy(mediaSourceId = "src-unk"), 8_000_000L))
    }

    @Test
    fun unicodeKanaEditionNamesArePreservedAcrossEpisodes() {
        val sig = MobileOfflineDownloadManager.extractEditionSignature(
            name = "アニメ S01E01 オーディオ日本語 1080p",
            badge = "1080p · H264",
        )
        assertTrue(sig.normalizedName.contains("アニメ"))
        assertTrue(sig.normalizedName.contains("オーディオ"))
    }
}
