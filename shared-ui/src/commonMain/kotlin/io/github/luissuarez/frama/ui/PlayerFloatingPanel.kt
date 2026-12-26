package io.github.luissuarez.frama.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.luissuarez.frama.domain.BackendCapabilities
import io.github.luissuarez.frama.domain.DeviceCapabilitySnapshot
import io.github.luissuarez.frama.domain.EpisodeItem
import io.github.luissuarez.frama.domain.EpisodePlaybackContext
import io.github.luissuarez.frama.domain.MediaSourceSummary
import io.github.luissuarez.frama.domain.PlaybackSelectionMemoryInput
import io.github.luissuarez.frama.domain.RemoteSubtitleCandidate
import io.github.luissuarez.frama.player.BufferPreset
import io.github.luissuarez.frama.player.PlaybackPlan
import io.github.luissuarez.frama.player.PlayerEngine
import io.github.luissuarez.frama.player.PlayerUiState
import io.github.luissuarez.frama.player.SubtitleAppearance
import io.github.luissuarez.frama.player.SubtitleStylePreset
import io.github.luissuarez.frama.ui.theme.FramaTokens
import kotlin.math.abs

/**
 * Cinema 2.2 Floating Right-Side Glass Card (280dp wide, 26dp right breathing margin,
 * clean single-column focus flow preserving bottom-center subtitle stage).
 */
