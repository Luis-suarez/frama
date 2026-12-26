package io.github.luissuarez.frama.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.luissuarez.frama.domain.RemoteSubtitleCandidate
import io.github.luissuarez.frama.player.PlaybackPlan
import io.github.luissuarez.frama.player.clampAudioOffsetMs
import io.github.luissuarez.frama.player.clampSubtitleOffsetMs
import io.github.luissuarez.frama.ui.theme.FramaTokens

internal enum class RemoteSubtitleLang(val apiCode: String, val label: String) {
    CHINESE("chi", "中文"),
    ENGLISH("eng", "英文"),
}

internal fun LazyListScope.audioSyncControls(
    audioOffsetMs: Long,
    firstFocusRequester: FocusRequester,
    onAudioOffsetChanged: (Long) -> Unit,
) {
    item(key = "audio-sync-header") {
        Column(
            modifier = Modifier.padding(bottom = 4.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            SidePanelFieldHeader("音画同步", formatAudioOffsetBadge(audioOffsetMs))
            PlayerSegmentedTrack(modifier = Modifier.fillMaxWidth()) {
                val steps = listOf(-100L to "-100", -50L to "-50", 0L to "归零", 50L to "+50", 100L to "+100")
                steps.forEachIndexed { idx, (delta, label) ->
                    PlayerSegmentedCell(
                        title = label,
                        selected = delta == 0L && audioOffsetMs == 0L,
                        modifier = Modifier
                            .weight(1f)
                            .then(if (idx == 2) Modifier.focusRequester(firstFocusRequester) else Modifier),
                        onClick = {
                            val next = if (delta == 0L) 0L else clampAudioOffsetMs(audioOffsetMs + delta)
                            onAudioOffsetChanged(next)
                        },
                    )
                }
            }
        }
    }
    item(key = "audio-sync-hint") {
        Text(
            text = "正值声音延后，负值声音提前（±500ms 实时生效，切换新影片自动归零）",
            style = MaterialTheme.typography.labelMedium,
            color = FramaTokens.TextSecondary,
            modifier = Modifier.padding(horizontal = 2.dp, vertical = 4.dp),
        )
    }
}

internal fun LazyListScope.assLibassModeControls(
    assLibassEnabled: Boolean,
    activeTrackIsAss: Boolean,
    firstFocusRequester: FocusRequester,
    onAssLibassChanged: (Boolean) -> Unit,
) {
    item(key = "sub-ass-mode-row") {
        Column(
            modifier = Modifier.padding(bottom = 6.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            SidePanelFieldHeader(
                label = "ASS 渲染",
                value = if (assLibassEnabled) "特效 (libass)" else "标准样式",
            )
            PlayerSegmentedTrack(modifier = Modifier.fillMaxWidth()) {
                PlayerSegmentedCell(
                    title = "特效 (libass)",
                    selected = assLibassEnabled,
                    modifier = Modifier
                        .weight(1f)
                        .focusRequester(firstFocusRequester),
                    onClick = { onAssLibassChanged(true) },
                )
                PlayerSegmentedCell(
                    title = "标准样式",
                    selected = !assLibassEnabled,
                    modifier = Modifier.weight(1f),
                    onClick = { onAssLibassChanged(false) },
                )
            }
            if (assLibassEnabled && activeTrackIsAss) {
                Text(
                    text = "当前由 libass 原生渲染特效/定位；时间偏移实时生效，切至标准样式可套用字号与风格",
                    style = MaterialTheme.typography.labelMedium,
                    color = FramaTokens.TextSecondary,
                    modifier = Modifier.padding(horizontal = 2.dp),
                )
            }
        }
    }
}

internal fun LazyListScope.subtitleOffsetControls(
    subtitleOffsetMs: Long,
    onSubtitleOffsetChanged: (Long) -> Unit,
) {
    item(key = "sub-offset-row") {
        Column(
            modifier = Modifier.padding(top = 6.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            SidePanelFieldHeader("时间偏移", formatSubtitleOffsetBadge(subtitleOffsetMs))
            PlayerSegmentedTrack(modifier = Modifier.fillMaxWidth()) {
                val steps = listOf(
                    -1_000L to "-1s",
                    -250L to "-0.25",
                    0L to "归零",
                    250L to "+0.25",
                    1_000L to "+1s",
                )
                steps.forEach { (delta, label) ->
                    PlayerSegmentedCell(
                        title = label,
                        selected = delta == 0L && subtitleOffsetMs == 0L,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            val next = if (delta == 0L) 0L else clampSubtitleOffsetMs(subtitleOffsetMs + delta)
                            onSubtitleOffsetChanged(next)
                        },
                    )
                }
            }
        }
    }
}

internal fun LazyListScope.remoteSubtitleSearchSection(
    selectedLang: RemoteSubtitleLang,
    loading: Boolean,
    downloadingId: String?,
    errorMessage: String?,
    results: List<RemoteSubtitleCandidate>,
    firstFocusRequester: FocusRequester,
    onSelectLang: (RemoteSubtitleLang) -> Unit,
    onRetry: () -> Unit,
    onDownload: (RemoteSubtitleCandidate) -> Unit,
) {
    item(key = "remote-sub-lang-bar") {
        PlayerSegmentedTrack(modifier = Modifier.fillMaxWidth()) {
            RemoteSubtitleLang.entries.forEachIndexed { idx, lang ->
                PlayerSegmentedCell(
                    title = lang.label,
                    selected = selectedLang == lang,
                    modifier = Modifier
                        .weight(1f)
                        .then(if (idx == 0) Modifier.focusRequester(firstFocusRequester) else Modifier),
                    onClick = { onSelectLang(lang) },
                )
            }
            PlayerSegmentedCell(
                title = "刷新",
                selected = false,
                modifier = Modifier.weight(1f),
                onClick = onRetry,
            )
        }
    }

    when {
        loading -> {
            item(key = "remote-sub-loading") {
                Text(
                    text = "正在向媒体服务器搜索在线外挂字幕…",
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 12.sp),
                    color = FramaTokens.TextSecondary,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 10.dp),
                )
            }
        }

        errorMessage != null -> {
            item(key = "remote-sub-error") {
                Text(
                    text = errorMessage,
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 12.sp),
                    color = FramaTokens.Error,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
                )
            }
            item(key = "remote-sub-retry") {
                PlayerSideOptionRow(
                    title = "重新搜索",
                    selected = false,
                    onClick = onRetry,
                )
            }
        }

        results.isEmpty() -> {
            item(key = "remote-sub-empty") {
                Text(
                    text = "未找到可用在线字幕，可切换语言或确认服务器已启用字幕插件。",
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 12.sp),
                    color = FramaTokens.TextSecondary,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                )
            }
        }

        else -> {
            itemsIndexed(results, key = { idx, it -> "remote-sub-$idx-${it.id}" }) { _, cand ->
                val isDownloading = downloadingId == cand.id
                val meta = buildList {
                    if (cand.isHashMatch) add("精准哈希")
                    cand.providerName?.takeIf { it.isNotBlank() }?.let(::add)
                    cand.format?.takeIf { it.isNotBlank() }?.uppercase()?.let(::add)
                    cand.downloadCount?.takeIf { it > 0L }?.let { add("${it}次") }
                }.joinToString(" · ").ifBlank { null }

                PlayerSideOptionRow(
                    title = if (isDownloading) "正在下载：${cand.name}" else cand.name,
                    subtitle = meta,
                    selected = isDownloading,
                    onClick = {
                        if (downloadingId == null) {
                            onDownload(cand)
                        }
                    },
                )
            }
        }
    }
}

