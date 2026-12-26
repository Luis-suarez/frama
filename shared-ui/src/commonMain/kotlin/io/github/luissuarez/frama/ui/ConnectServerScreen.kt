package io.github.luissuarez.frama.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.luissuarez.frama.domain.EmbyRepository
import io.github.luissuarez.frama.domain.PairingSession
import io.github.luissuarez.frama.domain.PlexPinInfo
import io.github.luissuarez.frama.domain.ServerKind
import io.github.luissuarez.frama.domain.ServerLoginRequest
import io.github.luissuarez.frama.domain.ServerProfile
import io.github.luissuarez.frama.domain.UserProfile
import io.github.luissuarez.frama.domain.redactSensitiveText
import io.github.luissuarez.frama.ui.theme.FramaTokens
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal data class ConnectScreenLayout(
    val outerVerticalPaddingDp: Float,
    val headerToBodyGapDp: Float,
    val headerStatusInline: Boolean,
    val panePaddingVerticalDp: Float,
    val panePaddingHorizontalDp: Float,
    val paneGapDp: Float,
    val qrSizeDp: Float,
    val leftSectionGapDp: Float,
    val rightSectionGapDp: Float,
    val estimatedAvailablePaneHeightDp: Float,
    val estimatedLeftContentHeightDp: Float,
    val estimatedRightContentHeightDp: Float,
)

// Responsive 10-foot onboarding layout metrics ensuring 1080p (960x540dp) fits both the QR
// pairing CTA and the saved-servers row cleanly without squashing or clipping either pane.
internal fun resolveConnectScreenLayout(
    viewportWidthDp: Float,
    viewportHeightDp: Float,
    hasStatusBanner: Boolean,
    hasExistingServers: Boolean,
    hasPlexPin: Boolean,
): ConnectScreenLayout {
    val outerVerticalPadding = 28f
    val headerHeight = 56f
    val headerToBodyGap = 12f
    val headerStatusInline = viewportWidthDp >= 820f
    val stackedBannerExtra = if (hasStatusBanner && !headerStatusInline) {
        44f + headerToBodyGap
    } else {
        0f
    }
    val availablePaneHeight = (
        viewportHeightDp - outerVerticalPadding * 2f - headerHeight - headerToBodyGap - stackedBannerExtra
    ).coerceAtLeast(0f)

    val compact = availablePaneHeight < 380f
    val panePaddingVertical = if (compact) 12f else 14f
    val panePaddingHorizontal = if (viewportWidthDp < 820f) 16f else 22f
    val paneGap = if (viewportWidthDp < 820f) 18f else 24f
    val leftSectionGap = if (compact) 6f else 10f
    val rightSectionGap = when {
        compact -> 6f
        hasExistingServers || hasPlexPin -> 8f
        else -> 12f
    }

    // Left pane non-QR overhead: vertical paddings + title(25) + gap(2) + subtitle(20)
    // + pairing status lines(20+17) + refresh button with focus headroom(44) + 3 section gaps.
    val leftFixedHeight = panePaddingVertical * 2f + 25f + 2f + 20f + 37f + 44f + leftSectionGap * 3f
    val qrHeadroom = if (compact) 10f else 24f
    val qrSize = (availablePaneHeight - leftFixedHeight - qrHeadroom).coerceIn(112f, 164f)
    val estimatedLeftHeight = leftFixedHeight + qrSize

    // Right pane breakdown: vertical paddings + server-kind block(25+4+39=68) + address field(64)
    // + credentials row(64) + action buttons(44) + optional Plex PIN(64+gap)
    // + optional saved servers block(1+2+20+4+63=90) + inter-block gaps.
    val rightBlockCount = 4 + (if (hasExistingServers) 1 else 0)
    val rightBaseHeight = panePaddingVertical * 2f + 68f + 64f + 64f + 44f + rightSectionGap * (rightBlockCount - 1)
    val plexExtra = if (hasPlexPin) 64f + rightSectionGap else 0f
    val savedServersExtra = if (hasExistingServers) 90f else 0f
    val estimatedRightHeight = rightBaseHeight + plexExtra + savedServersExtra

    return ConnectScreenLayout(
        outerVerticalPaddingDp = outerVerticalPadding,
        headerToBodyGapDp = headerToBodyGap,
        headerStatusInline = headerStatusInline,
        panePaddingVerticalDp = panePaddingVertical,
        panePaddingHorizontalDp = panePaddingHorizontal,
        paneGapDp = paneGap,
        qrSizeDp = qrSize,
        leftSectionGapDp = leftSectionGap,
        rightSectionGapDp = rightSectionGap,
        estimatedAvailablePaneHeightDp = availablePaneHeight,
        estimatedLeftContentHeightDp = estimatedLeftHeight,
        estimatedRightContentHeightDp = estimatedRightHeight,
    )
}