@Composable
internal fun BoxScope.PlayerFloatingPanel(
    selectedTab: PlayerDrawerTab,
    plan: PlaybackPlan,
    activeItemId: String,
    uiState: PlayerUiState,
    engine: PlayerEngine,
    episodeContext: EpisodePlaybackContext,
    capabilities: BackendCapabilities,
    deviceCapabilities: DeviceCapabilitySnapshot = DeviceCapabilitySnapshot(),
    sidePanelFocusRequester: FocusRequester,
    onClosePanel: () -> Unit,
    onSelectPanelTab: (PlayerDrawerTab) -> Unit = {},
    onBannerMessage: (String) -> Unit,
    onSaveSelection: (PlaybackSelectionMemoryInput) -> Unit,
    onSaveCustomSkip: (introEndMs: Long?, outroDurationMs: Long?) -> Unit,
    onSearchRemoteSubtitles: suspend (language: String) -> List<RemoteSubtitleCandidate>,
    onDownloadRemoteSubtitle: (RemoteSubtitleCandidate) -> Unit,
    onSwitchEpisode: (EpisodeItem, Long) -> Unit,
    onSwitchMediaSource: (MediaSourceSummary) -> Unit,
    onBufferPresetSelected: (BufferPreset) -> Unit,
    onSubtitleAppearanceChanged: (SubtitleAppearance) -> Unit,
    onAssLibassEnabledChanged: (Boolean) -> Unit = {},
    savingCustomSkip: Boolean = false,
    downloadingRemoteSubId: String? = null,
) {
    val trackCatalog by engine.tracks.collectAsState()
    val resolvedSeriesId = plan.seriesId ?: episodeContext.seriesId
    var audioSubTab by remember(selectedTab) { mutableStateOf(AudioPanelSubTab.TRACKS) }
    var subtitleSubTab by remember(selectedTab) { mutableStateOf(SubtitlePanelSubTab.TRACKS) }
    val subTabs = remember(capabilities.supportsRemoteSubtitleSearch) {
        visibleSubtitleSubTabs(capabilities.supportsRemoteSubtitleSearch)
    }
    LaunchedEffect(subTabs) {
        if (subtitleSubTab !in subTabs) {
            subtitleSubTab = SubtitlePanelSubTab.TRACKS
        }
    }

    var remoteSubLang by remember(activeItemId) { mutableStateOf(RemoteSubtitleLang.CHINESE) }
    var remoteSubSearchNonce by remember(activeItemId) { mutableStateOf(0) }
    var remoteSubLoading by remember(activeItemId) { mutableStateOf(false) }
    var remoteSubError by remember(activeItemId) { mutableStateOf<String?>(null) }
    var remoteSubResults by remember(activeItemId) { mutableStateOf<List<RemoteSubtitleCandidate>>(emptyList()) }

    LaunchedEffect(
        selectedTab,
        subtitleSubTab,
        activeItemId,
        remoteSubLang,
        remoteSubSearchNonce,
        capabilities.supportsRemoteSubtitleSearch,
    ) {
        if (selectedTab != PlayerDrawerTab.SUBTITLE ||
            subtitleSubTab != SubtitlePanelSubTab.REMOTE ||
            !capabilities.supportsRemoteSubtitleSearch
        ) {
            return@LaunchedEffect
        }
        remoteSubLoading = true
        remoteSubError = null
        runCatching {
            onSearchRemoteSubtitles(remoteSubLang.apiCode)
        }.onSuccess { list ->
            remoteSubResults = list
        }.onFailure { err ->
            remoteSubError = err.message ?: "在线字幕搜索失败"
        }
        remoteSubLoading = false
    }

    val panelListState = rememberLazyListState()

    val panelMeta = when (selectedTab) {
        PlayerDrawerTab.AUDIO -> if (uiState.audioOffsetMs != 0L) {
            if (uiState.audioOffsetMs > 0L) "+${uiState.audioOffsetMs}ms" else "${uiState.audioOffsetMs}ms"
        } else {
            "${trackCatalog.audioTracks.size} 轨"
        }
        PlayerDrawerTab.SUBTITLE -> when {
            uiState.subtitleOffsetMs != 0L -> formatSubtitleOffsetBadge(uiState.subtitleOffsetMs).substringBefore(" ")
            trackCatalog.subtitleTracks.none { it.isSelected } -> "已关闭"
            else -> "${trackCatalog.subtitleTracks.size} 轨"
        }
        PlayerDrawerTab.EPISODES -> "${episodeContext.seasonEpisodes.size} 集"
        PlayerDrawerTab.SKIP -> when {
            plan.customIntroEndMs != null || plan.customOutroDurationMs != null -> "自定义"
            plan.introEndMs != null || plan.outroStartMs != null -> "章节"
            else -> "未设"
        }
        PlayerDrawerTab.SPEED -> formatSpeedShort(uiState.playbackSpeed)
        PlayerDrawerTab.SOURCE -> "${plan.mediaSources.size} 版本"
        PlayerDrawerTab.BUFFER -> playerBufferTitle(uiState.bufferPreset)
        PlayerDrawerTab.MORE -> "高级调节"
    }

    val initialFocusIndex = remember(
        selectedTab,
        audioSubTab,
        subtitleSubTab,
        trackCatalog,
        episodeContext.seasonEpisodes,
        activeItemId,
        uiState.playbackSpeed,
        plan.mediaSources,
        plan.mediaSourceId,
        uiState.bufferPreset,
    ) {
        when (selectedTab) {
            PlayerDrawerTab.AUDIO -> if (audioSubTab == AudioPanelSubTab.TRACKS) {
                trackCatalog.audioTracks.indexOfFirst { it.isSelected }.coerceAtLeast(0)
            } else {
                0
            }
            PlayerDrawerTab.SUBTITLE -> if (subtitleSubTab == SubtitlePanelSubTab.TRACKS) {
                val selIdx = trackCatalog.subtitleTracks.indexOfFirst { it.isSelected }
                if (selIdx >= 0) selIdx else trackCatalog.subtitleTracks.size
            } else {
                0
            }
            PlayerDrawerTab.EPISODES ->
                episodeContext.seasonEpisodes.indexOfFirst { it.id == activeItemId }.coerceAtLeast(0)
            PlayerDrawerTab.SKIP -> 0
            PlayerDrawerTab.SPEED ->
                SPEED_OPTIONS.indexOfFirst { abs(uiState.playbackSpeed - it) < 0.02f }.coerceAtLeast(0)
            PlayerDrawerTab.SOURCE ->
                plan.mediaSources.indexOfFirst { it.id == plan.mediaSourceId }.coerceAtLeast(0)
            PlayerDrawerTab.BUFFER ->
                BufferPreset.entries.indexOf(uiState.bufferPreset).coerceAtLeast(0)
            PlayerDrawerTab.MORE -> 0
        }
    }

    LaunchedEffect(selectedTab, audioSubTab, subtitleSubTab, initialFocusIndex) {
        if (initialFocusIndex > 0) {
            runCatching { panelListState.scrollToItem((initialFocusIndex - 1).coerceAtLeast(0)) }
        } else {
            runCatching { panelListState.scrollToItem(0) }
        }
    }

    Column(
        modifier = Modifier
            .align(Alignment.CenterEnd)
            .padding(end = PLAYER_FLOATING_PANEL_END_MARGIN_DP)
            .width(PLAYER_FLOATING_PANEL_WIDTH_DP)
            .heightIn(min = 172.dp, max = PLAYER_FLOATING_PANEL_MAX_HEIGHT_DP)
            .clip(FloatingPanelShape)
            .background(FloatingPanelBgBrush)
            .border(1.dp, FloatingPanelBorderBrush, FloatingPanelShape)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0x1CF5C542)),
                    contentAlignment = Alignment.Center,
                ) {
                    FramaVectorIcon(
                        kind = selectedTab.icon,
                        tint = FramaTokens.AccentGold,
                        size = 14.5.dp,
                    )
                }
                Text(
                    text = selectedTab.label,
                    style = MaterialTheme.typography.titleLarge.copy(
                        fontSize = 15.sp,
                        lineHeight = 19.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = FramaTokens.TextPrimary,
                    maxLines = 1,
                )
            }
            Box(
                modifier = Modifier
                    .clip(CompactPillShape)
                    .background(Color(0x14FFFFFF))
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            ) {
                Text(
                    text = panelMeta,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 11.sp,
                        lineHeight = 13.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    color = FramaTokens.TextPrimary.copy(alpha = 0.72f),
                    maxLines = 1,
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(Color(0x14FFFFFF)),
        )

        if (selectedTab == PlayerDrawerTab.AUDIO) {
            PlayerSegmentedTrack(modifier = Modifier.fillMaxWidth()) {
                AudioPanelSubTab.entries.forEach { tab ->
                    PlayerSegmentedCell(
                        title = tab.label,
                        selected = audioSubTab == tab,
                        modifier = Modifier.weight(1f),
                        onClick = { audioSubTab = tab },
                    )
                }
            }
        }

        if (selectedTab == PlayerDrawerTab.SUBTITLE) {
            PlayerSegmentedTrack(modifier = Modifier.fillMaxWidth()) {
                subTabs.forEach { tab ->
                    PlayerSegmentedCell(
                        title = tab.label,
                        selected = subtitleSubTab == tab,
                        modifier = Modifier.weight(1f),
                        onClick = { subtitleSubTab = tab },
                    )
                }
            }
        }

        LazyColumn(
            state = panelListState,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false),
            verticalArrangement = Arrangement.spacedBy(5.dp),
            contentPadding = PaddingValues(vertical = 2.dp),
        ) {
            when (selectedTab) {
                PlayerDrawerTab.AUDIO -> {
                    if (audioSubTab == AudioPanelSubTab.SYNC) {
                        audioSyncControls(
                            audioOffsetMs = uiState.audioOffsetMs,
                            firstFocusRequester = sidePanelFocusRequester,
                            onAudioOffsetChanged = { nextOffset ->
                                engine.setAudioOffsetMs(nextOffset)
                                onBannerMessage("音画同步：${formatAudioOffsetBadge(nextOffset)}")
                            },
                        )
                    } else if (trackCatalog.audioTracks.isEmpty()) {
                        item(key = "audio-empty") {
                            Text(
                                text = "暂无可切换音轨",
                                style = MaterialTheme.typography.bodyMedium,
                                color = FramaTokens.TextSecondary,
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                            )
                        }
                        item(key = "audio-close-fallback") {
                            PlayerSideOptionRow(
                                title = "返回控栏",
                                selected = false,
                                modifier = Modifier.focusRequester(sidePanelFocusRequester),
                                onClick = onClosePanel,
                            )
                        }
                    } else {
                        itemsIndexed(trackCatalog.audioTracks, key = { _, it -> it.id }) { idx, track ->
                            PlayerSideOptionRow(
                                title = track.label,
                                subtitle = formatTrackLanguageTag(track.language),
                                selected = track.isSelected,
                                modifier = if (idx == initialFocusIndex) {
                                    Modifier.focusRequester(sidePanelFocusRequester)
                                } else {
                                    Modifier
                                },
                                onClick = {
                                    engine.selectAudioTrack(track.id)
                                    onBannerMessage("音轨：${track.label}")
                                    onSaveSelection(
                                        PlaybackSelectionMemoryInput(
                                            itemId = plan.itemId,
                                            seriesId = resolvedSeriesId,
                                            mediaSourceId = plan.mediaSourceId,
                                            updateAudio = true,
                                            audioLanguage = track.language,
                                            audioLabel = track.label,
                                            audioCodec = track.codec,
                                            audioTrackIndex = track.streamIndex,
                                        ),
                                    )
                                },
                            )
                        }
                    }
                }

                PlayerDrawerTab.SUBTITLE -> {
                    val anySelected = trackCatalog.subtitleTracks.any { it.isSelected }
                    val subAppearance = uiState.subtitleAppearance

                    when (subtitleSubTab) {
                        SubtitlePanelSubTab.TRACKS -> {
                            if (trackCatalog.subtitleTracks.isEmpty()) {
                                item(key = "sub-empty-hint") {
                                    Text(
                                        text = "未检测到软字幕轨道",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = FramaTokens.TextMuted,
                                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
                                    )
                                }
                            } else {
                                itemsIndexed(trackCatalog.subtitleTracks, key = { _, it -> it.id }) { idx, sub ->
                                    val langTag = formatTrackLanguageTag(sub.language)
                                    val subTag = when {
                                        sub.isBitmapSubtitle && langTag != null -> "$langTag · 蓝光图形"
                                        sub.isBitmapSubtitle -> "蓝光图形"
                                        sub.isAssSubtitle && uiState.assLibassEnabled && langTag != null -> "$langTag · 特效 ASS"
                                        sub.isAssSubtitle && uiState.assLibassEnabled -> "特效 ASS"
                                        else -> langTag
                                    }
                                    PlayerSideOptionRow(
                                        title = sub.label,
                                        subtitle = subTag,
                                        selected = sub.isSelected,
                                        modifier = if (idx == initialFocusIndex) {
                                            Modifier.focusRequester(sidePanelFocusRequester)
                                        } else {
                                            Modifier
                                        },
                                        onClick = {
                                            engine.selectSubtitleTrack(sub.id)
                                            onBannerMessage("字幕：${sub.label}")
                                            onSaveSelection(
                                                PlaybackSelectionMemoryInput(
                                                    itemId = plan.itemId,
                                                    seriesId = resolvedSeriesId,
                                                    mediaSourceId = plan.mediaSourceId,
                                                    updateSubtitle = true,
                                                    subtitleMode = "track",
                                                    subtitleLanguage = sub.language,
                                                    subtitleLabel = sub.label,
                                                    subtitleCodec = sub.codec,
                                                    subtitleTrackIndex = sub.streamIndex,
                                                    subtitleExternalId = sub.formatId,
                                                ),
                                            )
                                        },
                                    )
                                }
                            }
                            item(key = "sub-off") {
                                PlayerSideOptionRow(
                                    title = "关闭字幕",
                                    selected = !anySelected,
                                    modifier = if (initialFocusIndex >= trackCatalog.subtitleTracks.size) {
                                        Modifier.focusRequester(sidePanelFocusRequester)
                                    } else {
                                        Modifier
                                    },
                                    onClick = {
                                        engine.selectSubtitleTrack(null)
                                        onBannerMessage("已关闭字幕")
                                        onSaveSelection(
                                            PlaybackSelectionMemoryInput(
                                                itemId = plan.itemId,
                                                seriesId = resolvedSeriesId,
                                                mediaSourceId = plan.mediaSourceId,
                                                updateSubtitle = true,
                                                subtitleMode = "off",
                                            ),
                                        )
                                    },
                                )
                            }
                        }

                        SubtitlePanelSubTab.APPEARANCE -> {
                            val activeTrackIsAss = trackCatalog.subtitleTracks.any { it.isSelected && it.isAssSubtitle }
                            assLibassModeControls(
                                assLibassEnabled = uiState.assLibassEnabled,
                                activeTrackIsAss = activeTrackIsAss,
                                firstFocusRequester = sidePanelFocusRequester,
                                onAssLibassChanged = { enabled ->
                                    if (enabled != uiState.assLibassEnabled) {
                                        engine.setAssLibassEnabled(enabled)
                                        onAssLibassEnabledChanged(enabled)
                                        onBannerMessage(
                                            if (enabled) "ASS 字幕：libass 特效渲染" else "ASS 字幕：标准样式降级",
                                        )
                                    }
                                },
                            )

                            item(key = "sub-scale-row") {
                                Column(
                                    modifier = Modifier.padding(bottom = 6.dp),
                                    verticalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    SidePanelFieldHeader("字号", subtitleScaleBadge(subAppearance.scale))
                                    PlayerSegmentedTrack(modifier = Modifier.fillMaxWidth()) {
                                        SUBTITLE_SCALE_OPTIONS.forEach { (scale, label) ->
                                            PlayerSegmentedCell(
                                                title = label,
                                                selected = abs(subAppearance.scale - scale) < 0.06f,
                                                modifier = Modifier.weight(1f),
                                                onClick = {
                                                    val next = subAppearance.copy(scale = scale)
                                                    engine.applySubtitleAppearance(next)
                                                    onSubtitleAppearanceChanged(next)
                                                    onBannerMessage("字幕字号：$label")
                                                },
                                            )
                                        }
                                    }
                                }
                            }

                            item(key = "sub-preset-row") {
                                Column(
                                    modifier = Modifier.padding(bottom = 6.dp),
                                    verticalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    SidePanelFieldHeader("风格", subtitleStyleShortLabel(subAppearance.stylePreset))
                                    PlayerSegmentedTrack(modifier = Modifier.fillMaxWidth()) {
                                        SubtitleStylePreset.entries.forEach { preset ->
                                            val shortLbl = subtitleStyleShortLabel(preset)
                                            PlayerSegmentedCell(
                                                title = shortLbl,
                                                selected = subAppearance.stylePreset == preset,
                                                leadingSwatch = preset,
                                                modifier = Modifier.weight(1f),
                                                onClick = {
                                                    val next = subAppearance.copy(stylePreset = preset)
                                                    engine.applySubtitleAppearance(next)
                                                    onSubtitleAppearanceChanged(next)
                                                    onBannerMessage("字幕风格：${preset.label}")
                                                },
                                            )
                                        }
                                    }
                                }
                            }

                            item(key = "sub-pos-row") {
                                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                    SidePanelFieldHeader("位置", subtitlePositionBadge(subAppearance.bottomPaddingFraction))
                                    PlayerSegmentedTrack(modifier = Modifier.fillMaxWidth()) {
                                        SUBTITLE_POSITION_OPTIONS.forEachIndexed { idx, (pad, label) ->
                                            PlayerSegmentedCell(
                                                title = label,
                                                selected = abs(subAppearance.bottomPaddingFraction - pad) < 0.015f,
                                                positionGlyphIndex = idx,
                                                modifier = Modifier.weight(1f),
                                                onClick = {
                                                    val next = subAppearance.copy(bottomPaddingFraction = pad)
                                                    engine.applySubtitleAppearance(next)
                                                    onSubtitleAppearanceChanged(next)
                                                    onBannerMessage("字幕位置：$label")
                                                },
                                            )
                                        }
                                    }
                                }
                            }

                            subtitleOffsetControls(
                                subtitleOffsetMs = uiState.subtitleOffsetMs,
                                onSubtitleOffsetChanged = { nextOffset ->
                                    engine.setSubtitleOffsetMs(nextOffset)
                                    onBannerMessage("字幕偏移：${formatSubtitleOffsetBadge(nextOffset)}")
                                },
                            )
                        }

                        SubtitlePanelSubTab.REMOTE -> {
                            remoteSubtitleSearchSection(
                                selectedLang = remoteSubLang,
                                loading = remoteSubLoading,
                                downloadingId = downloadingRemoteSubId,
                                errorMessage = remoteSubError,
                                results = remoteSubResults,
                                firstFocusRequester = sidePanelFocusRequester,
                                onSelectLang = { lang ->
                                    if (remoteSubLang != lang) {
                                        remoteSubLang = lang
                                    } else {
                                        remoteSubSearchNonce += 1
                                    }
                                },
                                onRetry = { remoteSubSearchNonce += 1 },
                                onDownload = onDownloadRemoteSubtitle,
                            )
                        }
                    }
                }

                PlayerDrawerTab.EPISODES -> {
                    val nextEpisode = episodeContext.nextEpisode
                    if (nextEpisode != null) {
                        item(key = "ep-quick-next") {
                            val nextLabel = buildString {
                                append("下一集：")
                                if (nextEpisode.episodeNumber != null) append("E${nextEpisode.episodeNumber} · ")
                                append(nextEpisode.title)
                            }
                            PlayerSideOptionRow(
                                title = nextLabel,
                                subtitle = nextEpisode.durationMs?.let { "立即续播 · ${formatDurationMs(it)}" } ?: "立即续播",
                                selected = false,
                                onClick = { onSwitchEpisode(nextEpisode, nextEpisode.resumePositionMs) },
                            )
                        }
                        item(key = "ep-quick-next-divider") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 2.dp)
                                    .height(1.dp)
                                    .background(FramaTokens.HairlineSubtle),
                            )
                        }
                    }
                    itemsIndexed(episodeContext.seasonEpisodes, key = { _, it -> it.id }) { idx, ep ->
                        val isCurrent = ep.id == activeItemId
                        PlayerEpisodeOptionRow(
                            episode = ep,
                            selected = isCurrent,
                            modifier = if (idx == initialFocusIndex) {
                                Modifier.focusRequester(sidePanelFocusRequester)
                            } else {
                                Modifier
                            },
                            onClick = {
                                if (!isCurrent) {
                                    onSwitchEpisode(ep, ep.resumePositionMs)
                                } else {
                                    onClosePanel()
                                }
                            },
                        )
                    }
                }

                PlayerDrawerTab.SKIP -> {
                    val effectiveDur = engine.progress.value.durationMs.takeIf { it > 0L }
                        ?: uiState.durationMs.takeIf { it > 0L }
                        ?: plan.durationMs
                        ?: 0L
                    seriesSkipControlSection(
                        plan = plan,
                        isSeriesScoped = !resolvedSeriesId.isNullOrBlank(),
                        currentPositionMsProvider = { engine.currentPositionMs() },
                        effectiveDurationMs = effectiveDur,
                        saving = savingCustomSkip,
                        firstFocusRequester = sidePanelFocusRequester,
                        onBannerMessage = onBannerMessage,
                        onSaveCustomSkip = onSaveCustomSkip,
                    )
                }

                PlayerDrawerTab.SPEED -> {
                    itemsIndexed(SPEED_OPTIONS, key = { _, it -> it }) { idx, speed ->
                        val label = formatSpeedShort(speed)
                        val isDefault = abs(speed - 1.0f) < 0.02f
                        PlayerSpeedOptionRow(
                            label = label,
                            trailingTag = if (isDefault) "原速" else null,
                            selected = abs(uiState.playbackSpeed - speed) < 0.02f,
                            modifier = if (idx == initialFocusIndex) {
                                Modifier.focusRequester(sidePanelFocusRequester)
                            } else {
                                Modifier
                            },
                            onClick = {
                                engine.setSpeed(speed)
                                onBannerMessage("倍速：$label")
                            },
                        )
                    }
                }

                PlayerDrawerTab.SOURCE -> {
                    itemsIndexed(plan.mediaSources, key = { _, it -> it.id }) { idx, src ->
                        val sub = listOfNotNull(
                            src.videoBadge,
                            src.container?.uppercase(),
                        ).joinToString(" · ").ifBlank { null }
                        PlayerSideOptionRow(
                            title = src.name,
                            subtitle = sub,
                            selected = src.id == plan.mediaSourceId,
                            modifier = if (idx == initialFocusIndex) {
                                Modifier.focusRequester(sidePanelFocusRequester)
                            } else {
                                Modifier
                            },
                            onClick = {
                                if (src.id != plan.mediaSourceId) {
                                    onSwitchMediaSource(src)
                                } else {
                                    onClosePanel()
                                }
                            },
                        )
                    }
                }

                PlayerDrawerTab.BUFFER -> {
                    itemsIndexed(BufferPreset.entries, key = { _, it -> it.name }) { idx, preset ->
                        PlayerSideOptionRow(
                            title = playerBufferTitle(preset),
                            subtitle = playerBufferSubtitle(preset, deviceCapabilities),
                            selected = uiState.bufferPreset == preset,
                            modifier = if (idx == initialFocusIndex) {
                                Modifier.focusRequester(sidePanelFocusRequester)
                            } else {
                                Modifier
                            },
                            onClick = {
                                engine.setBufferPreset(preset)
                                onBufferPresetSelected(preset)
                                onBannerMessage("缓冲：${playerBufferTitle(preset)}")
                            },
                        )
                    }
                }

                PlayerDrawerTab.MORE -> {
                    item(key = "more-skip") {
                        val skipMeta = when {
                            plan.customIntroEndMs != null || plan.customOutroDurationMs != null ->
                                "自定义 · 片头 ${formatSkipMarkerDuration(plan.customIntroEndMs)}"
                            plan.introEndMs != null || plan.outroStartMs != null -> "服务器章节标记已就绪"
                            else -> "未设置片头尾跳过区间"
                        }
                        PlayerSideOptionRow(
                            title = "片头尾跳过",
                            subtitle = skipMeta,
                            selected = false,
                            modifier = Modifier.focusRequester(sidePanelFocusRequester),
                            onClick = { onSelectPanelTab(PlayerDrawerTab.SKIP) },
                        )
                    }
                    if (capabilities.supportsMultiVersionSources && plan.mediaSources.size > 1) {
                        item(key = "more-source") {
                            val activeSrc = plan.mediaSources.firstOrNull { it.id == plan.mediaSourceId }
                            PlayerSideOptionRow(
                                title = "切换版本源（${plan.mediaSources.size}）",
                                subtitle = activeSrc?.name ?: "选择其他画质/码率版本",
                                selected = false,
                                onClick = { onSelectPanelTab(PlayerDrawerTab.SOURCE) },
                            )
                        }
                    }
                    item(key = "more-buffer") {
                        PlayerSideOptionRow(
                            title = "缓冲策略",
                            subtitle = "${playerBufferTitle(uiState.bufferPreset)} · ${playerBufferSubtitle(uiState.bufferPreset, deviceCapabilities)}",
                            selected = false,
                            onClick = { onSelectPanelTab(PlayerDrawerTab.BUFFER) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun SidePanelFieldHeader(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = FramaTokens.TextSecondary,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium,
            color = FramaTokens.AccentGold,
        )
    }
}

@Composable
internal fun PlayerSegmentedTrack(
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier = modifier
            .clip(SideSegTrackShape)
            .background(Color(0x14FFFFFF))
            .border(0.75.dp, Color(0x18FFFFFF), SideSegTrackShape)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
internal fun PlayerSegmentedCell(
    title: String,
    selected: Boolean,
    leadingSwatch: SubtitleStylePreset? = null,
    positionGlyphIndex: Int? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    val bg = when {
        focused -> FramaTokens.FocusFill
        selected -> Color(0x28FFFFFF)
        else -> Color.Transparent
    }
    val fg = when {
        focused -> FramaTokens.OnFocusFill
        selected -> FramaTokens.TextPrimary
        else -> FramaTokens.TextPrimary.copy(alpha = 0.72f)
    }

    Row(
        modifier = modifier
            .height(30.dp)
            .clip(SideSegCellShape)
            .background(bg)
            .onFocusChanged { focused = it.isFocused || it.hasFocus }
            .clickable(onClick = onClick)
            .padding(horizontal = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leadingSwatch != null) {
            val fill = when (leadingSwatch) {
                SubtitleStylePreset.OUTLINE -> Color.White
                SubtitleStylePreset.SHADOW_BOX -> Color(0xFF111116)
                SubtitleStylePreset.YELLOW_OUTLINE -> FramaTokens.AccentGold
            }
            val border = when (leadingSwatch) {
                SubtitleStylePreset.OUTLINE -> Color(0xCC000000)
                SubtitleStylePreset.SHADOW_BOX -> if (focused) Color(0x990A0A0D) else Color(0xAAFFFFFF)
                SubtitleStylePreset.YELLOW_OUTLINE -> Color.Transparent
            }
            Box(
                modifier = Modifier
                    .size(8.5.dp)
                    .clip(RoundedCornerShape(2.5.dp))
                    .background(fill)
                    .border(0.75.dp, border, RoundedCornerShape(2.5.dp)),
            )
        }
        if (positionGlyphIndex != null) {
            Box(
                modifier = Modifier
                    .size(width = 12.dp, height = 10.dp)
                    .drawBehind {
                        val sw = 1.dp.toPx()
                        drawRoundRect(
                            color = fg.copy(alpha = 0.72f),
                            cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx()),
                            style = Stroke(width = sw),
                        )
                        val barY = when (positionGlyphIndex) {
                            0 -> size.height - 2.6.dp.toPx()
                            2 -> 2.4.dp.toPx()
                            else -> size.height * 0.56f
                        }
                        drawLine(
                            color = fg,
                            start = Offset(2.2.dp.toPx(), barY),
                            end = Offset(size.width - 2.2.dp.toPx(), barY),
                            strokeWidth = 1.6.dp.toPx(),
                        )
                    },
            )
        }
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium,
            color = fg,
            maxLines = 1,
        )
    }
}

@Composable
internal fun PlayerSideOptionRow(
    title: String,
    subtitle: String? = null,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    val bg = when {
        focused -> FramaTokens.FocusFill
        selected -> Color(0x16FFFFFF)
        else -> Color.Transparent
    }
    val borderColor = if (!focused && selected) Color(0x24FFFFFF) else Color.Transparent
    val fg = if (focused) FramaTokens.OnFocusFill else FramaTokens.TextPrimary.copy(alpha = if (selected) 0.98f else 0.88f)
    val subFg = when {
        focused -> FramaTokens.OnFocusFill.copy(alpha = 0.68f)
        selected -> FramaTokens.AccentGold.copy(alpha = 0.90f)
        else -> FramaTokens.TextSecondary.copy(alpha = 0.82f)
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(SideOptionShape)
            .background(bg)
            .border(0.75.dp, borderColor, SideOptionShape)
            .onFocusChanged { focused = it.isFocused || it.hasFocus }
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 9.5.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelMedium,
                    color = subFg,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (selected) {
            FramaVectorIcon(
                kind = FramaIconKind.CHECK,
                tint = if (focused) FramaTokens.OnFocusFill else FramaTokens.AccentGold,
                size = 14.dp,
            )
        }
    }
}

@Composable
private fun PlayerEpisodeOptionRow(
    episode: EpisodeItem,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    val bg = when {
        focused -> FramaTokens.FocusFill
        selected -> Color(0x16FFFFFF)
        else -> Color.Transparent
    }
    val borderColor = if (!focused && selected) Color(0x24FFFFFF) else Color.Transparent
    val fg = if (focused) FramaTokens.OnFocusFill else FramaTokens.TextPrimary.copy(alpha = if (selected) 0.98f else 0.90f)
    val badgeBg = when {
        focused -> Color(0x1E08080A)
        selected -> Color(0x29F5C542)
        else -> Color(0x18FFFFFF)
    }
    val badgeFg = when {
        focused -> FramaTokens.OnFocusFill
        selected -> FramaTokens.AccentGold
        else -> FramaTokens.TextPrimary.copy(alpha = 0.84f)
    }
    val progress = computeProgressFraction(episode.playedPercentage, episode.resumePositionMs, episode.durationMs)
    val epCode = episode.episodeNumber?.let { if (it < 10) "E0$it" else "E$it" } ?: "EP"

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(SideOptionShape)
            .background(bg)
            .border(0.75.dp, borderColor, SideOptionShape)
            .onFocusChanged { focused = it.isFocused || it.hasFocus }
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.spacedBy(9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .background(badgeBg)
                .padding(horizontal = 6.dp, vertical = 2.5.dp),
        ) {
            Text(
                text = epCode,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                color = badgeFg,
                maxLines = 1,
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = episode.title,
                style = MaterialTheme.typography.bodyLarge,
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (progress > 0f && progress < 0.96f) {
                ProgressBarTrack(progress = progress, height = 2.5.dp)
            } else {
                val epDuration = episode.durationMs
                val sub = when {
                    progress >= 0.96f -> "已播完"
                    epDuration != null -> formatDurationMs(epDuration)
                    else -> null
                }
                if (sub != null) {
                    Text(
                        text = sub,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (focused) FramaTokens.OnFocusFill.copy(alpha = 0.64f) else FramaTokens.TextSecondary.copy(alpha = 0.80f),
                        maxLines = 1,
                    )
                }
            }
        }
        if (selected) {
            FramaVectorIcon(
                kind = FramaIconKind.CHECK,
                tint = if (focused) FramaTokens.OnFocusFill else FramaTokens.AccentGold,
                size = 14.dp,
            )
        }
    }
}

@Composable
private fun PlayerSpeedOptionRow(
    label: String,
    trailingTag: String?,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    val bg = when {
        focused -> FramaTokens.FocusFill
        selected -> Color(0x16FFFFFF)
        else -> Color.Transparent
    }
    val borderColor = if (!focused && selected) Color(0x24FFFFFF) else Color.Transparent
    val fg = if (focused) FramaTokens.OnFocusFill else FramaTokens.TextPrimary.copy(alpha = if (selected) 0.98f else 0.90f)
    val tagFg = when {
        focused -> FramaTokens.OnFocusFill.copy(alpha = 0.70f)
        selected -> FramaTokens.AccentGold
        else -> FramaTokens.TextSecondary.copy(alpha = 0.76f)
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(SideOptionShape)
            .background(bg)
            .border(0.75.dp, borderColor, SideOptionShape)
            .onFocusChanged { focused = it.isFocused || it.hasFocus }
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 9.5.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.titleMedium,
            color = fg,
            maxLines = 1,
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (trailingTag != null) {
                Text(
                    text = trailingTag,
                    style = MaterialTheme.typography.labelMedium,
                    color = tagFg,
                )
            }
            if (selected) {
                FramaVectorIcon(
                    kind = FramaIconKind.CHECK,
                    tint = if (focused) FramaTokens.OnFocusFill else FramaTokens.AccentGold,
                    size = 14.dp,
                )
            }
        }
    }
}