internal fun LazyListScope.seriesSkipControlSection(
    plan: PlaybackPlan,
    isSeriesScoped: Boolean,
    currentPositionMsProvider: () -> Long,
    effectiveDurationMs: Long,
    saving: Boolean,
    firstFocusRequester: FocusRequester,
    onBannerMessage: (String) -> Unit,
    onSaveCustomSkip: (introEndMs: Long?, outroDurationMs: Long?) -> Unit,
) {
    val snapshotPosMs = currentPositionMsProvider()
    val activeIntroMs = plan.customIntroEndMs ?: plan.introEndMs
    val activeOutroDurMs = plan.customOutroDurationMs
        ?: plan.outroStartMs?.let { start -> effectiveDurationMs.takeIf { it > start }?.minus(start) }
    val introBadge = when {
        plan.customIntroEndMs != null -> "${formatSkipMarkerDuration(plan.customIntroEndMs)} · 自定义"
        plan.introEndMs != null -> "${formatSkipMarkerDuration(plan.introEndMs)} · 章节"
        else -> "未设置"
    }
    val outroBadge = when {
        plan.customOutroDurationMs != null -> "${formatSkipMarkerDuration(plan.customOutroDurationMs)} · 自定义"
        activeOutroDurMs != null -> "${formatSkipMarkerDuration(activeOutroDurMs)} · 章节"
        else -> "未设置"
    }

    item(key = "skip-scope-hint") {
        Text(
            text = if (isSeriesScoped) {
                "按当前剧集持久化（全季自动复用，优先于章节标记）"
            } else {
                "按当前影片持久化（范围 5s～10m，自动防重叠）"
            },
            style = MaterialTheme.typography.labelMedium,
            color = FramaTokens.TextSecondary,
            modifier = Modifier.padding(horizontal = 2.dp, vertical = 2.dp),
        )
    }

    item(key = "skip-intro-block") {
        Column(
            modifier = Modifier.padding(vertical = 3.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            SidePanelFieldHeader("片头结束", introBadge)
            PlayerSideOptionRow(
                title = "设为当前时间点",
                subtitle = "当前 ${formatDurationMs(snapshotPosMs)}",
                selected = false,
                modifier = Modifier.focusRequester(firstFocusRequester),
                onClick = {
                    if (!saving) {
                        val livePos = currentPositionMsProvider()
                        if (livePos < MIN_CUSTOM_SKIP_MS || livePos > MAX_CUSTOM_SKIP_MS) {
                            onBannerMessage("片头结束仅支持 0:05～10:00 范围内")
                        } else {
                            onSaveCustomSkip(livePos, plan.customOutroDurationMs)
                        }
                    }
                },
            )
            PlayerSegmentedTrack(modifier = Modifier.fillMaxWidth()) {
                PlayerSegmentedCell(
                    title = "-5s",
                    selected = false,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        if (!saving) {
                            val base = activeIntroMs ?: 90_000L
                            val next = (base - 5_000L).takeIf { it >= MIN_CUSTOM_SKIP_MS }
                            onSaveCustomSkip(next, plan.customOutroDurationMs)
                        }
                    },
                )
                PlayerSegmentedCell(
                    title = "清除",
                    selected = plan.customIntroEndMs == null,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        if (!saving) {
                            onSaveCustomSkip(null, plan.customOutroDurationMs)
                        }
                    },
                )
                PlayerSegmentedCell(
                    title = "+5s",
                    selected = false,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        if (!saving) {
                            val base = activeIntroMs ?: 85_000L
                            val next = (base + 5_000L).coerceIn(MIN_CUSTOM_SKIP_MS, MAX_CUSTOM_SKIP_MS)
                            onSaveCustomSkip(next, plan.customOutroDurationMs)
                        }
                    },
                )
            }
        }
    }

    item(key = "skip-outro-block") {
        Column(
            modifier = Modifier.padding(vertical = 3.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            SidePanelFieldHeader("片尾时长", outroBadge)
            if (effectiveDurationMs > MIN_CUSTOM_SKIP_MS) {
                val remaining = (effectiveDurationMs - snapshotPosMs).coerceAtLeast(0L)
                PlayerSideOptionRow(
                    title = "以剩余时长设为片尾",
                    subtitle = "剩余 ${formatDurationMs(remaining)}",
                    selected = false,
                    onClick = {
                        if (!saving) {
                            val liveRemaining = (effectiveDurationMs - currentPositionMsProvider()).coerceAtLeast(0L)
                            if (liveRemaining < MIN_CUSTOM_SKIP_MS || liveRemaining > MAX_CUSTOM_SKIP_MS) {
                                onBannerMessage("片尾时长仅支持 0:05～10:00 范围内")
                            } else {
                                onSaveCustomSkip(plan.customIntroEndMs, liveRemaining)
                            }
                        }
                    },
                )
            }
            PlayerSegmentedTrack(modifier = Modifier.fillMaxWidth()) {
                PlayerSegmentedCell(
                    title = "-5s",
                    selected = false,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        if (!saving) {
                            val base = activeOutroDurMs ?: 90_000L
                            val next = (base - 5_000L).takeIf { it >= MIN_CUSTOM_SKIP_MS }
                            onSaveCustomSkip(plan.customIntroEndMs, next)
                        }
                    },
                )
                PlayerSegmentedCell(
                    title = "清除",
                    selected = plan.customOutroDurationMs == null,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        if (!saving) {
                            onSaveCustomSkip(plan.customIntroEndMs, null)
                        }
                    },
                )
                PlayerSegmentedCell(
                    title = "+5s",
                    selected = false,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        if (!saving) {
                            val base = activeOutroDurMs ?: 85_000L
                            val next = (base + 5_000L).coerceIn(MIN_CUSTOM_SKIP_MS, MAX_CUSTOM_SKIP_MS)
                            onSaveCustomSkip(plan.customIntroEndMs, next)
                        }
                    },
                )
            }
        }
    }

    if (plan.customIntroEndMs != null || plan.customOutroDurationMs != null) {
        item(key = "skip-reset-all") {
            PlayerSideOptionRow(
                title = "恢复默认片头尾",
                selected = false,
                onClick = {
                    if (!saving) {
                        onSaveCustomSkip(null, null)
                    }
                },
            )
        }
    }
}
