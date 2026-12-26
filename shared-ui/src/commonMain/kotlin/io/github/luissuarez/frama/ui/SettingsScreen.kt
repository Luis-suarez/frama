package io.github.luissuarez.frama.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.luissuarez.frama.domain.AppPreferences
import io.github.luissuarez.frama.domain.AppUpdateInfo
import io.github.luissuarez.frama.domain.DeviceCapabilitySnapshot
import io.github.luissuarez.frama.domain.EmbyRepository
import io.github.luissuarez.frama.domain.EndpointProbeResult
import io.github.luissuarez.frama.domain.PlaybackDiagnosticsSummary
import io.github.luissuarez.frama.domain.ServerEndpoint
import io.github.luissuarez.frama.domain.ServerProfile
import io.github.luissuarez.frama.domain.UserProfile
import io.github.luissuarez.frama.platform.AppUpdater
import io.github.luissuarez.frama.platform.NoOpAppUpdater
import io.github.luissuarez.frama.ui.theme.FramaTokens

private enum class SettingsCategory(
    val icon: FramaIconKind,
    val label: String,
) {
    SERVERS(FramaIconKind.SERVER, "服务器"),
    ROUTES(FramaIconKind.ROUTE, "线路与代理"),
    PLAYBACK(FramaIconKind.BUFFER, "播放与缓冲"),
    SUBTITLE(FramaIconKind.SUBTITLE, "字幕外观"),
    SYSTEM(FramaIconKind.UPDATE, "离线与关于"),
}

/**
 * Standard 10-foot Apple TV / Infuse two-pane Settings screen:
 * - Left pane: crisp category menu with vector icons (focusing switches category immediately).
 * - Right pane: modular category sections split across SettingsServersAndRoutesSections and
 *   SettingsPlaybackAndSystemSections.
 */
