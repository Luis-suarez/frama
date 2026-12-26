package io.github.luissuarez.frama.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.luissuarez.frama.domain.AppPreferences
import io.github.luissuarez.frama.domain.AppUpdateInfo
import io.github.luissuarez.frama.domain.DeviceCapabilitySnapshot
import io.github.luissuarez.frama.domain.EmbyRepository
import io.github.luissuarez.frama.domain.PlaybackDiagnosticsSummary
import io.github.luissuarez.frama.platform.AppUpdater
import io.github.luissuarez.frama.platform.UpdateInstallPhase
import io.github.luissuarez.frama.platform.UpdateInstallState
import io.github.luissuarez.frama.platform.formatByteSize
import io.github.luissuarez.frama.player.BufferPreset
import io.github.luissuarez.frama.player.SubtitleAppearance
import io.github.luissuarez.frama.player.SubtitleStylePreset
import io.github.luissuarez.frama.ui.theme.FramaTokens
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.math.abs

private val SETTINGS_SUB_SCALES = listOf(
    0.75f to "小",
    1.0f to "标准",
    1.32f to "大",
    1.65f to "特大",
)

private val SETTINGS_SUB_POSITIONS = listOf(
    0.04f to "偏低",
    0.08f to "标准",
    0.16f to "偏高",
)

