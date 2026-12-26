package io.github.luissuarez.frama.ui

import io.github.luissuarez.frama.domain.HomeSection
import io.github.luissuarez.frama.domain.ItemDetail
import io.github.luissuarez.frama.domain.MediaCard
import io.github.luissuarez.frama.domain.ServerAuthContext
import io.github.luissuarez.frama.domain.ServerKind
import io.github.luissuarez.frama.domain.redactSensitiveText
import io.github.luissuarez.frama.domain.redactUrlOriginOnly
import io.github.luissuarez.frama.player.ExternalSubtitle
import io.github.luissuarez.frama.player.MAX_AUDIO_OFFSET_MS
import io.github.luissuarez.frama.player.MAX_SUBTITLE_OFFSET_MS
import io.github.luissuarez.frama.player.MIN_AUDIO_OFFSET_MS
import io.github.luissuarez.frama.player.MIN_SUBTITLE_OFFSET_MS
import io.github.luissuarez.frama.player.NativePlaybackPhase
import io.github.luissuarez.frama.player.PlaybackPlan
import io.github.luissuarez.frama.player.TransportState
import io.github.luissuarez.frama.player.applyAudioClockOffsetUs
import io.github.luissuarez.frama.player.applySubtitleRenderOffsetUs
import io.github.luissuarez.frama.player.clampAudioOffsetMs
import io.github.luissuarez.frama.player.clampSubtitleOffsetMs
import io.github.luissuarez.frama.player.computeBitmapCueLayout
import io.github.luissuarez.frama.player.computeEffectiveSubtitleBottomPadding
import io.github.luissuarez.frama.player.isAssSubtitleFormat
import io.github.luissuarez.frama.player.isLoopbackRelayUrl
import io.github.luissuarez.frama.player.planUsesLoopbackRelayOnly
import io.github.luissuarez.frama.player.resolveSessionPlaybackAuth
import io.github.luissuarez.frama.player.resolveTransportStateAfterNativeChange
import io.github.luissuarez.frama.player.selectAssRenderBudget
import io.github.luissuarez.frama.player.selectEffectivePlaybackUrl
import io.github.luissuarez.frama.player.selectEffectiveSubtitleUrl
import io.github.luissuarez.frama.player.shouldAutoPlayOnHotReload
import io.github.luissuarez.frama.player.shouldForcePcmForPlaybackSpeed
import io.github.luissuarez.frama.player.shouldResetMediaOffsetsForLoad
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PlaybackAndHomeBugfixTest {

    @Test
    fun verticalShelfScrollReservesBottomPaddingForPosterTitle() {
        val scrollDelta = calculateVerticalShelfScrollDistance(
            offset = 120f,
            size = 204f,
            containerSize = 324f,
            bottomSafeMargin = 48f,
        )
        assertEquals(48f, scrollDelta, 0.01f)

        val stableDelta = calculateVerticalShelfScrollDistance(
            offset = 40f,
            size = 204f,
            containerSize = 324f,
            bottomSafeMargin = 48f,
        )
        assertEquals(0f, stableDelta, 0.01f)
    }

    @Test
    fun horizontalShelfScrollReservesRightOverscanMarginSoLastCardNeverClips() {
        // Reproduces Bug: rightmost card sitting flush against container right edge (offset=656, size=304, container=960)
        // previously returned 0f scroll, clipping its 1.05x scaled focus border off screen.
        val scrollRight = calculateHorizontalShelfScrollDistance(
            offset = 656f,
            size = 304f,
            containerSize = 960f,
            startSafeMargin = 48f,
            endSafeMargin = 64f,
        )
        assertEquals(64f, scrollRight, 0.01f)

        // Card comfortably inside safe margins does not jitter-scroll.
        val stable = calculateHorizontalShelfScrollDistance(
            offset = 240f,
            size = 304f,
            containerSize = 960f,
            startSafeMargin = 48f,
            endSafeMargin = 64f,
        )
        assertEquals(0f, stable, 0.01f)

        // Leftmost card clipped past left overscan scrolls cleanly back into view.
        val scrollLeft = calculateHorizontalShelfScrollDistance(
            offset = 12f,
            size = 304f,
            containerSize = 960f,
            startSafeMargin = 48f,
            endSafeMargin = 64f,
        )
        assertEquals(-36f, scrollLeft, 0.01f)
    }

    @Test
    fun speedSwitchForcesPcmWhenAudioIsPassthroughOrUnknownDecoder() {
        assertFalse(shouldForcePcmForPlaybackSpeed(speed = 1.0f, isAudioPassthrough = true, hasAudioDecoder = false))
        assertTrue(shouldForcePcmForPlaybackSpeed(speed = 1.5f, isAudioPassthrough = true, hasAudioDecoder = false))
        assertTrue(shouldForcePcmForPlaybackSpeed(speed = 2.0f, isAudioPassthrough = false, hasAudioDecoder = false))
        assertTrue(shouldForcePcmForPlaybackSpeed(speed = 0.75f, isAudioPassthrough = true, hasAudioDecoder = true))

        assertFalse(shouldForcePcmForPlaybackSpeed(speed = 1.5f, isAudioPassthrough = false, hasAudioDecoder = true))
        assertFalse(shouldForcePcmForPlaybackSpeed(speed = 1.0f, isAudioPassthrough = false, hasAudioDecoder = true))
    }

    @Test
    fun subtitleBottomPaddingLiftsCleanlyAboveControlsAndUnlocksWhenSidePanelOpens() {
        // When side panel is open (controlsOverlayLift == 0f), user height options take immediate visible effect!
        assertEquals(0.04f, computeEffectiveSubtitleBottomPadding(0.04f, controlsOverlayLift = 0f), 0.001f)
        assertEquals(0.08f, computeEffectiveSubtitleBottomPadding(0.08f, controlsOverlayLift = 0f), 0.001f)
        assertEquals(0.16f, computeEffectiveSubtitleBottomPadding(0.16f, controlsOverlayLift = 0f), 0.001f)

        // When slim bottom bar is visible, subtitles lift cleanly above the bar without clipping.
        val lifted = computeEffectiveSubtitleBottomPadding(0.08f, controlsOverlayLift = 0.16f)
        assertEquals(0.16f, lifted, 0.001f)

        val alreadyHigh = computeEffectiveSubtitleBottomPadding(0.24f, controlsOverlayLift = 0.16f)
        assertEquals(0.24f, alreadyHigh, 0.001f)
    }

    @Test
    fun bitmapSubtitleLayoutScalesAndRepositionsPgsSubtitlesVisibly() {
        val standard = computeBitmapCueLayout(
            originalSizeFraction = 0.50f,
            originalHeightFraction = 0.10f,
            scale = 1.0f,
            effectiveBottomPadding = 0.08f,
        )
        val extraLargeHigh = computeBitmapCueLayout(
            originalSizeFraction = 0.50f,
            originalHeightFraction = 0.10f,
            scale = 1.65f,
            effectiveBottomPadding = 0.16f,
        )
        assertTrue(extraLargeHigh.sizeFraction > standard.sizeFraction)
        assertNotNull(extraLargeHigh.heightFraction)
        assertNotNull(standard.heightFraction)
        assertTrue(extraLargeHigh.heightFraction!! > standard.heightFraction!!)
        assertEquals(0.92f, standard.bottomLineFraction, 0.001f)
        assertEquals(0.84f, extraLargeHigh.bottomLineFraction, 0.001f)
    }

    @Test
    fun recoveryPositionUsesActiveEpisodeStartInsteadOfStaleFirstEpisodeResume() {
        // Episode 1 started at 35 min; after switching to Episode 2 (start=0ms) and playing 12s,
        // stream recovery must resume near 12s, NEVER jump to Episode 1's 35 min position.
        val ep2Recovery = resolveRecoveryPositionMs(
            currentPositionMs = 12_000L,
            activeItemStartPositionMs = 0L,
        )
        assertEquals(12_000L, ep2Recovery)

        // If recovery happens before first frame advances past current episode's resume point, keep current episode resume.
        val ep2PreFirstFrame = resolveRecoveryPositionMs(
            currentPositionMs = 0L,
            activeItemStartPositionMs = 90_000L,
        )
        assertEquals(90_000L, ep2PreFirstFrame)
    }

    @Test
    fun autoSkipIntroHidesOnlyIntroButtonAndPreservesOutroNextPrompt() {
        assertFalse(
            shouldShowSkipPromptOverlay(
                prompt = SkipPrompt.SkipIntro(targetMs = 90_000L),
                autoSkipIntro = true,
                drawerVisible = false,
                autoNextVisible = false,
                hasError = false,
            ),
        )
        assertTrue(
            shouldShowSkipPromptOverlay(
                prompt = SkipPrompt.SkipOutroToNext,
                autoSkipIntro = true,
                drawerVisible = false,
                autoNextVisible = false,
                hasError = false,
            ),
        )
        assertFalse(
            shouldShowSkipPromptOverlay(
                prompt = SkipPrompt.SkipOutroToNext,
                autoSkipIntro = false,
                drawerVisible = true,
                autoNextVisible = false,
                hasError = false,
            ),
        )
    }

    @Test
    fun sessionBoundPlaybackAuthEnforcesExpectedServerIdAndBlocksCrossAccountFallback() {
        val sessionCtx = ServerAuthContext(
            serverId = "srv-a:u1",
            originScheme = "https",
            originHost = "a.example.com",
            originPort = 443,
            authorizationHeader = "MediaBrowser Client=\"Frama\", Token=\"TOK_A\"",
        )
        val switchedGlobalCtx = ServerAuthContext(
            serverId = "srv-b:u2",
            originScheme = "https",
            originHost = "a.example.com",
            originPort = 443,
            authorizationHeader = "MediaBrowser Client=\"Frama\", Token=\"TOK_B\"",
        )
        assertEquals(
            sessionCtx,
            resolveSessionPlaybackAuth("srv-a:u1", sessionCtx) { switchedGlobalCtx },
        )
        // P1-03: When plan is bound to srv-a:u1 but authContext is missing/mismatched, MUST NOT fall back to srv-b:u2!
        assertEquals(
            null,
            resolveSessionPlaybackAuth("srv-a:u1", null) { switchedGlobalCtx },
        )
        assertEquals(
            null,
            resolveSessionPlaybackAuth("srv-a:u1", switchedGlobalCtx) { switchedGlobalCtx },
        )
        // Only when global auth matches the expected serverId may it be used.
        assertEquals(
            sessionCtx,
            resolveSessionPlaybackAuth("srv-a:u1", null) { sessionCtx },
        )
        // Unbound plan (expectedServerId == null) NEVER falls back to mutable global auth (P1-03).
        assertEquals(
            null,
            resolveSessionPlaybackAuth(null, null) { switchedGlobalCtx },
        )
        assertEquals(
            sessionCtx,
            resolveSessionPlaybackAuth(null, sessionCtx) { switchedGlobalCtx },
        )
    }

    @Test
    fun playerErrorStateSurvivesSubsequentIdleTransitionAndSuppressionReportsPaused() {
        // Reproduces Bug P1-6: ExoPlayer invokes onPlayerError() followed immediately by
        // onPlaybackStateChanged(STATE_IDLE); IDLE must NEVER wipe ERROR before recovery runs.
        assertEquals(
            TransportState.ERROR,
            resolveTransportStateAfterNativeChange(
                currentTransport = TransportState.ERROR,
                phase = NativePlaybackPhase.IDLE,
                playWhenReady = false,
                isPlaying = false,
            ),
        )
        // Normal IDLE transition when not in ERROR still yields IDLE.
        assertEquals(
            TransportState.IDLE,
            resolveTransportStateAfterNativeChange(
                currentTransport = TransportState.PAUSED,
                phase = NativePlaybackPhase.IDLE,
                playWhenReady = false,
                isPlaying = false,
            ),
        )
        // Explicit retry moving into BUFFERING cleanly exits ERROR.
        assertEquals(
            TransportState.BUFFERING,
            resolveTransportStateAfterNativeChange(
                currentTransport = TransportState.ERROR,
                phase = NativePlaybackPhase.BUFFERING,
                playWhenReady = true,
                isPlaying = false,
            ),
        )
        // Audio-focus suppression with playWhenReady=true must report PAUSED, not PLAYING.
        assertEquals(
            TransportState.PAUSED,
            resolveTransportStateAfterNativeChange(
                currentTransport = TransportState.PLAYING,
                phase = NativePlaybackPhase.READY,
                playWhenReady = true,
                isPlaying = false,
                isSuppressed = true,
            ),
        )
    }

    @Test
    fun mediaToggleKeyHoldGateAllowsSingleTogglePerPressEvenWhenInitialPressIsDebounced() {
        // Initial press succeeds and latches held=true.
        val first = evaluateMediaToggleKeyDown(isKeyHeld = false, elapsedSinceLastMs = null)
        assertTrue(first.shouldToggle)
        assertTrue(first.nextIsKeyHeld)

        // Repeated KeyDown while held MUST be blocked even after 1000ms (> 280ms debounce).
        val heldLong = evaluateMediaToggleKeyDown(isKeyHeld = true, elapsedSinceLastMs = 1_000L)
        assertFalse(heldLong.shouldToggle)
        assertTrue(heldLong.nextIsKeyHeld)

        // P2-02: Pressing again within debounce window (100ms) is rejected, AND still latches held=true
        // so continuing to hold past 280ms does NOT fire a delayed toggle until KeyUp resets held.
        val debouncedDown = evaluateMediaToggleKeyDown(isKeyHeld = false, elapsedSinceLastMs = 100L)
        assertFalse(debouncedDown.shouldToggle)
        assertTrue(debouncedDown.nextIsKeyHeld)
        val continuedHoldPastWindow = evaluateMediaToggleKeyDown(
            isKeyHeld = debouncedDown.nextIsKeyHeld,
            elapsedSinceLastMs = 500L,
        )
        assertFalse(continuedHoldPastWindow.shouldToggle)
        assertTrue(continuedHoldPastWindow.nextIsKeyHeld)

        // After KeyUp (held=false) and past debounce window, next press toggles cleanly.
        val nextPress = evaluateMediaToggleKeyDown(isKeyHeld = false, elapsedSinceLastMs = MEDIA_KEY_DEBOUNCE_MS)
        assertTrue(nextPress.shouldToggle)
        assertTrue(nextPress.nextIsKeyHeld)
    }

    @Test
    fun inFlightResolvePlaybackCancelsWhenHostStoppedOrSuperseded() {
        assertTrue(shouldStartResolvedPlayback(requestGeneration = 2L, currentGeneration = 2L, isHostStopped = false))
        assertFalse(shouldStartResolvedPlayback(requestGeneration = 2L, currentGeneration = 2L, isHostStopped = true))
        assertFalse(shouldStartResolvedPlayback(requestGeneration = 2L, currentGeneration = 3L, isHostStopped = false))
    }

    @Test
    fun subtitleAndAudioOffsetsClampTranslateNonNegativeAndResetAcrossItems() {
        assertEquals(MAX_SUBTITLE_OFFSET_MS, clampSubtitleOffsetMs(25_000L))
        assertEquals(MIN_SUBTITLE_OFFSET_MS, clampSubtitleOffsetMs(-25_000L))
        assertEquals(MAX_AUDIO_OFFSET_MS, clampAudioOffsetMs(900L))
        assertEquals(MIN_AUDIO_OFFSET_MS, clampAudioOffsetMs(-900L))

        // Positive subtitle offset delays subtitles (TextRenderer sees earlier positionUs).
        val baseUs = 1_000_005_000_000L
        assertEquals(baseUs, applySubtitleRenderOffsetUs(baseUs, 0L))
        assertEquals(baseUs - 1_250_000L, applySubtitleRenderOffsetUs(baseUs, 1_250L))
        assertEquals(baseUs + 750_000L, applySubtitleRenderOffsetUs(baseUs, -750L))
        assertEquals(0L, applySubtitleRenderOffsetUs(2_000_000L, 5_000L))
        assertEquals(Long.MIN_VALUE + 1L, applySubtitleRenderOffsetUs(Long.MIN_VALUE + 1L, 1_000L))

        // Positive audio offset delays audio relative to video (MediaClock reports later positionUs).
        assertEquals(baseUs, applyAudioClockOffsetUs(baseUs, 0L))
        assertEquals(baseUs + 150_000L, applyAudioClockOffsetUs(baseUs, 150L))
        assertEquals(baseUs - 200_000L, applyAudioClockOffsetUs(baseUs, -200L))
        assertEquals(0L, applyAudioClockOffsetUs(100_000L, -300L))
        assertEquals(Long.MIN_VALUE + 1L, applyAudioClockOffsetUs(Long.MIN_VALUE + 1L, 100L))

        // Cross-item isolation: reset on initial load or episode change, preserve on same-item source/sub reload.
        assertTrue(shouldResetMediaOffsetsForLoad(previousItemId = null, nextItemId = "ep-1"))
        assertTrue(shouldResetMediaOffsetsForLoad(previousItemId = "ep-1", nextItemId = "ep-2"))
        assertFalse(shouldResetMediaOffsetsForLoad(previousItemId = "ep-1", nextItemId = "ep-1"))

        assertEquals("默认 0.0s", formatSubtitleOffsetBadge(0L))
        assertEquals("+0.25s 延后", formatSubtitleOffsetBadge(250L))
        assertEquals("-1.5s 提前", formatSubtitleOffsetBadge(-1_500L))
        assertEquals("同步 0ms", formatAudioOffsetBadge(0L))
        assertEquals("+150ms 声音延后", formatAudioOffsetBadge(150L))
        assertEquals("-50ms 声音提前", formatAudioOffsetBadge(-50L))
    }

    @Test
    fun customSkipMarkersPreventOverlapLoopsAndRemoteSubtitleTabHonorsCapabilities() {
        val basePlan = PlaybackPlan(
            itemId = "ep-1",
            title = "Episode 1",
            streamUrl = "https://emby.example/video",
            playSessionId = "ps-1",
            mediaSourceId = "src-1",
            durationMs = 2_400_000L,
        )
        val valid = applyCustomSkipToPlan(
            plan = basePlan,
            customIntroEndMs = 95_000L,
            customOutroDurationMs = 110_000L,
        )
        assertEquals(0L, valid.introStartMs)
        assertEquals(95_000L, valid.introEndMs)
        assertEquals(2_290_000L, valid.outroStartMs)
        assertEquals(95_000L, valid.customIntroEndMs)
        assertEquals(110_000L, valid.customOutroDurationMs)

        // Short clip where intro_end + 15s > outro_start must drop outro to avoid skip-loop.
        val shortPlan = basePlan.copy(durationMs = 120_000L)
        val nonOverlapping = applyCustomSkipToPlan(
            plan = shortPlan,
            customIntroEndMs = 80_000L,
            customOutroDurationMs = 50_000L,
        )
        assertEquals(80_000L, nonOverlapping.introEndMs)
        assertEquals(null, nonOverlapping.outroStartMs)

        // Remote subtitle search tab is strictly visible ONLY for Emby & Jellyfin, hidden for Plex & fnOS.
        assertTrue(ServerKind.EMBY.defaultCapabilities().supportsRemoteSubtitleSearch)
        assertTrue(ServerKind.JELLYFIN.defaultCapabilities().supportsRemoteSubtitleSearch)
        assertFalse(ServerKind.PLEX.defaultCapabilities().supportsRemoteSubtitleSearch)
        assertFalse(ServerKind.FNOS.defaultCapabilities().supportsRemoteSubtitleSearch)
        assertTrue(SubtitlePanelSubTab.REMOTE in visibleSubtitleSubTabs(supportsRemoteSearch = true))
        assertFalse(SubtitlePanelSubTab.REMOTE in visibleSubtitleSubTabs(supportsRemoteSearch = false))
    }

    @Test
    fun assLibassBudgetCaps32BitLowRamDevicesAndDetectsMedia3TranscodedAssTracks() {
        // Sony 75X9500H (32-bit, 3GB) and TCL 85T7K (32-bit, 4GB) both receive tight 32MB/1080p cap.
        val sony32 = selectAssRenderBudget(is64BitProcess = false, totalRamMb = 3_072L)
        assertEquals(4_096, sony32.glyphCacheCount)
        assertEquals(32, sony32.memoryCacheMb)
        assertEquals(1_920 * 1_080, sony32.maxRenderPixels)

        val tcl32 = selectAssRenderBudget(is64BitProcess = false, totalRamMb = 4_096L)
        assertEquals(32, tcl32.memoryCacheMb)

        // 64-bit device with <= 3.5GB RAM stays on 32MB; > 3.5GB expands to 64MB while keeping 1080p overlay cap.
        val lowRam64 = selectAssRenderBudget(is64BitProcess = true, totalRamMb = 3_072L)
        assertEquals(32, lowRam64.memoryCacheMb)
        val highRam64 = selectAssRenderBudget(is64BitProcess = true, totalRamMb = 8_192L)
        assertEquals(8_192, highRam64.glyphCacheCount)
        assertEquals(64, highRam64.memoryCacheMb)
        assertEquals(1_920 * 1_080, highRam64.maxRenderPixels)

        // Format detection covers raw text/x-ssa, Media3 transcoded cues with codecs=text/x-ssa, and rejects SRT/PGS.
        assertTrue(isAssSubtitleFormat(mimeType = "text/x-ssa", codec = null))
        assertTrue(isAssSubtitleFormat(mimeType = "application/x-media3-cues", codec = "text/x-ssa"))
        assertTrue(isAssSubtitleFormat(mimeType = null, codec = "ASS"))
        assertFalse(isAssSubtitleFormat(mimeType = "application/x-subrip", codec = "SRT"))
        assertFalse(isAssSubtitleFormat(mimeType = "application/pgs", codec = "PGS"))
    }

    @Test
    fun loopbackRelayUrlValidationAndSelectionRespectSecurityBoundaries() {
        val validVideo = "http://127.0.0.1:43210/r/0123456789abcdef0123456789abcdef"
        val validSub = "http://127.0.0.1:43210/r/fedcba9876543210fedcba9876543210"
        assertTrue(isLoopbackRelayUrl(validVideo))

        // Reject lookalike hosts, embedded userinfo, non-32-hex tokens, port 0, query strings, or non-loopback hosts.
        assertFalse(isLoopbackRelayUrl("http://127.0.0.1.evil.com:43210/r/0123456789abcdef0123456789abcdef"))
        assertFalse(isLoopbackRelayUrl("http://127.0.0.1:80@evil.com/r/0123456789abcdef0123456789abcdef"))
        assertFalse(isLoopbackRelayUrl("http://127.0.0.1:0/r/0123456789abcdef0123456789abcdef"))
        assertFalse(isLoopbackRelayUrl("http://127.0.0.1:43210/r/short"))
        assertFalse(isLoopbackRelayUrl("$validVideo?extra=1"))
        assertFalse(isLoopbackRelayUrl("https://127.0.0.1:43210/r/0123456789abcdef0123456789abcdef"))

        val relayPlan = PlaybackPlan(
            itemId = "m-1",
            title = "Relay Movie",
            streamUrl = "https://emby.example/Videos/m-1/stream",
            relayStreamUrl = validVideo,
            playSessionId = "ps-1",
            mediaSourceId = "src-1",
            externalSubtitles = listOf(
                ExternalSubtitle(
                    id = "ext-2",
                    label = "简中特效",
                    language = "chi",
                    format = "ass",
                    mimeType = "text/x-ssa",
                    url = "https://emby.example/Subtitles/2.ass",
                    relayUrl = validSub,
                ),
            ),
        )
        assertEquals(validVideo, selectEffectivePlaybackUrl(relayPlan))
        assertEquals(validSub, selectEffectiveSubtitleUrl(relayPlan.externalSubtitles.first()))
        assertTrue(planUsesLoopbackRelayOnly(relayPlan))

        // Partial relay (subtitle missing relayUrl) must fall back to keeping bound auth.
        val partialPlan = relayPlan.copy(
            externalSubtitles = listOf(relayPlan.externalSubtitles.first().copy(relayUrl = null)),
        )
        assertFalse(planUsesLoopbackRelayOnly(partialPlan))
        assertEquals("https://emby.example/Subtitles/2.ass", selectEffectiveSubtitleUrl(partialPlan.externalSubtitles.first()))

        // Direct mode falls back cleanly to original streamUrl.
        val directPlan = relayPlan.copy(relayStreamUrl = null, externalSubtitles = emptyList())
        assertEquals("https://emby.example/Videos/m-1/stream", selectEffectivePlaybackUrl(directPlan))
        assertFalse(planUsesLoopbackRelayOnly(directPlan))

        // Redaction masks relay grant tokens without mangling short paths.
        val redacted = redactSensitiveText("Playback failed on $validVideo (502)")
        assertFalse(redacted.contains("0123456789abcdef0123456789abcdef"))
        assertTrue(redacted.contains("/r/REDACTED"))
        assertEquals("https://example.com/r/short", redactSensitiveText("https://example.com/r/short"))
    }

    @Test
    fun customSkipRestoresServerChaptersOnClearAndSubtitleHotReloadGuardsSourceSessionGen() {
        val withChapters = PlaybackPlan(
            itemId = "ep-ch",
            title = "Episode Chapters",
            streamUrl = "https://emby.example/video",
            playSessionId = "ps-ch",
            mediaSourceId = "src-a",
            durationMs = 2_400_000L,
            introStartMs = 0L,
            introEndMs = 85_000L,
            outroStartMs = 2_250_000L,
            chapterIntroStartMs = 0L,
            chapterIntroEndMs = 85_000L,
            chapterOutroStartMs = 2_250_000L,
        )

        // Setting ONLY custom intro preserves server chapter outro!
        val introOnly = applyCustomSkipToPlan(
            plan = withChapters,
            customIntroEndMs = 110_000L,
            customOutroDurationMs = null,
        )
        assertEquals(0L, introOnly.introStartMs)
        assertEquals(110_000L, introOnly.introEndMs)
        assertEquals(2_250_000L, introOnly.outroStartMs)

        // Clearing custom skip immediately restores BOTH server chapter intro and outro without re-resolve!
        val restored = applyCustomSkipToPlan(
            plan = introOnly,
            customIntroEndMs = null,
            customOutroDurationMs = null,
        )
        assertEquals(0L, restored.introStartMs)
        assertEquals(85_000L, restored.introEndMs)
        assertEquals(2_250_000L, restored.outroStartMs)

        // Invalid custom intro exceeding duration falls back to server chapter intro (matching Rust Core).
        val shortWithChapters = withChapters.copy(durationMs = 100_000L)
        val invalidIntro = applyCustomSkipToPlan(
            plan = shortWithChapters,
            customIntroEndMs = 95_000L,
            customOutroDurationMs = null,
        )
        assertEquals(85_000L, invalidIntro.introEndMs)

        // P2-04: subtitle download hot-reload rejects source switch, generation change, session change, or host stop.
        assertTrue(
            shouldHotReloadAfterSubtitleDownload(
                targetItemId = "ep-1",
                activeItemId = "ep-1",
                targetSourceId = "src-a",
                currentSourceId = "src-a",
                expectedClientSessionId = "cid-1",
                activeClientSessionId = "cid-1",
                capturedGeneration = 3L,
                currentGeneration = 3L,
                isHostStopped = false,
            ),
        )
        assertFalse(
            shouldHotReloadAfterSubtitleDownload(
                targetItemId = "ep-1",
                activeItemId = "ep-1",
                targetSourceId = "src-a",
                currentSourceId = "src-b",
                expectedClientSessionId = "cid-1",
                activeClientSessionId = "cid-1",
                capturedGeneration = 3L,
                currentGeneration = 3L,
                isHostStopped = false,
            ),
        )
        assertFalse(
            shouldHotReloadAfterSubtitleDownload(
                targetItemId = "ep-1",
                activeItemId = "ep-1",
                targetSourceId = "src-a",
                currentSourceId = "src-a",
                expectedClientSessionId = "cid-1",
                activeClientSessionId = "cid-2",
                capturedGeneration = 3L,
                currentGeneration = 3L,
                isHostStopped = false,
            ),
        )
        assertFalse(
            shouldHotReloadAfterSubtitleDownload(
                targetItemId = "ep-1",
                activeItemId = "ep-1",
                targetSourceId = "src-a",
                currentSourceId = "src-a",
                expectedClientSessionId = "cid-1",
                activeClientSessionId = "cid-1",
                capturedGeneration = 3L,
                currentGeneration = 4L,
                isHostStopped = false,
            ),
        )

        // P2-02: paused user seeking into BUFFERING state (playWhenReady=false) must NOT resume playback on hot-reload!
        assertFalse(shouldAutoPlayOnHotReload(playWhenReady = false, transport = TransportState.BUFFERING))
        assertFalse(shouldAutoPlayOnHotReload(playWhenReady = false, transport = TransportState.PAUSED))
        assertFalse(shouldAutoPlayOnHotReload(playWhenReady = true, transport = TransportState.PAUSED))
        assertFalse(shouldAutoPlayOnHotReload(playWhenReady = true, transport = TransportState.ENDED))
        assertTrue(shouldAutoPlayOnHotReload(playWhenReady = true, transport = TransportState.BUFFERING))
        assertTrue(shouldAutoPlayOnHotReload(playWhenReady = true, transport = TransportState.PLAYING))

        // P2-03: Kotlin redactSensitiveText strips URL userinfo (including legal RFC3986 punctuation like `,`, `'`, `)`, and multi-`@`) and CDN signature params.
        val unsafeUrl = "https://al,ice@corp:p'a)ss@cdn.example.com:8443/v.mkv?sig=TOPSECRET_SIG&X-Amz-Signature=AWS_SIG_1&custom_cdn_key=OPAQUE_KEY"
        val cleaned = redactSensitiveText("load failed: \"$unsafeUrl\"")
        assertFalse(cleaned.contains("al,ice"))
        assertFalse(cleaned.contains("p'a)ss"))
        assertFalse(cleaned.contains("TOPSECRET_SIG"))
        assertFalse(cleaned.contains("AWS_SIG_1"))
        assertTrue(cleaned.contains("https://REDACTED@cdn.example.com:8443"))

        // P2-03: PlaybackPlan & ExternalSubtitle toString() expose origin only (no userinfo, path, relay token, or arbitrary CDN query params).
        val relayHandle = "http://127.0.0.1:43210/r/0123456789abcdef0123456789abcdef"
        val debugPlan = withChapters.copy(
            streamUrl = unsafeUrl,
            relayStreamUrl = relayHandle,
            externalSubtitles = listOf(
                ExternalSubtitle(
                    id = "sub-1",
                    label = "中文",
                    language = "chi",
                    format = "ass",
                    mimeType = "text/x-ssa",
                    url = unsafeUrl,
                    relayUrl = relayHandle,
                ),
            ),
        )
        val planText = debugPlan.toString()
        val subText = debugPlan.externalSubtitles.first().toString()
        listOf(planText, subText).forEach { rendered ->
            assertTrue(rendered.contains("https://cdn.example.com:8443/<redacted>"))
            assertTrue(rendered.contains("http://127.0.0.1:43210/<redacted>"))
            assertFalse(rendered.contains("al,ice"))
            assertFalse(rendered.contains("OPAQUE_KEY"))
            assertFalse(rendered.contains("0123456789abcdef0123456789abcdef"))
        }
        assertEquals("<invalid-url-redacted>", redactUrlOriginOnly("not-a-valid-url"))
        assertEquals("<invalid-url-redacted>", redactUrlOriginOnly("ftp://user:pass@cdn.example.com/a"))

        // P2-03: quoted (double, single, and unclosed) credentials for ALL sensitive keys must be redacted.
        val quotedSamples = listOf(
            "request failed api_key=\"PLACEHOLDER_A\"" to "PLACEHOLDER_A",
            "invalid URL sig=\"PLACEHOLDER_B\"" to "PLACEHOLDER_B",
            "upstream X-Amz-Signature=\"PLACEHOLDER_C\"" to "PLACEHOLDER_C",
            "single quoted sig='PLACEHOLDER_SINGLE'" to "PLACEHOLDER_SINGLE",
            "unclosed double api_key=\"PLACEHOLDER_UNCLOSED_D" to "PLACEHOLDER_UNCLOSED_D",
            "unclosed single X-Amz-Signature='PLACEHOLDER_UNCLOSED_S" to "PLACEHOLDER_UNCLOSED_S",
        )
        quotedSamples.forEach { (raw, secret) ->
            val sanitized = redactSensitiveText(raw)
            assertFalse(sanitized.contains(secret), "quoted secret leaked in `$raw` -> `$sanitized`")
            assertTrue(sanitized.contains("REDACTED"), "expected REDACTED marker in `$sanitized`")
        }
    }

    @Test
    fun playerTopBannerClearsTopHeaderWhenOsdVisible() {
        assertEquals(30, resolvePlayerTopBannerTopPaddingDp(topHeaderVisible = false))
        assertTrue(
            resolvePlayerTopBannerTopPaddingDp(topHeaderVisible = true) >= 108,
            "Top banner must sit below Cinema 3.0 3-row PlayerTopHeaderOverlay to prevent overlapping titles",
        )
    }

    @Test
    fun seekCommitStrategyDistinguishesInBufferAndOutOfBufferTargets() {
        // Forward target comfortably inside buffered window -> instant commit (0ms debounce).
        assertTrue(
            shouldCommitSeekImmediately(
                targetMs = 20_000L,
                currentPositionMs = 10_000L,
                bufferedPositionMs = 45_000L,
                backBufferWindowMs = 10_000L,
            ),
        )
        // Rewind target within back-buffer window -> instant commit (zero reconnect).
        assertTrue(
            shouldCommitSeekImmediately(
                targetMs = 20_000L,
                currentPositionMs = 30_000L,
                bufferedPositionMs = 60_000L,
                backBufferWindowMs = 10_000L,
            ),
        )
        // Rewind beyond back-buffer window -> debounce to coalesce rapid taps.
        assertFalse(
            shouldCommitSeekImmediately(
                targetMs = 15_000L,
                currentPositionMs = 30_000L,
                bufferedPositionMs = 60_000L,
                backBufferWindowMs = 10_000L,
            ),
        )
        // Forward target past buffered edge (or within 500ms safety margin) -> debounce.
        assertFalse(
            shouldCommitSeekImmediately(
                targetMs = 44_800L,
                currentPositionMs = 10_000L,
                bufferedPositionMs = 45_000L,
                backBufferWindowMs = 10_000L,
            ),
        )
        assertFalse(
            shouldCommitSeekImmediately(
                targetMs = 60_000L,
                currentPositionMs = 10_000L,
                bufferedPositionMs = 45_000L,
                backBufferWindowMs = 10_000L,
            ),
        )
        // Cold start before any buffer is ready -> forward jump must debounce, seeking to 0s is instant.
        assertFalse(
            shouldCommitSeekImmediately(
                targetMs = 10_000L,
                currentPositionMs = 0L,
                bufferedPositionMs = 0L,
                backBufferWindowMs = 10_000L,
            ),
        )
        assertTrue(
            shouldCommitSeekImmediately(
                targetMs = 0L,
                currentPositionMs = 0L,
                bufferedPositionMs = 0L,
                backBufferWindowMs = 10_000L,
            ),
        )
    }

    @Test
    fun detailBackdropUsesParentSeriesOrEpisodeLandscapeStillInsteadOfVerticalPosterBox() {
        fun sampleDetail(
            id: String,
            itemType: String,
            posterUrl: String?,
            backdropUrl: String?,
        ) = ItemDetail(
            id = id,
            title = id,
            itemType = itemType,
            overview = null,
            year = 2026,
            rating = 8.0f,
            genres = emptyList(),
            posterUrl = posterUrl,
            backdropUrl = backdropUrl,
            durationMs = 2_400_000L,
            resumePositionMs = 0L,
            playedPercentage = null,
            isPlayed = false,
            isFavorite = false,
            seriesId = if (itemType == "Episode") "series-1" else null,
            seasonId = null,
            mediaSources = emptyList(),
            preferredMediaSourceId = null,
            people = emptyList(),
        )

        val episodeWithoutOwnBackdrop = sampleDetail(
            id = "ep-2",
            itemType = "Episode",
            posterUrl = "https://emby.local/Items/ep-2/Images/Primary?maxWidth=720",
            backdropUrl = null,
        )
        val parentSeriesWithBackdrop = sampleDetail(
            id = "series-1",
            itemType = "Series",
            posterUrl = "https://emby.local/Items/series-1/Images/Primary?maxWidth=720",
            backdropUrl = "https://emby.local/Items/series-1/Images/Backdrop/0?maxWidth=1280",
        )
        val parentSeriesWithoutBackdrop = parentSeriesWithBackdrop.copy(backdropUrl = null)

        // Episode inherits parent series widescreen backdrop first.
        assertEquals(
            parentSeriesWithBackdrop.backdropUrl,
            resolveDetailBackdropUrl(episodeWithoutOwnBackdrop, parentSeriesWithBackdrop),
        )
        // Episode without own or parent backdrop falls back to its own 16:9 widescreen still (posterUrl).
        assertEquals(
            episodeWithoutOwnBackdrop.posterUrl,
            resolveDetailBackdropUrl(episodeWithoutOwnBackdrop, parentSeriesWithoutBackdrop),
        )
        // Poster-only Movie still yields null so its 2:3 vertical poster stays in the dedicated vertical slot.
        val posterOnlyMovie = sampleDetail(
            id = "mv-1",
            itemType = "Movie",
            posterUrl = "https://emby.local/Items/mv-1/Images/Primary?maxWidth=720",
            backdropUrl = null,
        )
        assertEquals(null, resolveDetailBackdropUrl(posterOnlyMovie, null))
    }

    @Test
    fun hubPreviewFillsFullTwoByFiveGridAndSignalsOnDemandLoadForUnloadedLibraries() {
        fun card(i: Int) = MediaCard(
            id = "item-$i",
            title = "影片 $i",
            subtitle = null,
            itemType = "Series",
            year = 2026,
            rating = 8.5f,
            posterUrl = null,
            backdropUrl = null,
            playedPercentage = null,
            resumePositionMs = 0L,
            durationMs = null,
        )

        val sectionItems = (1..15).map(::card)
        val latestSections = listOf(HomeSection(id = "lib-1", title = "综艺节目", items = sectionItems))

        // First 6 libraries reuse Home's latestSections up to 2x5 = 10 posters with zero extra fetches.
        val fromHome = resolveHubPreviewItems(
            libraryId = "lib-1",
            latestSections = latestSections,
            cachedPreviews = emptyMap(),
        )
        assertNotNull(fromHome)
        assertEquals(10, fromHome.size)
        assertEquals(HUB_PREVIEW_MAX_ITEMS, fromHome.size)

        // 7th+ library not in Home sections and not yet fetched returns null -> triggers debounced on-demand load.
        val uncachedSeventh = resolveHubPreviewItems(
            libraryId = "lib-7-asian-tv",
            latestSections = latestSections,
            cachedPreviews = emptyMap(),
        )
        assertEquals(null, uncachedSeventh)

        // Once loaded into session cache, 7th+ library serves up to 10 posters instantaneously.
        val cachedSeventh = resolveHubPreviewItems(
            libraryId = "lib-7-asian-tv",
            latestSections = latestSections,
            cachedPreviews = mapOf("lib-7-asian-tv" to (1..12).map(::card)),
        )
        assertNotNull(cachedSeventh)
        assertEquals(10, cachedSeventh.size)
    }
}