@Composable
fun SettingsScreen(
    appVersion: String,
    coreVersion: String,
    activeServer: ServerProfile,
    servers: List<ServerProfile>,
    preferences: AppPreferences,
    repository: EmbyRepository,
    appUpdater: AppUpdater = NoOpAppUpdater,
    deviceCapabilities: DeviceCapabilitySnapshot = DeviceCapabilitySnapshot(),
    railHasFocus: Boolean = false,
    firstCategoryFocusRequester: FocusRequester = remember { FocusRequester() },
    initialAutoUpdate: AppUpdateInfo? = null,
    autoStartUpdateNonce: Long = 0L,
    onUpdateStateSynced: (AppUpdateInfo?) -> Unit = {},
    onSwitchServer: (String) -> Unit,
    onRemoveServer: (String) -> Unit,
    onAddServer: () -> Unit,
    onSelectEndpoint: (serverId: String, rawUrl: String) -> Unit,
    onUpdateServerProxy: suspend (serverId: String, proxyUrl: String?) -> ServerProfile = { sid, proxy ->
        repository.updateServerProxy(sid, proxy)
    },
    onUpdatePreferences: (AppPreferences) -> Unit,
    onSwitchProfile: (String) -> Unit = {},
    onCreateProfile: (String) -> Unit = {},
    onSuccessToast: (String) -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    var selectedCategory by remember { mutableStateOf(SettingsCategory.SERVERS) }
    var pendingOfflineCount by remember { mutableStateOf<Int?>(null) }
    var flushing by remember { mutableStateOf(false) }
    var diagnosticsSummary by remember { mutableStateOf<PlaybackDiagnosticsSummary?>(null) }
    var clearingDiagnostics by remember { mutableStateOf(false) }
    var inlineErrorBanner by remember { mutableStateOf<String?>(null) }
    var confirmRemoveServerId by remember { mutableStateOf<String?>(null) }

    fun publishStatusFeedback(message: String) {
        val isError = message.contains("失败") ||
            message.contains("不可达") ||
            message.contains("无效") ||
            message.contains("暂无可用") ||
            message.contains("必须以") ||
            message.contains("请先填写") ||
            message.contains("已过期")
        if (isError) {
            inlineErrorBanner = message
        } else {
            inlineErrorBanner = null
            onSuccessToast(message)
        }
    }
    var profiles by remember(activeServer.id) { mutableStateOf<List<UserProfile>>(emptyList()) }
    var newProfileName by remember { mutableStateOf("") }
    var editingProfileName by remember { mutableStateOf(false) }

    // Per-server passwordless HTTP proxy state (Phase 1)
    var proxyUrlDraft by remember(activeServer.id, activeServer.proxyUrl) {
        mutableStateOf(activeServer.proxyUrl.orEmpty())
    }
    var editingProxyUrl by remember(activeServer.id) { mutableStateOf(false) }
    var testingProxy by remember(activeServer.id) { mutableStateOf(false) }
    var savingProxy by remember(activeServer.id) { mutableStateOf(false) }

    // Multi-route endpoint probing state
    var endpoints by remember(activeServer.id) { mutableStateOf<List<ServerEndpoint>>(emptyList()) }
    var probeResults by remember(activeServer.id) { mutableStateOf<Map<String, EndpointProbeResult>>(emptyMap()) }
    var probingRoutes by remember(activeServer.id) { mutableStateOf(false) }
    var newRouteLabel by remember(activeServer.id) { mutableStateOf("") }
    var newRouteUrl by remember(activeServer.id) { mutableStateOf("") }
    var editingRouteLabel by remember(activeServer.id) { mutableStateOf(false) }
    var editingRouteUrl by remember(activeServer.id) { mutableStateOf(false) }

    // In-app update check, mirror/LAN OTA source, and download/install state
    var checkingUpdate by remember { mutableStateOf(false) }
    var updateInfo by remember { mutableStateOf<AppUpdateInfo?>(initialAutoUpdate) }
    var updateCheckGeneration by remember { mutableStateOf(0L) }
    var lastHandledAutoStartNonce by remember { mutableStateOf(0L) }
    var updateSourceDraft by remember(preferences.updateSourceUrl) {
        mutableStateOf(preferences.updateSourceUrl.orEmpty())
    }
    var editingUpdateSource by remember { mutableStateOf(false) }
    val installState by appUpdater.state.collectAsState()

    val firstCategoryFocus = firstCategoryFocusRequester
    val addServerFocus = remember { FocusRequester() }
    LaunchedEffect(initialAutoUpdate) {
        if (initialAutoUpdate != null && updateInfo == null) {
            updateInfo = initialAutoUpdate
        }
    }
    LaunchedEffect(autoStartUpdateNonce, initialAutoUpdate) {
        val pending = initialAutoUpdate
        if (autoStartUpdateNonce > lastHandledAutoStartNonce && pending != null && pending.hasUpdate) {
            lastHandledAutoStartNonce = autoStartUpdateNonce
            selectedCategory = SettingsCategory.SYSTEM
            updateInfo = pending
            if (!pending.apkDownloadUrl.isNullOrBlank()) {
                appUpdater.downloadAndInstall(pending)
            }
        }
    }
    LaunchedEffect(Unit) {
        if (!railHasFocus && autoStartUpdateNonce == 0L) {
            runCatching { firstCategoryFocus.requestFocus() }
        }
    }

    LaunchedEffect(activeServer.id, activeServer.baseUrl) {
        profiles = runCatching { repository.listProfiles() }.getOrDefault(emptyList())
        pendingOfflineCount = runCatching { repository.getOfflineQueueCount() }.getOrNull()
        endpoints = runCatching { repository.listServerEndpoints(activeServer.id) }.getOrDefault(emptyList())
        diagnosticsSummary = runCatching { repository.getPlaybackDiagnosticsSummary() }.getOrNull()
    }

    Row(
        modifier = Modifier
            .fillMaxSize()
            .padding(
                start = FramaTokens.OverscanHorizontal,
                top = FramaTokens.TopBarInset,
                end = FramaTokens.OverscanHorizontal,
                bottom = FramaTokens.OverscanVertical,
            ),
        horizontalArrangement = Arrangement.spacedBy(26.dp),
    ) {
        // Left Pane: Category Navigation
        Column(
            modifier = Modifier
                .width(214.dp)
                .fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "设置",
                style = MaterialTheme.typography.headlineLarge,
                modifier = Modifier.padding(start = 10.dp, bottom = 8.dp),
            )
            SettingsCategory.entries.forEachIndexed { index, cat ->
                SettingsCategoryRow(
                    category = cat,
                    selected = selectedCategory == cat,
                    focusRequester = if (index == 0) firstCategoryFocus else null,
                    rightFocusTarget = if (cat == SettingsCategory.SERVERS) addServerFocus else null,
                    onSelect = {
                        selectedCategory = cat
                        confirmRemoveServerId = null
                        inlineErrorBanner = null
                    },
                )
            }
        }

        // Hairline Divider
        Box(
            modifier = Modifier
                .width(1.dp)
                .fillMaxHeight()
                .background(FramaTokens.HairlineSubtle),
        )

        // Right Pane: Active Category Detail
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(top = 2.dp, bottom = 24.dp),
        ) {
            if (inlineErrorBanner != null) {
                item(key = "status-banner") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(FramaTokens.Error.copy(alpha = 0.16f))
                            .border(1.dp, FramaTokens.Error.copy(alpha = 0.42f), RoundedCornerShape(12.dp))
                            .padding(horizontal = 16.dp, vertical = 11.dp),
                    ) {
                        Text(
                            text = inlineErrorBanner.orEmpty(),
                            color = FramaTokens.Error,
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                }
            }

            when (selectedCategory) {
                SettingsCategory.SERVERS -> settingsServersSection(
                    servers = servers,
                    profiles = profiles,
                    confirmRemoveServerId = confirmRemoveServerId,
                    onConfirmRemoveServerIdChange = { confirmRemoveServerId = it },
                    addServerFocus = addServerFocus,
                    newProfileName = newProfileName,
                    onNewProfileNameChange = { newProfileName = it },
                    editingProfileName = editingProfileName,
                    onEditingProfileNameChange = { editingProfileName = it },
                    focusManager = focusManager,
                    keyboardController = keyboardController,
                    onAddServer = onAddServer,
                    onSwitchServer = onSwitchServer,
                    onRemoveServer = onRemoveServer,
                    onSwitchProfile = onSwitchProfile,
                    onCreateProfile = onCreateProfile,
                )

                SettingsCategory.ROUTES -> settingsRoutesSection(
                    activeServer = activeServer,
                    proxyUrlDraft = proxyUrlDraft,
                    editingProxyUrl = editingProxyUrl,
                    testingProxy = testingProxy,
                    savingProxy = savingProxy,
                    endpoints = endpoints,
                    probeResults = probeResults,
                    probingRoutes = probingRoutes,
                    newRouteLabel = newRouteLabel,
                    newRouteUrl = newRouteUrl,
                    editingRouteLabel = editingRouteLabel,
                    editingRouteUrl = editingRouteUrl,
                    scope = scope,
                    repository = repository,
                    focusManager = focusManager,
                    keyboardController = keyboardController,
                    onProxyUrlDraftChange = { proxyUrlDraft = it },
                    onEditingProxyUrlChange = { editingProxyUrl = it },
                    onTestingProxyChange = { testingProxy = it },
                    onSavingProxyChange = { savingProxy = it },
                    onUpdateServerProxy = onUpdateServerProxy,
                    onProbingChange = { probingRoutes = it },
                    onProbeResultsChange = { probeResults = it },
                    onEndpointsChange = { endpoints = it },
                    onStatusBanner = ::publishStatusFeedback,
                    onNewRouteLabelChange = { newRouteLabel = it },
                    onNewRouteUrlChange = { newRouteUrl = it },
                    onEditingRouteLabelChange = { editingRouteLabel = it },
                    onEditingRouteUrlChange = { editingRouteUrl = it },
                    onSelectEndpoint = onSelectEndpoint,
                )

                SettingsCategory.PLAYBACK -> settingsPlaybackSection(
                    preferences = preferences,
                    deviceCapabilities = deviceCapabilities,
                    onUpdatePreferences = onUpdatePreferences,
                    onStatusBanner = ::publishStatusFeedback,
                )

                SettingsCategory.SUBTITLE -> settingsSubtitleSection(
                    preferences = preferences,
                    onUpdatePreferences = onUpdatePreferences,
                )

                SettingsCategory.SYSTEM -> settingsSystemSection(
                    appVersion = appVersion,
                    coreVersion = coreVersion,
                    preferences = preferences,
                    appUpdater = appUpdater,
                    deviceCapabilities = deviceCapabilities,
                    diagnosticsSummary = diagnosticsSummary,
                    clearingDiagnostics = clearingDiagnostics,
                    installState = installState,
                    checkingUpdate = checkingUpdate,
                    updateInfo = updateInfo,
                    updateSourceDraft = updateSourceDraft,
                    editingUpdateSource = editingUpdateSource,
                    pendingOfflineCount = pendingOfflineCount,
                    flushing = flushing,
                    scope = scope,
                    repository = repository,
                    focusManager = focusManager,
                    keyboardController = keyboardController,
                    onCheckingUpdateChange = { checkingUpdate = it },
                    onUpdateInfoChange = { next ->
                        updateInfo = next
                        onUpdateStateSynced(next)
                    },
                    nextUpdateCheckGeneration = {
                        updateCheckGeneration += 1L
                        updateCheckGeneration
                    },
                    currentUpdateCheckGeneration = { updateCheckGeneration },
                    onUpdateSourceDraftChange = { updateSourceDraft = it },
                    onEditingUpdateSourceChange = { editingUpdateSource = it },
                    onPendingOfflineCountChange = { pendingOfflineCount = it },
                    onFlushingChange = { flushing = it },
                    onDiagnosticsSummaryChange = { diagnosticsSummary = it },
                    onClearingDiagnosticsChange = { clearingDiagnostics = it },
                    onUpdatePreferences = onUpdatePreferences,
                    onStatusBanner = ::publishStatusFeedback,
                )
            }
        }
    }
}