internal fun shouldShowConnectProfileSwitcher(profiles: List<UserProfile>): Boolean =
    profiles.size > 1

internal fun resolveConnectHeaderSubtitle(
    profiles: List<UserProfile>,
    hasExistingServers: Boolean,
): String {
    val activeProfile = profiles.firstOrNull { it.isActive }
    return if (!hasExistingServers && profiles.size > 1 && activeProfile != null) {
        "当前成员「${activeProfile.name}」尚未添加服务器 · 可扫码配置或点击右上角切换成员"
    } else {
        "连接 Emby · Jellyfin · Plex · 飞牛影视私人影院"
    }
}

/**
 * Cinema-grade two-pane multi-server onboarding screen supporting Emby, Jellyfin, Plex, and fnOS (飞牛影视):
 * - Left pane automatically launches local LAN pairing with a crisp QR code (supports all 4 server types).
 * - Right pane lets users choose server kind, login manually (or request a 4-digit Plex PIN code), and switch saved servers.
 */
@Composable
internal fun ConnectServerScreen(
    existingServers: List<ServerProfile>,
    profiles: List<UserProfile> = emptyList(),
    initialError: String?,
    repository: EmbyRepository,
    lanIpProvider: () -> String?,
    onLoggedIn: () -> Unit,
    onSelectExisting: (String) -> Unit,
    onSwitchProfile: (String) -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var selectedKind by remember { mutableStateOf(ServerKind.EMBY) }
    var serverUrl by remember { mutableStateOf("") }
    var editingServerUrl by remember { mutableStateOf(false) }
    var usernameField by remember { mutableStateOf(TextFieldValue("")) }
    var editingUsername by remember { mutableStateOf(false) }
    var passwordField by remember { mutableStateOf(TextFieldValue("")) }
    var editingPassword by remember { mutableStateOf(false) }
    var proxyUrl by remember { mutableStateOf("") }
    var editingProxy by remember { mutableStateOf(false) }
    var proxyExpanded by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var errorMsg by remember(initialError) { mutableStateOf(initialError) }
    var statusTip by remember { mutableStateOf<String?>(null) }
    var pairing by remember { mutableStateOf<PairingSession?>(null) }
    var pairingError by remember { mutableStateOf<String?>(null) }
    var plexPin by remember { mutableStateOf<PlexPinInfo?>(null) }
    var plexPinLoading by remember { mutableStateOf(false) }
    val primaryActionFocus = remember { FocusRequester() }
    val firstProfileChipFocus = remember { FocusRequester() }
    val firstServerKindFocus = remember { FocusRequester() }
    val addressFocus = remember { FocusRequester() }
    val usernameFocus = remember { FocusRequester() }
    val passwordFocus = remember { FocusRequester() }
    val proxyToggleFocus = remember { FocusRequester() }
    val proxyFocus = remember { FocusRequester() }
    val loginButtonFocus = remember { FocusRequester() }
    val firstSavedServerFocus = remember { FocusRequester() }
    val leftScrollState = rememberScrollState()
    val rightScrollState = rememberScrollState()

    // Auto-expand collapsed proxy input if draft is non-empty or an error mentions proxy validation.
    LaunchedEffect(errorMsg, proxyUrl) {
        if (proxyUrl.isNotBlank() ||
            errorMsg?.contains("代理", ignoreCase = true) == true ||
            errorMsg?.contains("proxy", ignoreCase = true) == true
        ) {
            proxyExpanded = true
        }
    }

    suspend fun startPairingAuto() {
        pairingError = null
        val ip = lanIpProvider()
        if (ip.isNullOrBlank()) {
            pairing = null
            pairingError = "未检测到局域网 IP，请检查 Wi-Fi 或网线连接"
            return
        }
        runCatching { repository.startLanPairing(ip) }
            .onSuccess { pairing = it }
            .onFailure { err ->
                pairing = null
                pairingError = err.message ?: "无法启动扫码服务"
            }
    }

    LaunchedEffect(Unit) {
        // Lock initial focus immediately onto a safe non-input control BEFORE async IO completes,
        // preferring saved servers when present so Android TV never pops up the soft keyboard.
        val initialFocus = if (existingServers.isNotEmpty()) firstSavedServerFocus else primaryActionFocus
        runCatching { initialFocus.requestFocus() }
        keyboardController?.hide()
        startPairingAuto()
        if (existingServers.isEmpty()) {
            runCatching { primaryActionFocus.requestFocus() }
        }
        keyboardController?.hide()
    }

    DisposableEffect(Unit) {
        onDispose {
            scope.launch { runCatching { repository.stopLanPairing() } }
        }
    }

    // Poll LAN QR pairing submission.
    LaunchedEffect(pairing?.token) {
        val session = pairing ?: return@LaunchedEffect
        while (true) {
            delay(2_000L)
            val submitted = runCatching { repository.pollLanPairingResult(session.token) }.getOrNull()
            if (submitted != null) {
                busy = true
                errorMsg = null
                runCatching {
                    repository.addAndLoginServer(submitted)
                    repository.stopLanPairing()
                }.onSuccess {
                    pairing = null
                    busy = false
                    onLoggedIn()
                }.onFailure { err ->
                    busy = false
                    errorMsg = "扫码登录失败：${err.message ?: "请检查服务器地址与凭据"}"
                }
                break
            }
        }
    }

    // Poll Plex.tv 4-digit PIN authorization automatically once requested (honoring any configured pre-login proxy).
    LaunchedEffect(plexPin?.pinId, proxyUrl) {
        val activePin = plexPin ?: return@LaunchedEffect
        val effectiveProxy = proxyUrl.trim().takeIf { it.isNotEmpty() }
        repeat(120) {
            delay(3_000L)
            val token = runCatching { repository.pollPlexPinAuth(activePin.pinId, effectiveProxy) }.getOrNull()
            if (!token.isNullOrBlank()) {
                passwordField = TextFieldValue(token, TextRange(token.length))
                plexPin = null
                statusTip = "Plex 账号授权成功！已自动填入 Token，点击「连接并登录」即可完成"
                return@LaunchedEffect
            }
        }
    }

    fun submitManualLogin() {
        keyboardController?.hide()
        scope.launch {
            busy = true
            errorMsg = null
            statusTip = null
            runCatching {
                repository.addAndLoginServer(
                    ServerLoginRequest(
                        serverKind = selectedKind,
                        serverUrl = serverUrl,
                        username = usernameField.text,
                        password = passwordField.text,
                        proxyUrl = proxyUrl.trim().takeIf { it.isNotEmpty() },
                    ),
                )
            }.onSuccess {
                busy = false
                onLoggedIn()
            }.onFailure { err ->
                busy = false
                errorMsg = err.message ?: "登录失败"
            }
        }
    }

    val statusBannerText = errorMsg ?: statusTip
    val isErrorBanner = errorMsg != null
    val showProfileSwitcher = shouldShowConnectProfileSwitcher(profiles)
    val headerSubtitle = remember(profiles, existingServers.isNotEmpty()) {
        resolveConnectHeaderSubtitle(profiles, hasExistingServers = existingServers.isNotEmpty())
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.radialGradient(
                    colors = listOf(
                        Color(0xFF1A1419),
                        FramaTokens.Background,
                    ),
                ),
            ),
    ) {
        val layout = resolveConnectScreenLayout(
            viewportWidthDp = maxWidth.value,
            viewportHeightDp = maxHeight.value,
            hasStatusBanner = statusBannerText != null,
            hasExistingServers = existingServers.isNotEmpty(),
            hasPlexPin = selectedKind == ServerKind.PLEX && plexPin != null,
        )
        val inlineStatusBanner = layout.headerStatusInline && statusBannerText != null && !showProfileSwitcher

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    horizontal = FramaTokens.OverscanHorizontal,
                    vertical = layout.outerVerticalPaddingDp.dp,
                ),
            verticalArrangement = Arrangement.spacedBy(layout.headerToBodyGapDp.dp),
        ) {
            // Minimal Cinema Brand Header (hosts multi-profile switcher or inline status pill without vertical bloat)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(20.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = if (showProfileSwitcher) Modifier.weight(1f) else Modifier,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FramaBrandMark(size = 34.dp)
                    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Text(
                            text = "Frama 帧影",
                            style = MaterialTheme.typography.headlineLarge,
                        )
                        Text(
                            text = headerSubtitle,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                if (showProfileSwitcher) {
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        itemsIndexed(profiles, key = { _, p -> p.id }) { index, profile ->
                            CinemaFocusableChip(
                                title = profile.name,
                                subtitle = if (profile.isActive) "当前空间" else "切换空间",
                                selected = profile.isActive,
                                compact = true,
                                modifier = Modifier
                                    .then(
                                        if (index == 0) {
                                            Modifier.focusRequester(firstProfileChipFocus)
                                        } else {
                                            Modifier
                                        },
                                    )
                                    .focusProperties {
                                        down = firstServerKindFocus
                                    },
                                onClick = {
                                    if (!busy && !profile.isActive) {
                                        onSwitchProfile(profile.id)
                                    }
                                },
                            )
                        }
                    }
                } else if (inlineStatusBanner) {
                    Box(
                        modifier = Modifier.weight(1f),
                        contentAlignment = Alignment.CenterEnd,
                    ) {
                        ConnectStatusBanner(
                            message = statusBannerText.orEmpty(),
                            isError = isErrorBanner,
                            inline = true,
                        )
                    }
                }
            }

            if (!inlineStatusBanner && statusBannerText != null) {
                ConnectStatusBanner(
                    message = statusBannerText,
                    isError = isErrorBanner,
                    inline = false,
                )
            }

            // Two-Pane Onboarding Content (both panes guard against squashing via verticalScroll outside padding)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                horizontalArrangement = Arrangement.spacedBy(layout.paneGapDp.dp),
            ) {
                // Left Pane: Scannable QR Pairing (All 4 server types, responsive QR + scroll safeguard)
                Column(
                    modifier = Modifier
                        .weight(0.42f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(18.dp))
                        .background(FramaTokens.Surface)
                        .border(1.dp, FramaTokens.Hairline, RoundedCornerShape(18.dp))
                        .verticalScroll(leftScrollState)
                        .padding(
                            horizontal = layout.panePaddingHorizontalDp.dp,
                            vertical = layout.panePaddingVerticalDp.dp,
                        ),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        text = "手机扫码配对",
                        style = MaterialTheme.typography.headlineSmall,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = "支持 Emby / Jellyfin / Plex / 飞牛一键提交",
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(layout.leftSectionGapDp.dp))

                    val activePairing = pairing
                    if (activePairing != null) {
                        QrCodeCanvas(
                            payload = activePairing.pairUrl,
                            size = layout.qrSizeDp.dp,
                        )
                        Spacer(Modifier.height(layout.leftSectionGapDp.dp))
                        PairingCountdownBadge(
                            sessionToken = activePairing.token,
                            expiresInSecs = activePairing.expiresInSecs.toInt().coerceAtLeast(60),
                        )
                        val hostPort = activePairing.pairUrl
                            .removePrefix("http://")
                            .removePrefix("https://")
                            .substringBefore("/")
                        Text(
                            text = "同一 Wi-Fi：$hostPort",
                            color = FramaTokens.TextSecondary,
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .height(layout.qrSizeDp.dp)
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(FramaTokens.SurfaceElevated),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = pairingError ?: "正在生成局域网二维码…",
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (pairingError != null) FramaTokens.Error else FramaTokens.TextSecondary,
                            )
                        }
                    }
                    Spacer(Modifier.height(layout.leftSectionGapDp.dp))
                    CinemaActionButton(
                        text = if (activePairing != null) "刷新二维码" else "重新生成二维码",
                        icon = FramaIconKind.REFRESH,
                        primary = activePairing == null,
                        enabled = !busy,
                        modifier = Modifier
                            .focusRequester(primaryActionFocus)
                            .focusProperties {
                                right = firstServerKindFocus
                                if (showProfileSwitcher) {
                                    up = firstProfileChipFocus
                                }
                            },
                        onClick = {
                            scope.launch {
                                runCatching { repository.stopLanPairing() }
                                startPairingAuto()
                            }
                        },
                    )
                }

                // Right Pane: Server Kind Selector + Manual Login / Plex PIN + Quick Switch
                Column(
                    modifier = Modifier
                        .weight(0.58f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(18.dp))
                        .background(FramaTokens.Surface)
                        .border(1.dp, FramaTokens.Hairline, RoundedCornerShape(18.dp))
                        .verticalScroll(rightScrollState)
                        .padding(
                            horizontal = layout.panePaddingHorizontalDp.dp,
                            vertical = layout.panePaddingVerticalDp.dp,
                        ),
                    verticalArrangement = Arrangement.spacedBy(layout.rightSectionGapDp.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "选择服务器类型",
                            style = MaterialTheme.typography.headlineSmall,
                        )

                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 3.dp),
                        ) {
                            itemsIndexed(ServerKind.entries, key = { _, it -> it.name }) { index, kind ->
                                CinemaFocusableChip(
                                    title = kind.displayLabel,
                                    icon = serverKindIcon(kind),
                                    iconAccent = serverKindAccent(kind),
                                    selected = selectedKind == kind,
                                    compact = true,
                                    modifier = Modifier
                                        .then(
                                            if (index == 0) {
                                                Modifier.focusRequester(firstServerKindFocus)
                                            } else {
                                                Modifier
                                            },
                                        )
                                        .focusProperties {
                                            down = addressFocus
                                            if (showProfileSwitcher) up = firstProfileChipFocus
                                            if (index == 0) left = primaryActionFocus
                                        },
                                    onClick = {
                                        selectedKind = kind
                                        errorMsg = null
                                        statusTip = null
                                        if (kind != ServerKind.PLEX) {
                                            plexPin = null
                                        }
                                    },
                                )
                            }
                        }
                    }

                    OutlinedTextField(
                        value = serverUrl,
                        onValueChange = { serverUrl = it },
                        readOnly = !editingServerUrl,
                        label = { Text("${selectedKind.displayLabel} 地址（按确定键输入，如 ${selectedKind.urlHint}）") },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                        keyboardActions = KeyboardActions(
                            onNext = {
                                editingServerUrl = false
                                keyboardController?.hide()
                                runCatching {
                                    if (selectedKind == ServerKind.PLEX) {
                                        passwordFocus.requestFocus()
                                    } else {
                                        usernameFocus.requestFocus()
                                    }
                                }
                            },
                        ),
                        colors = cinemaTextFieldColors(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(addressFocus)
                            .tvConfirmToEditTextField(
                                focusManager = focusManager,
                                editing = editingServerUrl,
                                textEmpty = serverUrl.isEmpty(),
                                onEditingChanged = { editingServerUrl = it },
                                upTarget = firstServerKindFocus,
                                downTarget = if (selectedKind == ServerKind.PLEX) passwordFocus else usernameFocus,
                                leftTarget = primaryActionFocus,
                                onShowKeyboard = { keyboardController?.show() },
                                onHideKeyboard = { keyboardController?.hide() },
                            ),
                    )

                    if (selectedKind == ServerKind.PLEX) {
                        val activePin = plexPin
                        if (activePin != null) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(FramaTokens.ServerPlex.copy(alpha = 0.14f))
                                    .border(
                                        1.dp,
                                        FramaTokens.ServerPlex.copy(alpha = 0.45f),
                                        RoundedCornerShape(12.dp),
                                    )
                                    .padding(horizontal = 16.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = "访问 plex.tv/link 输入授权码",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = FramaTokens.TextPrimary,
                                    )
                                    Text(
                                        text = "等待授权中，完成后自动填入 X-Plex-Token…",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = FramaTokens.TextSecondary,
                                    )
                                }
                                Text(
                                    text = activePin.code,
                                    style = MaterialTheme.typography.headlineLarge,
                                    color = FramaTokens.ServerPlex,
                                )
                            }
                        }

                        OutlinedTextField(
                            value = passwordField,
                            onValueChange = { passwordField = it },
                            readOnly = !editingPassword,
                            label = { Text("X-Plex-Token（按确定输入，或点击下方获取 4 位 PIN 码）") },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(
                                onDone = {
                                    editingPassword = false
                                    submitManualLogin()
                                },
                            ),
                            colors = cinemaTextFieldColors(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(passwordFocus)
                                .tvConfirmToEditTextField(
                                    focusManager = focusManager,
                                    editing = editingPassword,
                                    textEmpty = passwordField.text.isEmpty(),
                                    onEditingChanged = { editingPassword = it },
                                    upTarget = addressFocus,
                                    downTarget = proxyToggleFocus,
                                    leftTarget = primaryActionFocus,
                                    allowLeftEscapeWhenEditing = passwordField.selection.collapsed &&
                                        passwordField.selection.start == 0,
                                    onShowKeyboard = { keyboardController?.show() },
                                    onHideKeyboard = { keyboardController?.hide() },
                                ),
                        )
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            OutlinedTextField(
                                value = usernameField,
                                onValueChange = { usernameField = it },
                                readOnly = !editingUsername,
                                label = {
                                    Text(
                                        if (selectedKind == ServerKind.FNOS) "飞牛账号" else "用户名",
                                    )
                                },
                                singleLine = true,
                                shape = RoundedCornerShape(12.dp),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                                keyboardActions = KeyboardActions(
                                    onNext = {
                                        editingUsername = false
                                        keyboardController?.hide()
                                        runCatching { passwordFocus.requestFocus() }
                                    },
                                ),
                                colors = cinemaTextFieldColors(),
                                modifier = Modifier
                                    .weight(1f)
                                    .focusRequester(usernameFocus)
                                    .tvConfirmToEditTextField(
                                        focusManager = focusManager,
                                        editing = editingUsername,
                                        textEmpty = usernameField.text.isEmpty(),
                                        onEditingChanged = { editingUsername = it },
                                        upTarget = addressFocus,
                                        downTarget = proxyToggleFocus,
                                        leftTarget = primaryActionFocus,
                                        rightTarget = passwordFocus,
                                        allowLeftEscapeWhenEditing = usernameField.selection.collapsed &&
                                            usernameField.selection.start == 0,
                                        allowRightEscapeWhenEditing = usernameField.selection.collapsed &&
                                            usernameField.selection.end == usernameField.text.length,
                                        onShowKeyboard = { keyboardController?.show() },
                                        onHideKeyboard = { keyboardController?.hide() },
                                    ),
                            )
                            OutlinedTextField(
                                value = passwordField,
                                onValueChange = { passwordField = it },
                                readOnly = !editingPassword,
                                label = { Text("密码") },
                                singleLine = true,
                                shape = RoundedCornerShape(12.dp),
                                visualTransformation = PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                                keyboardActions = KeyboardActions(
                                    onNext = {
                                        editingPassword = false
                                        keyboardController?.hide()
                                        runCatching {
                                            if (proxyExpanded) {
                                                proxyFocus.requestFocus()
                                            } else {
                                                loginButtonFocus.requestFocus()
                                            }
                                        }
                                    },
                                ),
                                colors = cinemaTextFieldColors(),
                                modifier = Modifier
                                    .weight(1f)
                                    .focusRequester(passwordFocus)
                                    .tvConfirmToEditTextField(
                                        focusManager = focusManager,
                                        editing = editingPassword,
                                        textEmpty = passwordField.text.isEmpty(),
                                        onEditingChanged = { editingPassword = it },
                                        upTarget = addressFocus,
                                        downTarget = proxyToggleFocus,
                                        leftTarget = usernameFocus,
                                        allowLeftEscapeWhenEditing = passwordField.selection.collapsed &&
                                            passwordField.selection.start == 0,
                                        onShowKeyboard = { keyboardController?.show() },
                                        onHideKeyboard = { keyboardController?.hide() },
                                    ),
                            )
                        }
                    }

                    // Decision 2.A: Collapse optional per-server HTTP proxy behind an explicit pill with live summary.
                    val cleanProxyDraft = proxyUrl.trim()
                    val proxySummary = when {
                        cleanProxyDraft.isEmpty() -> if (proxyExpanded) "当前直连 · 按确认收起" else "选填 · 当前直连"
                        else -> "已填写：${redactSensitiveText(cleanProxyDraft)}"
                    }
                    CinemaFocusableChip(
                        title = "高级：专属 HTTP 代理",
                        subtitle = proxySummary,
                        icon = if (proxyExpanded) FramaIconKind.CHEVRON_DOWN else FramaIconKind.CHEVRON_RIGHT,
                        selected = cleanProxyDraft.isNotEmpty(),
                        compact = true,
                        modifier = Modifier
                            .focusRequester(proxyToggleFocus)
                            .focusProperties {
                                left = primaryActionFocus
                                up = if (selectedKind == ServerKind.PLEX) passwordFocus else usernameFocus
                                down = if (proxyExpanded) proxyFocus else loginButtonFocus
                            },
                        onClick = { proxyExpanded = !proxyExpanded },
                    )

                    if (proxyExpanded) {
                        OutlinedTextField(
                            value = proxyUrl,
                            onValueChange = { proxyUrl = it },
                            readOnly = !editingProxy,
                            label = { Text("专属 HTTP 代理（如 192.168.1.10:7890，留空直连）") },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(
                                onDone = {
                                    editingProxy = false
                                    submitManualLogin()
                                },
                            ),
                            colors = cinemaTextFieldColors(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(proxyFocus)
                                .tvConfirmToEditTextField(
                                    focusManager = focusManager,
                                    editing = editingProxy,
                                    textEmpty = proxyUrl.isEmpty(),
                                    onEditingChanged = { editingProxy = it },
                                    upTarget = proxyToggleFocus,
                                    downTarget = loginButtonFocus,
                                    leftTarget = primaryActionFocus,
                                    onShowKeyboard = { keyboardController?.show() },
                                    onHideKeyboard = { keyboardController?.hide() },
                                ),
                        )
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CinemaActionButton(
                            text = if (busy) "正在登录…" else "连接并登录",
                            icon = FramaIconKind.PLAY,
                            primary = true,
                            enabled = !busy,
                            modifier = Modifier
                                .focusRequester(loginButtonFocus)
                                .focusProperties {
                                    left = primaryActionFocus
                                    if (existingServers.isNotEmpty()) {
                                        down = firstSavedServerFocus
                                    }
                                },
                            onClick = { submitManualLogin() },
                        )
                        if (selectedKind == ServerKind.PLEX) {
                            CinemaActionButton(
                                text = if (plexPinLoading) "获取中…" else "获取 Plex PIN 码",
                                icon = FramaIconKind.SERVER_PLEX,
                                primary = false,
                                enabled = !busy && !plexPinLoading,
                                modifier = Modifier.focusProperties {
                                    if (existingServers.isNotEmpty()) {
                                        down = firstSavedServerFocus
                                    }
                                },
                                onClick = {
                                    scope.launch {
                                        plexPinLoading = true
                                        errorMsg = null
                                        val effectiveProxy = proxyUrl.trim().takeIf { it.isNotEmpty() }
                                        runCatching { repository.startPlexPinAuth(effectiveProxy) }
                                            .onSuccess { plexPin = it }
                                            .onFailure { err ->
                                                errorMsg = "获取 Plex PIN 失败：${err.message ?: "请检查网络"}"
                                            }
                                        plexPinLoading = false
                                    }
                                },
                            )
                        }
                    }

                    if (existingServers.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(1.dp)
                                    .background(FramaTokens.HairlineSubtle),
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = "已保存的服务器",
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = FramaTokens.TextSecondary,
                            )
                            LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 3.dp),
                            ) {
                                itemsIndexed(existingServers, key = { _, it -> it.id }) { index, srv ->
                                    CinemaFocusableChip(
                                        title = srv.name,
                                        subtitle = "${srv.serverKind.shortBadge} · ${srv.username}",
                                        icon = serverKindIcon(srv.serverKind),
                                        iconAccent = serverKindAccent(srv.serverKind),
                                        compact = true,
                                        modifier = Modifier
                                            .then(
                                                if (index == 0) {
                                                    Modifier.focusRequester(firstSavedServerFocus)
                                                } else {
                                                    Modifier
                                                },
                                            )
                                            .focusProperties {
                                                up = loginButtonFocus
                                                if (index == 0) left = primaryActionFocus
                                            },
                                        onClick = { onSelectExisting(srv.id) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Isolated QR pairing countdown label so 1-second ticks NEVER recompose [ConnectServerScreen].
 */
@Composable
private fun PairingCountdownBadge(
    sessionToken: String,
    expiresInSecs: Int,
) {
    var remainingSecs by remember(sessionToken) { mutableStateOf(expiresInSecs) }
    LaunchedEffect(sessionToken) {
        while (remainingSecs > 0) {
            delay(1_000L)
            remainingSecs = (remainingSecs - 1).coerceAtLeast(0)
        }
    }
    val text = if (remainingSecs > 0) {
        val m = remainingSecs / 60
        val s = remainingSecs % 60
        "扫码已就绪 · 有效 ${m.toString().padStart(2, '0')}:${s.toString().padStart(2, '0')}"
    } else {
        "二维码已过期 · 请按刷新重新生成"
    }
    Text(
        text = text,
        color = if (remainingSecs > 0) FramaTokens.AccentGold else FramaTokens.Error,
        style = MaterialTheme.typography.bodyMedium.copy(
            fontWeight = FontWeight.SemiBold,
            fontFeatureSettings = "tnum",
        ),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun ConnectStatusBanner(
    message: String,
    isError: Boolean,
    inline: Boolean,
) {
    val bgColor = if (isError) Color(0x28FF6B6B) else Color(0x244ADE80)
    val borderColor = if (isError) Color(0x52FF6B6B) else Color(0x484ADE80)
    val textColor = if (isError) FramaTokens.Error else FramaTokens.Success
    val shape = RoundedCornerShape(12.dp)

    Box(
        modifier = Modifier
            .then(if (inline) Modifier.widthIn(max = 500.dp) else Modifier.fillMaxWidth())
            .clip(shape)
            .background(bgColor)
            .border(1.dp, borderColor, shape)
            .padding(horizontal = 14.dp, vertical = if (inline) 7.dp else 8.dp),
    ) {
        Text(
            text = message,
            color = textColor,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