internal fun LazyListScope.settingsPlaybackSection(
    preferences: AppPreferences,
    deviceCapabilities: DeviceCapabilitySnapshot = DeviceCapabilitySnapshot(),
    onUpdatePreferences: (AppPreferences) -> Unit,
    onStatusBanner: (String) -> Unit,
) {
    item(key = "playback-header") {
        Text("播放与缓冲", style = MaterialTheme.typography.headlineMedium)
    }

    item(key = "buffer-preset") {
        val ramHint = if (deviceCapabilities.totalRamMb in 1L..3_300L) {
            "当前为 3GB 低内存电视（高码率档位自动安全封顶 96 MB），防系统查杀"
        } else {
            "高码率 4K 片源推荐高码率防抖（最高 192 MB），小内存设备推荐 64 MB"
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(FramaTokens.Surface)
                .border(1.dp, FramaTokens.HairlineSubtle, RoundedCornerShape(14.dp))
                .padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("内存缓冲档位", style = MaterialTheme.typography.titleLarge)
                Text(
                    text = ramHint,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(vertical = 4.dp),
            ) {
                items(BufferPreset.entries, key = { it.name }) { preset ->
                    CinemaFocusableChip(
                        title = playerBufferTitle(preset),
                        subtitle = playerBufferSubtitle(preset, deviceCapabilities),
                        selected = preferences.defaultBufferPreset == preset,
                        onClick = {
                            onUpdatePreferences(preferences.copy(defaultBufferPreset = preset))
                            onStatusBanner("已切换为「${playerBufferTitle(preset)}」")
                        },
                    )
                }
            }
        }
    }

    item(key = "auto-next-setting") {
        SettingsRowTile(highlighted = false) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text("自动播放下一集", style = MaterialTheme.typography.titleLarge)
                Text(
                    text = "剧集播完后倒计时 5 秒无缝续播下一集",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            CinemaFocusableChip(
                title = if (preferences.autoPlayNextEpisode) "已开启" else "已关闭",
                icon = if (preferences.autoPlayNextEpisode) FramaIconKind.CHECK else null,
                selected = preferences.autoPlayNextEpisode,
                onClick = {
                    val next = !preferences.autoPlayNextEpisode
                    onUpdatePreferences(preferences.copy(autoPlayNextEpisode = next))
                    onStatusBanner(if (next) "已开启自动播放下一集" else "已关闭自动播放下一集")
                },
            )
        }
    }

    item(key = "auto-skip-intro-setting") {
        SettingsRowTile(highlighted = false) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text("自动跳过片头", style = MaterialTheme.typography.titleLarge)
                Text(
                    text = "关闭时将在片头区间弹出「跳过片头」按钮",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            CinemaFocusableChip(
                title = if (preferences.autoSkipIntro) "自动跳过" else "弹出按钮",
                icon = if (preferences.autoSkipIntro) FramaIconKind.SKIP_FORWARD else null,
                selected = preferences.autoSkipIntro,
                onClick = {
                    val next = !preferences.autoSkipIntro
                    onUpdatePreferences(preferences.copy(autoSkipIntro = next))
                    onStatusBanner(if (next) "已开启自动跳过片头" else "已改为手动点击跳过片头")
                },
            )
        }
    }

    item(key = "local-media-relay-setting") {
        SettingsRowTile(highlighted = false) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text("Rust 本地媒体中继", style = MaterialTheme.typography.titleLarge)
                Text(
                    text = "统一在 Rust Core 处理四服动态签名、跨源 302 凭据剥离与 Range 续播，异常时可一键切回直连",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            CinemaFocusableChip(
                title = if (preferences.enableLocalMediaRelay) "已开启（推荐）" else "已关闭（直连）",
                icon = if (preferences.enableLocalMediaRelay) FramaIconKind.CHECK else null,
                selected = preferences.enableLocalMediaRelay,
                onClick = {
                    val next = !preferences.enableLocalMediaRelay
                    onUpdatePreferences(preferences.copy(enableLocalMediaRelay = next))
                    onStatusBanner(
                        if (next) {
                            "已开启 Rust 本地媒体中继（下次起播生效）"
                        } else {
                            "已关闭本地媒体中继并切回直连模式（下次起播生效）"
                        },
                    )
                },
            )
        }
    }

    item(key = "auto-frame-rate-setting") {
        SettingsRowTile(highlighted = false) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text("自动帧率匹配（AFR）", style = MaterialTheme.typography.titleLarge)
                Text(
                    text = "按影片原帧率匹配电视刷新率（23.976/24/50/60/120Hz）以消除 3:2 抖动，退播自动还原原刷新率",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            CinemaFocusableChip(
                title = if (preferences.enableAutoFrameRate) "已开启" else "已关闭",
                icon = if (preferences.enableAutoFrameRate) FramaIconKind.CHECK else null,
                selected = preferences.enableAutoFrameRate,
                onClick = {
                    val next = !preferences.enableAutoFrameRate
                    onUpdatePreferences(preferences.copy(enableAutoFrameRate = next))
                    onStatusBanner(
                        if (next) {
                            "已开启自动帧率匹配（切换刷新率时电视短暂黑屏属正常现象）"
                        } else {
                            "已关闭自动帧率匹配"
                        },
                    )
                },
            )
        }
    }
}