@Composable
private fun SettingsCategoryRow(
    category: SettingsCategory,
    selected: Boolean,
    focusRequester: FocusRequester?,
    rightFocusTarget: FocusRequester? = null,
    onSelect: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val scaleState = animateFloatAsState(
        targetValue = if (focused) 1.03f else 1.0f,
        animationSpec = tween(durationMillis = 130),
        label = "setNavScale",
    )
    val shape = RoundedCornerShape(12.dp)
    val bg = when {
        focused -> FramaTokens.FocusFill
        selected -> Color(0x1EFFFFFF)
        else -> Color.Transparent
    }
    val fg = when {
        focused -> FramaTokens.OnFocusFill
        selected -> FramaTokens.TextPrimary
        else -> FramaTokens.TextPrimary.copy(alpha = 0.74f)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer {
                val s = scaleState.value
                scaleX = s
                scaleY = s
            }
            .clip(shape)
            .background(bg)
            .drawBehind {
                if (selected && !focused) {
                    val barW = 3.dp.toPx()
                    val barH = size.height * 0.56f
                    drawRoundRect(
                        color = FramaTokens.AccentGold,
                        topLeft = Offset(0f, (size.height - barH) * 0.5f),
                        size = Size(barW, barH),
                        cornerRadius = CornerRadius(barW * 0.5f, barW * 0.5f),
                    )
                }
            }
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
            .then(
                if (rightFocusTarget != null) {
                    Modifier.focusProperties { right = rightFocusTarget }
                } else {
                    Modifier
                },
            )
            .onFocusChanged {
                focused = it.isFocused || it.hasFocus
                if (focused) onSelect()
            }
            .clickable(onClick = onSelect)
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        FramaVectorIcon(kind = category.icon, tint = fg, size = 18.dp)
        Text(
            text = category.label,
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Medium),
            color = fg,
            maxLines = 1,
        )
    }
}

@Composable
internal fun SettingsRowTile(
    highlighted: Boolean,
    content: @Composable RowScope.() -> Unit,
) {
    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(FramaTokens.Surface)
            .border(
                width = 1.dp,
                color = if (highlighted) FramaTokens.AccentGold.copy(alpha = 0.36f) else FramaTokens.HairlineSubtle,
                shape = shape,
            )
            .padding(horizontal = 20.dp, vertical = 16.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
internal fun cinemaTextFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = FramaTokens.FocusBorder,
    unfocusedBorderColor = FramaTokens.Hairline,
    focusedContainerColor = Color(0xFF1A1A20),
    unfocusedContainerColor = Color(0xFF141419),
    focusedTextColor = FramaTokens.TextPrimary,
    unfocusedTextColor = FramaTokens.TextPrimary,
    focusedLabelColor = FramaTokens.TextPrimary,
    unfocusedLabelColor = FramaTokens.TextSecondary,
    cursorColor = FramaTokens.FocusBorder,
)