internal fun LazyListScope.settingsSubtitleSection(
    preferences: AppPreferences,
    onUpdatePreferences: (AppPreferences) -> Unit,
) {
    val sub = preferences.subtitleAppearance

    item(key = "sub-header") {
        Text("字幕外观", style = MaterialTheme.typography.headlineMedium)
    }

    // Live 16:9 cinema subtitle preview box
    item(key = "sub-preview") {
        SubtitleLivePreviewBox(appearance = sub)
    }

    item(key = "sub-scale") {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "字号",
                style = MaterialTheme.typography.titleMedium,
                color = FramaTokens.TextSecondary,
                modifier = Modifier.width(68.dp),
            )
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(vertical = 2.dp),
            ) {
                items(SETTINGS_SUB_SCALES, key = { "sc-${it.first}" }) { (scale, label) ->
                    CinemaFocusableChip(
                        title = label,
                        selected = abs(sub.scale - scale) < 0.05f,
                        onClick = {
                            onUpdatePreferences(
                                preferences.copy(subtitleAppearance = sub.copy(scale = scale)),
                            )
                        },
                    )
                }
            }
        }
    }

    item(key = "sub-style") {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "风格",
                style = MaterialTheme.typography.titleMedium,
                color = FramaTokens.TextSecondary,
                modifier = Modifier.width(68.dp),
            )
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(vertical = 2.dp),
            ) {
                items(SubtitleStylePreset.entries, key = { "st-${it.name}" }) { preset ->
                    CinemaFocusableChip(
                        title = preset.label,
                        selected = sub.stylePreset == preset,
                        onClick = {
                            onUpdatePreferences(
                                preferences.copy(subtitleAppearance = sub.copy(stylePreset = preset)),
                            )
                        },
                    )
                }
            }
        }
    }

    item(key = "sub-position") {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "位置",
                style = MaterialTheme.typography.titleMedium,
                color = FramaTokens.TextSecondary,
                modifier = Modifier.width(68.dp),
            )
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(vertical = 2.dp),
            ) {
                items(SETTINGS_SUB_POSITIONS, key = { "pos-${it.first}" }) { (pad, label) ->
                    CinemaFocusableChip(
                        title = label,
                        selected = abs(sub.bottomPaddingFraction - pad) < 0.015f,
                        onClick = {
                            onUpdatePreferences(
                                preferences.copy(subtitleAppearance = sub.copy(bottomPaddingFraction = pad)),
                            )
                        },
                    )
                }
            }
        }
    }
}

internal fun LazyListScope.settingsSystemSection(
    appVersion: String,
    coreVersion: String,
    preferences: AppPreferences,
    appUpdater: AppUpdater,
    deviceCapabilities: DeviceCapabilitySnapshot,
    diagnosticsSummary: PlaybackDiagnosticsSummary?,
    clearingDiagnostics: Boolean,
    installState: UpdateInstallState,
    checkingUpdate: Boolean,
    updateInfo: AppUpdateInfo?,
    updateSourceDraft: String,
    editingUpdateSource: Boolean,
    pendingOfflineCount: Int?,
    flushing: Boolean,
    scope: CoroutineScope,
    repository: EmbyRepository,
    focusManager: FocusManager,
    keyboardController: SoftwareKeyboardController?,
    onCheckingUpdateChange: (Boolean) -> Unit,
    onUpdateInfoChange: (AppUpdateInfo?) -> Unit,
    nextUpdateCheckGeneration: () -> Long,
    currentUpdateCheckGeneration: () -> Long,
    onUpdateSourceDraftChange: (String) -> Unit,
    onEditingUpdateSourceChange: (Boolean) -> Unit,
    onPendingOfflineCountChange: (Int?) -> Unit,
    onFlushingChange: (Boolean) -> Unit,
    onDiagnosticsSummaryChange: (PlaybackDiagnosticsSummary?) -> Unit,
    onClearingDiagnosticsChange: (Boolean) -> Unit,
    onUpdatePreferences: (AppPreferences) -> Unit,
    onStatusBanner: (String) -> Unit,
) {
    item(key = "sys-header") {
        Text("离线与关于", style = MaterialTheme.typography.headlineMedium)
    }

    item(key = "sys-about") {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(FramaTokens.Surface)
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FramaBrandMark(size = 36.dp)
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "Frama 帧影 v$appVersion",
                                style = MaterialTheme.typography.titleLarge,
                            )
                            CinemaBadge(text = appUpdater.preferredAbi)
                        }
                        Text(
                            text = "Rust Core v$coreVersion · Media3 + FFmpeg 音频直通",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
                CinemaActionButton(
                    text = if (checkingUpdate) "检查中…" else "检查更新",
                    icon = FramaIconKind.UPDATE,
                    primary = true,
                    enabled = !checkingUpdate && installState.phase != UpdateInstallPhase.DOWNLOADING,
                    onClick = {
                        keyboardController?.hide()
                        val requestGen = nextUpdateCheckGeneration()
                        onUpdateInfoChange(null)
                        scope.launch {
                            onCheckingUpdateChange(true)
                            appUpdater.reset()
                            // Pass explicit "" when draft is blank so Rust forces official GitHub Releases
                            // instead of racing with an in-flight async preference reset.
                            val sourceOverride = updateSourceDraft.trim()
                            runCatching {
                                repository.checkAppUpdate(
                                    currentVersion = appVersion,
                                    preferredAbi = appUpdater.preferredAbi,
                                    customSourceUrl = sourceOverride,
                                )
                            }
                                .onSuccess { info ->
                                    if (currentUpdateCheckGeneration() == requestGen) {
                                        onUpdateInfoChange(info)
                                        onStatusBanner(
                                            if (info.hasUpdate) {
                                                "发现新版本 ${info.latestVersion}（${info.sourceLabel}）"
                                            } else {
                                                "当前已是最新版本 v${info.currentVersion}（${info.sourceLabel}）"
                                            },
                                        )
                                    }
                                }
                                .onFailure { err ->
                                    if (currentUpdateCheckGeneration() == requestGen) {
                                        onUpdateInfoChange(null)
                                        onStatusBanner("检查更新失败：${err.message ?: "无法连接更新源"}")
                                    }
                                }
                            if (currentUpdateCheckGeneration() == requestGen) {
                                onCheckingUpdateChange(false)
                            }
                        }
                    },
                )
            }

            // Custom OTA source / GitHub mirror configuration (persisted in SQLite app_settings)
            val saveUpdateSource: () -> Unit = {
                keyboardController?.hide()
                val cleaned = updateSourceDraft.trim().takeIf { it.isNotEmpty() }
                if (cleaned != null && !cleaned.startsWith("http://") && !cleaned.startsWith("https://")) {
                    onStatusBanner("更新源必须以 http:// 或 https:// 开头")
                } else {
                    nextUpdateCheckGeneration()
                    onCheckingUpdateChange(false)
                    onUpdateInfoChange(null)
                    appUpdater.reset()
                    onUpdatePreferences(preferences.copy(updateSourceUrl = cleaned))
                    onStatusBanner(
                        if (cleaned == null) {
                            "已恢复默认官方加速更新源（自动回退 GitHub）"
                        } else {
                            "已保存自定义更新源"
                        },
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = updateSourceDraft,
                    onValueChange = onUpdateSourceDraftChange,
                    readOnly = !editingUpdateSource,
                    placeholder = {
                        Text(
                            text = "自定义更新源或镜像（按确定键输入，留空默认官方加速源 + GitHub 回退）",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(
                        onDone = {
                            onEditingUpdateSourceChange(false)
                            saveUpdateSource()
                        },
                    ),
                    colors = cinemaTextFieldColors(),
                    modifier = Modifier
                        .weight(1f)
                        .tvConfirmToEditTextField(
                            focusManager = focusManager,
                            editing = editingUpdateSource,
                            textEmpty = updateSourceDraft.isEmpty(),
                            onEditingChanged = onEditingUpdateSourceChange,
                            onShowKeyboard = { keyboardController?.show() },
                            onHideKeyboard = { keyboardController?.hide() },
                        ),
                )
                CinemaActionButton(
                    text = "保存",
                    primary = false,
                    onClick = saveUpdateSource,
                )
                if (updateSourceDraft.isNotBlank() || !preferences.updateSourceUrl.isNullOrBlank()) {
                    CinemaActionButton(
                        text = "重置",
                        primary = false,
                        onClick = {
                            keyboardController?.hide()
                            nextUpdateCheckGeneration()
                            onCheckingUpdateChange(false)
                            onUpdateInfoChange(null)
                            appUpdater.reset()
                            onUpdateSourceDraftChange("")
                            onUpdatePreferences(preferences.copy(updateSourceUrl = null))
                            onStatusBanner("已恢复默认官方加速更新源（自动回退 GitHub）")
                        },
                    )
                }
            }

            // Automatic startup update check toggle (12h cooldown, non-intrusive)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier.weight(1f).padding(end = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "启动时自动检查更新",
                        style = MaterialTheme.typography.titleMedium,
                        color = FramaTokens.TextPrimary,
                    )
                    Text(
                        text = "进入首页后静默检查新版本（12 小时冷却），有新版时弹出提醒，播放期间不打扰",
                        style = MaterialTheme.typography.bodyMedium,
                        color = FramaTokens.TextSecondary,
                    )
                }
                CinemaFocusableChip(
                    title = if (preferences.autoCheckUpdate) "已开启（推荐）" else "已关闭",
                    icon = if (preferences.autoCheckUpdate) FramaIconKind.CHECK else null,
                    selected = preferences.autoCheckUpdate,
                    onClick = {
                        val next = !preferences.autoCheckUpdate
                        onUpdatePreferences(preferences.copy(autoCheckUpdate = next))
                        onStatusBanner(
                            if (next) {
                                "已开启启动时自动检查更新"
                            } else {
                                "已关闭启动时自动检查更新（仍可随时手动检查）"
                            },
                        )
                    },
                )
            }

            // Available update card with direct in-app download + SHA-256 verification + install
            updateInfo?.takeIf { it.hasUpdate }?.let { info ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(FramaTokens.AccentGold.copy(alpha = 0.10f))
                        .border(1.dp, FramaTokens.AccentGold.copy(alpha = 0.30f), RoundedCornerShape(12.dp))
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "新版本 ${info.latestVersion}",
                            color = FramaTokens.AccentGold,
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 1,
                        )
                        CinemaBadge(text = info.sourceLabel, accent = true)
                        info.apkSizeBytes?.takeIf { it > 0L }?.let { sz ->
                            CinemaBadge(text = formatByteSize(sz))
                        }
                        if (!info.apkSha256.isNullOrBlank()) {
                            CinemaBadge(text = "SHA-256 校验")
                        }
                    }

                    val notesText = info.notesPreview?.takeIf { it.isNotBlank() }
                    if (notesText != null) {
                        Text(
                            text = notesText,
                            style = MaterialTheme.typography.bodyMedium,
                            color = FramaTokens.TextPrimary.copy(alpha = 0.88f),
                        )
                    }

                    if (
                        !info.apkDownloadUrl.isNullOrBlank() &&
                        installState.phase != UpdateInstallPhase.DOWNLOADING &&
                        installState.phase != UpdateInstallPhase.VERIFYING &&
                        installState.phase != UpdateInstallPhase.PERMISSION_REQUIRED
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            CinemaActionButton(
                                text = "立即下载并安装",
                                icon = FramaIconKind.UPDATE,
                                primary = true,
                                onClick = {
                                    scope.launch { appUpdater.downloadAndInstall(info) }
                                },
                            )
                        }
                    }

                    when (installState.phase) {
                        UpdateInstallPhase.DOWNLOADING, UpdateInstallPhase.VERIFYING -> {
                            val pctText = installState.progress?.let { "${(it * 100).toInt()}%" } ?: "…"
                            val bytesText = if (installState.totalBytes != null && installState.totalBytes!! > 0L) {
                                "${formatByteSize(installState.downloadedBytes)} / ${formatByteSize(installState.totalBytes!!)} · $pctText"
                            } else {
                                formatByteSize(installState.downloadedBytes)
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = installState.message ?: "正在下载…",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = FramaTokens.TextPrimary,
                                    )
                                    Text(
                                        text = bytesText,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = FramaTokens.AccentGold,
                                    )
                                }
                                ProgressBarTrack(
                                    progress = installState.progress ?: 0.15f,
                                    height = 5.dp,
                                )
                                if (installState.phase == UpdateInstallPhase.DOWNLOADING) {
                                    CinemaActionButton(
                                        text = "取消下载",
                                        primary = false,
                                        onClick = { appUpdater.cancel() },
                                    )
                                }
                            }
                        }

                        UpdateInstallPhase.PERMISSION_REQUIRED -> {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text(
                                    text = installState.message ?: "请先授权允许 Frama 安装应用",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = FramaTokens.AccentGold,
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    CinemaActionButton(
                                        text = "前往开启安装权限",
                                        primary = true,
                                        onClick = { appUpdater.openUnknownSourcesSettings() },
                                    )
                                    CinemaActionButton(
                                        text = "已开启，继续安装",
                                        primary = false,
                                        onClick = { appUpdater.retryInstallDownloaded() },
                                    )
                                }
                            }
                        }

                        UpdateInstallPhase.INSTALLER_LAUNCHED -> {
                            Text(
                                text = installState.message ?: "已拉起系统安装确认窗口",
                                style = MaterialTheme.typography.bodyMedium,
                                color = FramaTokens.Success,
                            )
                        }

                        UpdateInstallPhase.ERROR -> {
                            Text(
                                text = installState.message ?: "更新失败",
                                style = MaterialTheme.typography.bodyMedium,
                                color = FramaTokens.Error,
                            )
                        }

                        UpdateInstallPhase.IDLE -> {
                            if (info.apkDownloadUrl.isNullOrBlank()) {
                                Text(
                                    text = "该版本未附带适配 ${appUpdater.preferredAbi} 的安装包，请前往 ${info.releaseUrl}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = FramaTokens.TextSecondary,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    item(key = "sys-offline") {
        SettingsRowTile(highlighted = false) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = "待同步播放记录：${pendingOfflineCount ?: "读取中…"} 条",
                    style = MaterialTheme.typography.titleLarge,
                )
                Text(
                    text = "网络恢复后会自动同步至影视服务器，也可手动立即补发",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            CinemaActionButton(
                text = if (flushing) "同步中…" else "立即同步",
                icon = FramaIconKind.REFRESH,
                primary = false,
                enabled = !flushing,
                onClick = {
                    scope.launch {
                        onFlushingChange(true)
                        runCatching { repository.flushOfflinePlaybackEvents() }
                            .onSuccess { res ->
                                onPendingOfflineCountChange(res.remainingCount)
                                onStatusBanner(
                                    buildString {
                                        append("已同步 ${res.sentCount} 条记录，剩余 ${res.remainingCount} 条")
                                        if (res.authFailed) append("（部分服务器登录已过期）")
                                    },
                                )
                            }
                            .onFailure { err ->
                                onStatusBanner("同步失败：${err.message ?: "网络异常"}")
                            }
                        onFlushingChange(false)
                    }
                },
            )
        }
    }

    item(key = "sys-device-diagnostics") {
        val diag = diagnosticsSummary
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(FramaTokens.Surface)
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text("设备能力与播放诊断", style = MaterialTheme.typography.titleLarge)
                    Text(
                        text = deviceCapabilities.formatHardwareSummary(),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                CinemaActionButton(
                    text = if (clearingDiagnostics) "清空中…" else "清空样本",
                    primary = false,
                    enabled = !clearingDiagnostics && (diag?.totalSamples ?: 0) > 0,
                    onClick = {
                        scope.launch {
                            onClearingDiagnosticsChange(true)
                            runCatching { repository.clearPlaybackFailureSamples() }
                                .onSuccess { cleared ->
                                    val refreshed = runCatching {
                                        repository.getPlaybackDiagnosticsSummary()
                                    }.getOrDefault(PlaybackDiagnosticsSummary())
                                    onDiagnosticsSummaryChange(refreshed)
                                    onStatusBanner("已清空 $cleared 条本地播放诊断样本")
                                }
                                .onFailure { err ->
                                    onStatusBanner("清空诊断样本失败：${err.message ?: "存储异常"}")
                                }
                            onClearingDiagnosticsChange(false)
                        }
                    },
                )
            }

            Text(
                text = "刷新率：${deviceCapabilities.formatRefreshRatesSummary()}",
                style = MaterialTheme.typography.bodyMedium,
                color = FramaTokens.TextSecondary,
            )
            Text(
                text = "HDR：${deviceCapabilities.supportedHdrTypes.ifEmpty { listOf("SDR / 未探测") }.joinToString(" · ")}",
                style = MaterialTheme.typography.bodyMedium,
                color = FramaTokens.TextSecondary,
            )
            Text(
                text = "硬解视频：${deviceCapabilities.hardwareVideoCodecs.ifEmpty { listOf("未探测") }.joinToString(" · ")}",
                style = MaterialTheme.typography.bodyMedium,
                color = FramaTokens.TextSecondary,
            )
            Text(
                text = "音频直通：${deviceCapabilities.audioPassthroughCodecs.ifEmpty { listOf("PCM 解码") }.joinToString(" · ")}",
                style = MaterialTheme.typography.bodyMedium,
                color = FramaTokens.TextSecondary,
            )

            val total = diag?.totalSamples ?: 0
            val threshold = diag?.libmpvThreshold ?: 100
            val statusLabel = if (diag?.thresholdReached == true) {
                "已达 $threshold 条评估门槛"
            } else {
                "本地脱敏统计 · 零 URL / 凭据 / 片名"
            }
            Text(
                text = "播放失败样本：$total / $threshold 条（$statusLabel）",
                style = MaterialTheme.typography.bodyMedium,
                color = if (total > 0) FramaTokens.AccentGold else FramaTokens.TextSecondary,
            )

            if (diag != null && diag.buckets.isNotEmpty()) {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(vertical = 2.dp),
                ) {
                    items(diag.buckets, key = { it.category.storageKey }) { bucket ->
                        CinemaBadge(
                            text = "${bucket.category.displayLabel} × ${bucket.count}",
                            accent = bucket.count >= 5,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun SubtitleLivePreviewBox(appearance: SubtitleAppearance) {
    val bottomPaddingDp = when {
        appearance.bottomPaddingFraction <= 0.05f -> 12.dp
        appearance.bottomPaddingFraction >= 0.10f -> 38.dp
        else -> 24.dp
    }
    val textColor = when (appearance.stylePreset) {
        SubtitleStylePreset.YELLOW_OUTLINE -> FramaTokens.AccentGold
        else -> Color.White
    }
    val showBox = appearance.stylePreset == SubtitleStylePreset.SHADOW_BOX
    val fontSizeSp = (18f * appearance.scale).sp

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(148.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(
                Brush.linearGradient(
                    colors = listOf(
                        Color(0xFF141824),
                        Color(0xFF0E1016),
                        Color(0xFF1C1514),
                    ),
                ),
            )
            .border(1.dp, FramaTokens.Hairline, RoundedCornerShape(14.dp)),
    ) {
        Text(
            text = "实时预览",
            style = MaterialTheme.typography.labelMedium,
            color = FramaTokens.TextMuted,
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(14.dp),
        )

        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(start = 24.dp, end = 24.dp, bottom = bottomPaddingDp)
                .then(
                    if (showBox) {
                        Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xB8000000))
                            .padding(horizontal = 16.dp, vertical = 8.dp)
                    } else {
                        Modifier
                    },
                ),
        ) {
            Text(
                text = "穿过静谧星海的光，终将照亮归途。\nThe light across the quiet cosmos guides us home.",
                color = textColor,
                fontSize = fontSizeSp,
                lineHeight = (fontSizeSp.value * 1.32f).sp,
                fontWeight = FontWeight.Medium,
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.bodyLarge.copy(
                    shadow = if (!showBox) {
                        Shadow(
                            color = Color.Black,
                            offset = Offset(1.5f, 1.5f),
                            blurRadius = 4f,
                        )
                    } else {
                        null
                    },
                ),
            )
        }
    }
}
