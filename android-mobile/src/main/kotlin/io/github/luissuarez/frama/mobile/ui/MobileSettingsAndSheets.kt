package io.github.luissuarez.frama.mobile.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsIgnoringVisibility
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.horizontalScroll
import coil3.compose.AsyncImage
import io.github.luissuarez.frama.domain.CellularQualityTier
import io.github.luissuarez.frama.domain.ImportedServerHint
import io.github.luissuarez.frama.domain.OfflineDownloadRecord
import io.github.luissuarez.frama.domain.PlexDiscoveredServer
import io.github.luissuarez.frama.domain.OfflineDownloadStatus
import io.github.luissuarez.frama.domain.ServerKind
import io.github.luissuarez.frama.domain.ServerLoginRequest
import io.github.luissuarez.frama.domain.parseClipboardServerText
import io.github.luissuarez.frama.domain.redactSensitiveText
import io.github.luissuarez.frama.mobile.platform.LanServerDiscoveryManager
import io.github.luissuarez.frama.mobile.platform.MobileNetworkHelper
import io.github.luissuarez.frama.mobile.platform.TvQrScannerView
import io.github.luissuarez.frama.platform.UpdateInstallPhase
import io.github.luissuarez.frama.platform.UpdateInstallState
import io.github.luissuarez.frama.platform.formatByteSize
import io.github.luissuarez.frama.player.BufferPreset

private enum class SettingsTabGroup(val label: String, val icon: MobileIcon) {
    SERVER("服务器与多端协同", MobileIcon.SERVER),
    NETWORK("线路、缓存与 5G", MobileIcon.WIFI),
    PLAYBACK("播放与字幕", MobileIcon.SLIDERS),
    UPDATE("应用更新与关于", MobileIcon.DOWNLOAD),
}

/**
 * Completely de-TV-ified Mobile Settings screen:
 * - Zero in-app per-account proxy UI or proxy badges (follows Android system network stack).
 * - Multi-route speed test + 4-bar signal strength, Offline Cache manager, 5G cellular quality 3-tier,
 *   LAN TV QR push wizard, encrypted FRAMA-CFG-V1 transfer, and dual-channel APK OTA.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MobileSettingsScreen(
    uiState: MobileUiState,
    offlineCount: Int,
    isTablet: Boolean,
    stateHolder: MobileAppStateHolder,
) {
    val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBottom = WindowInsets.navigationBarsIgnoringVisibility.asPaddingValues().calculateBottomPadding()
    val layoutDir = LocalLayoutDirection.current
    val cutoutPad = WindowInsets.displayCutout.asPaddingValues()
    val horizontalPad = (if (isTablet) 28.dp else 16.dp) +
        maxOf(cutoutPad.calculateStartPadding(layoutDir), cutoutPad.calculateEndPadding(layoutDir))
    var activeGroup by remember { mutableStateOf(SettingsTabGroup.SERVER) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MobileTokens.Bg)
            .padding(top = statusTop + if (isTablet) 14.dp else 12.dp)
            .testTag("screen_settings"),
    ) {
        Column(modifier = Modifier.padding(horizontal = horizontalPad, vertical = 4.dp)) {
            Text(
                text = "设置",
                style = MaterialTheme.typography.headlineMedium,
                color = MobileTokens.TextPrimary,
            )
            Text(
                text = "${uiState.activeProfile.name} · v${stateHolder.appVersion}",
                fontSize = 12.5.sp,
                color = MobileTokens.TextMuted,
            )
        }

        Spacer(Modifier.height(12.dp))

        if (isTablet) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = horizontalPad),
                horizontalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                Column(
                    modifier = Modifier
                        .width(236.dp)
                        .verticalScroll(rememberScrollState())
                        .clip(RoundedCornerShape(18.dp))
                        .background(MobileTokens.Surface)
                        .border(1.dp, MobileTokens.HairlineSubtle, RoundedCornerShape(18.dp))
                        .padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    SettingsTabGroup.entries.forEach { tab ->
                        val selected = activeGroup == tab
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = MobileTokens.MinTouchTarget)
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (selected) Color(0x1AFFFFFF) else Color.Transparent)
                                .clickable { activeGroup = tab }
                                .semantics {
                                    role = Role.Tab
                                    this.selected = selected
                                }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            MobileVectorIcon(
                                tab.icon,
                                if (selected) MobileTokens.TextPrimary else MobileTokens.TextSecondary,
                                size = 18.dp,
                            )
                            Text(
                                text = tab.label,
                                fontSize = 13.5.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                color = if (selected) MobileTokens.TextPrimary else MobileTokens.TextSecondary,
                            )
                        }
                    }
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .verticalScroll(rememberScrollState())
                        .padding(bottom = navBottom + 32.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    when (activeGroup) {
                        SettingsTabGroup.SERVER -> SettingsServerCard(uiState, stateHolder)
                        SettingsTabGroup.NETWORK -> {
                            SettingsRoutesCard(uiState, stateHolder)
                            SettingsOfflineAndCellularCard(uiState, offlineCount, stateHolder)
                        }
                        SettingsTabGroup.PLAYBACK -> SettingsPlaybackCard(uiState, stateHolder)
                        SettingsTabGroup.UPDATE -> SettingsUpdateCard(uiState, stateHolder)
                    }
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(start = horizontalPad, end = horizontalPad, bottom = navBottom + 32.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                SettingsServerCard(uiState, stateHolder)
                SettingsRoutesCard(uiState, stateHolder)
                SettingsOfflineAndCellularCard(uiState, offlineCount, stateHolder)
                SettingsPlaybackCard(uiState, stateHolder)
                SettingsUpdateCard(uiState, stateHolder)
            }
        }
    }
}

@Composable
private fun SettingsGroupCard(
    title: String,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(MobileTokens.Surface)
            .border(1.dp, MobileTokens.HairlineSubtle, RoundedCornerShape(18.dp)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = title,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = MobileTokens.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            trailing?.invoke()
        }
        content()
    }
}

@Composable
private fun SettingsActionRow(
    icon: MobileIcon,
    iconTint: Color = MobileTokens.TextPrimary,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    testTagName: String? = null,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(MobileTokens.HairlineSubtle),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (testTagName != null) Modifier.testTag(testTagName) else Modifier)
                .defaultMinSize(minHeight = 60.dp)
                .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                .padding(horizontal = 16.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(MobileTokens.SurfaceElevated)
                    .border(1.dp, MobileTokens.HairlineSubtle, RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center,
            ) {
                MobileVectorIcon(icon, if (enabled) iconTint else MobileTokens.TextMuted, size = 18.dp)
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = if (enabled) MobileTokens.TextPrimary else MobileTokens.TextMuted,
                )
                Text(
                    text = subtitle,
                    fontSize = 12.sp,
                    color = MobileTokens.TextMuted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (enabled) {
                MobileVectorIcon(MobileIcon.CHEVRON_RIGHT, MobileTokens.TextSecondary, size = 17.dp)
            }
        }
    }
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(MobileTokens.HairlineSubtle),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 60.dp)
                .clickable(enabled = enabled, role = Role.Switch) { onCheckedChange(!checked) }
                .semantics(mergeDescendants = true) {
                    stateDescription = if (checked) "已开启" else "已关闭"
                }
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = if (enabled) MobileTokens.TextPrimary else MobileTokens.TextMuted,
                )
                Text(text = subtitle, fontSize = 12.sp, color = MobileTokens.TextMuted)
            }
            MobileToggleSwitch(
                checked = checked,
                onCheckedChange = onCheckedChange,
                label = title,
                enabled = enabled,
                interactive = false,
            )
        }
    }
}

@Composable
private fun SettingsServerCard(
    uiState: MobileUiState,
    stateHolder: MobileAppStateHolder,
) {
    val srv = uiState.activeServer
    val readonlyKids = uiState.kidsBorrowingPersonalServer
    SettingsGroupCard(
        title = "媒体服务器与多端协同",
        trailing = srv?.let {
            {
                val accent = mobileServerAccent(it.serverKind)
                MobileSpecPill(
                    text = it.serverKind.displayLabel,
                    textColor = accent,
                    borderColor = accent.copy(alpha = 0.45f),
                )
            }
        },
    ) {
        SettingsActionRow(
            icon = MobileIcon.PLUS,
            iconTint = MobileTokens.AccentGold,
            title = "添加媒体服务器",
            subtitle = "局域网自动发现 NAS、剪贴板粘贴或浏览器授权登录 Plex",
            onClick = { stateHolder.openSheet(MobileSheet.ADD_SERVER) },
            testTagName = "row_add_server",
        )
        SettingsActionRow(
            icon = MobileIcon.SERVER,
            iconTint = srv?.let { mobileServerAccent(it.serverKind) } ?: MobileTokens.TextPrimary,
            title = "${srv?.name ?: "尚未配置"}（共 ${uiState.servers.size} 台）",
            subtitle = "${uiState.activeProfile.name} · ${srv?.baseUrl ?: "点击切换服务器或儿童空间"}",
            onClick = { stateHolder.openSheet(MobileSheet.SERVER_SWITCHER) },
            testTagName = "row_switch_server",
        )
        SettingsActionRow(
            icon = MobileIcon.SCAN,
            title = "扫码推送配置给客厅电视",
            subtitle = if (readonlyKids) "儿童只读模式下已锁定，退出儿童模式后可用" else "扫描电视端配服二维码，一键将服务器推送至 Android TV",
            onClick = { stateHolder.openSheet(MobileSheet.PUSH_TO_TV) },
            enabled = !readonlyKids,
            testTagName = "row_push_tv",
        )
        SettingsActionRow(
            icon = MobileIcon.FILE_TEXT,
            title = "加密配置包导入与导出",
            subtitle = if (readonlyKids) "儿童只读模式下已锁定，退出儿童模式后可用" else "多设备跨端迁移配置，导入时自动适配本机网络",
            onClick = { stateHolder.openSheet(MobileSheet.CONFIG_TRANSFER) },
            enabled = !readonlyKids,
            testTagName = "row_config_transfer",
        )
    }
}

@Composable
private fun SettingsRoutesCard(
    uiState: MobileUiState,
    stateHolder: MobileAppStateHolder,
) {
    val srv = uiState.activeServer ?: return
    val readonlyKids = uiState.kidsBorrowingPersonalServer
    var showAddRoute by remember { mutableStateOf(false) }
    var routeLabel by remember { mutableStateOf("") }
    var routeUrl by remember { mutableStateOf("") }

    SettingsGroupCard(
        title = "多线路测速",
        trailing = if (readonlyKids) {
            {
                MobileSpecPill(text = "只读锁定", textColor = MobileTokens.TextMuted)
            }
        } else {
            {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Box(
                        modifier = Modifier
                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            .clickable(role = Role.Button) { showAddRoute = !showAddRoute }
                            .padding(horizontal = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (showAddRoute) "收起" else "+ 线路",
                            fontSize = 12.5.sp,
                            color = MobileTokens.TextSecondary,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                    Box(
                        modifier = Modifier
                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            .clickable(enabled = !uiState.routeProbing, role = Role.Button) { stateHolder.probeActiveServerEndpoints() }
                            .padding(horizontal = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (uiState.routeProbing) "测速中" else "测速",
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MobileTokens.AccentGold,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        },
    ) {
        Column(
            modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(horizontal = 2.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(mobileServerAccent(srv.serverKind)),
                )
                Text(
                    text = "当前服务器：${srv.name}",
                    fontSize = 12.sp,
                    color = MobileTokens.TextMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val probeByUrl = uiState.routeProbeResults.associateBy { it.baseUrl }
            val endpoints = uiState.serverEndpoints
            if (endpoints.isEmpty()) {
                RouteTile(
                    label = "默认线路",
                    url = srv.baseUrl,
                    latencyMs = probeByUrl[srv.baseUrl]?.latencyMs,
                    reachable = probeByUrl[srv.baseUrl]?.reachable ?: true,
                    active = true,
                    onClick = null,
                    onDelete = null,
                )
            } else {
                endpoints.forEach { ep ->
                    val probe = probeByUrl[ep.baseUrl]
                    val canDelete = !readonlyKids && !ep.isActiveUrl && endpoints.size > 1
                    RouteTile(
                        label = ep.label,
                        url = ep.baseUrl,
                        latencyMs = probe?.latencyMs ?: ep.lastLatencyMs,
                        reachable = probe?.reachable ?: true,
                        active = ep.isActiveUrl,
                        onClick = if (ep.isActiveUrl || readonlyKids) null else {
                            { stateHolder.selectServerEndpoint(ep.baseUrl) }
                        },
                        onDelete = if (canDelete) {
                            { stateHolder.removeServerEndpoint(ep.id, ep.baseUrl) }
                        } else {
                            null
                        },
                    )
                }
            }

            if (showAddRoute && !readonlyKids) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(MobileTokens.SurfaceElevated)
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    MobileTextField(
                        value = routeLabel,
                        onValueChange = { routeLabel = it },
                        label = "线路名称",
                        placeholder = "例如：家庭内网 / 备用域名",
                    )
                    MobileTextField(
                        value = routeUrl,
                        onValueChange = { routeUrl = it },
                        label = "线路地址",
                        placeholder = "https://alt.home.example:8920",
                    )
                    MobilePrimaryCtaButton(
                        text = "添加备用线路",
                        onClick = {
                            if (routeUrl.isNotBlank()) {
                                stateHolder.addServerEndpoint(routeLabel.ifBlank { "备用线路" }, routeUrl.trim())
                                routeLabel = ""
                                routeUrl = ""
                                showAddRoute = false
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0x0AFFFFFF))
                    .border(1.dp, MobileTokens.HairlineSubtle, RoundedCornerShape(12.dp))
                    .padding(10.dp),
            ) {
                Text(
                    text = "网络访问自动适配当前系统 Wi-Fi 与移动数据，外出切网无需手动调整。",
                    fontSize = 12.sp,
                    color = MobileTokens.TextMuted,
                )
            }
        }
    }
}

@Composable
private fun RouteTile(
    label: String,
    url: String,
    latencyMs: Long?,
    reachable: Boolean,
    active: Boolean,
    onClick: (() -> Unit)?,
    onDelete: (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 56.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (active) Color(0x144ADE80) else MobileTokens.SurfaceElevated)
            .border(
                1.dp,
                if (active) Color(0x6B4ADE80) else MobileTokens.HairlineSubtle,
                RoundedCornerShape(12.dp),
            )
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(start = 12.dp, end = if (onDelete != null) 4.dp else 12.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = label,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MobileTokens.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (active) {
                    MobileSpecPill(
                        text = "使用中",
                        textColor = MobileTokens.Success,
                        backgroundColor = Color(0x244ADE80),
                        borderColor = Color(0x5C4ADE80),
                    )
                }
            }
            Text(
                text = url,
                fontSize = 11.5.sp,
                fontFamily = FontFamily.Monospace,
                color = MobileTokens.TextMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            SignalBarsIcon(latencyMs = latencyMs, reachable = reachable, size = 16.dp)
            Text(
                text = when {
                    !reachable -> "不可达"
                    latencyMs != null -> "${latencyMs} ms"
                    else -> "未测"
                },
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                color = when {
                    !reachable -> MobileTokens.Error
                    latencyMs == null -> MobileTokens.TextMuted
                    latencyMs <= 120L -> MobileTokens.Success
                    latencyMs <= 280L -> MobileTokens.AccentGold
                    else -> MobileTokens.Error
                },
            )
            if (onDelete != null) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onDelete)
                        .semantics {
                            role = Role.Button
                            contentDescription = "删除备用线路 $label"
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    MobileVectorIcon(MobileIcon.TRASH, MobileTokens.Error, size = 16.dp)
                }
            }
        }
    }
}

@Composable
private fun SettingsOfflineAndCellularCard(
    uiState: MobileUiState,
    offlineCount: Int,
    stateHolder: MobileAppStateHolder,
) {
    SettingsGroupCard(
        title = "离线缓存与 5G 流量策略",
        trailing = {
            MobileSpecPill(
                text = uiState.mobileSettings.cellularQuality.label,
                textColor = MobileTokens.AccentGold,
                borderColor = Color(0x73F5C542),
            )
        },
    ) {
        SettingsActionRow(
            icon = MobileIcon.DOWNLOAD,
            iconTint = MobileTokens.Success,
            title = "离线缓存管理",
            subtitle = "${uiState.activeProfile.name} 已缓存 $offlineCount 项 · 支持断点续传与无网直读",
            onClick = { stateHolder.openSheet(MobileSheet.OFFLINE_MANAGER) },
            testTagName = "row_offline_manager",
        )
        SettingsSwitchRow(
            title = "仅 Wi-Fi 缓存离线内容",
            subtitle = "切至 5G / 4G 移动数据时自动暂停或拦截离线下载任务",
            checked = uiState.mobileSettings.wifiOnlyDownload,
            onCheckedChange = stateHolder::requestToggleWifiOnlyDownload,
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(MobileTokens.HairlineSubtle),
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "5G 蜂窝流媒体画质保护",
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = MobileTokens.TextSecondary,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            CellularQualityTier.entries.forEach { tier ->
                val selected = uiState.mobileSettings.cellularQuality == tier
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 52.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (selected) Color(0x1AF5C542) else MobileTokens.SurfaceElevated)
                        .border(
                            1.dp,
                            if (selected) Color(0x88F5C542) else MobileTokens.HairlineSubtle,
                            RoundedCornerShape(12.dp),
                        )
                        .clickable { stateHolder.updateCellularQuality(tier) }
                        .semantics {
                            role = Role.RadioButton
                            this.selected = selected
                        }
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(tier.label, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = MobileTokens.TextPrimary)
                        Text(tier.description, fontSize = 11.5.sp, color = MobileTokens.TextMuted)
                    }
                    if (selected) {
                        Box(
                            modifier = Modifier
                                .size(22.dp)
                                .clip(CircleShape)
                                .background(MobileTokens.AccentGold),
                            contentAlignment = Alignment.Center,
                        ) {
                            MobileVectorIcon(MobileIcon.CHECK, MobileTokens.CtaText, size = 13.dp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsPlaybackCard(
    uiState: MobileUiState,
    stateHolder: MobileAppStateHolder,
) {
    val readonlyKids = uiState.kidsBorrowingPersonalServer
    SettingsGroupCard(title = "播放与字幕") {
        SettingsSwitchRow(
            title = "特效字幕原生渲染",
            subtitle = if (readonlyKids) "儿童只读模式下已锁定，退出儿童模式后修改" else "保留动画与蓝光片源的内封字体与 ASS 特效排版",
            checked = uiState.corePrefs.enableAssLibass,
            enabled = !readonlyKids,
            onCheckedChange = { enabled ->
                stateHolder.updateCorePreferences { it.copy(enableAssLibass = enabled) }
            },
        )
        SettingsSwitchRow(
            title = "自动跳过片头",
            subtitle = if (readonlyKids) "儿童只读模式下已锁定，退出儿童模式后修改" else "进入片头章节自动跳过，5 秒内可一键撤销",
            checked = uiState.corePrefs.autoSkipIntro,
            enabled = !readonlyKids,
            onCheckedChange = { enabled ->
                stateHolder.updateCorePreferences { it.copy(autoSkipIntro = enabled) }
            },
        )
        SettingsSwitchRow(
            title = "剧集自动连播下一集",
            subtitle = if (readonlyKids) "儿童只读模式下已锁定，退出儿童模式后修改" else "当前分集播完后自动续播下一集，支持跨季连播",
            checked = uiState.corePrefs.autoPlayNextEpisode,
            enabled = !readonlyKids,
            onCheckedChange = { enabled ->
                stateHolder.updateCorePreferences { it.copy(autoPlayNextEpisode = enabled) }
            },
        )
        SettingsSwitchRow(
            title = "返回桌面自动进入画中画",
            subtitle = "播放视频时切回桌面自动缩为悬浮小窗",
            checked = uiState.mobileSettings.autoPipOnBackground,
            onCheckedChange = stateHolder::updateAutoPip,
        )
        SettingsSwitchRow(
            title = "优先匹配简体中文 / 双语字幕",
            subtitle = "起播时优先自动选中中文字幕轨道",
            checked = uiState.mobileSettings.preferChineseSubtitle,
            onCheckedChange = stateHolder::updatePreferChineseSub,
        )
        SettingsSwitchRow(
            title = "第三方线路凭据保护",
            subtitle = if (readonlyKids) "儿童只读模式下已锁定，退出儿童模式后修改" else "视频地址跳转第三方网盘或线路时自动隐藏账号信息",
            checked = uiState.corePrefs.enableLocalMediaRelay,
            enabled = !readonlyKids,
            onCheckedChange = { enabled ->
                stateHolder.updateCorePreferences { it.copy(enableLocalMediaRelay = enabled) }
            },
        )
        SettingsSwitchRow(
            title = "儿童模式空间隔离",
            subtitle = "片库、进度、收藏与离线缓存独立隔离，退出需家长验证",
            checked = uiState.kidsModeActive,
            onCheckedChange = { enableKids ->
                if (!enableKids && uiState.kidsModeActive) {
                    stateHolder.requestProtectedAction(ParentalGateAction.EXIT_KIDS_MODE)
                } else {
                    stateHolder.switchKidsMode(enableKids)
                }
            },
        )
        SettingsActionRow(
            icon = MobileIcon.SHIELD,
            iconTint = MobileTokens.AccentGold,
            title = "儿童片库授权与家长 PIN 锁",
            subtitle = buildString {
                val allowedCount = uiState.mobileSettings.kidsAllowedLibraryIds.size
                append(if (allowedCount > 0) "已授权 $allowedCount 个儿童片库" else "勾选主服动画/儿童片库")
                append(" · ")
                append(if (uiState.mobileSettings.hasParentalPin) "已设 4 位 PIN" else "当前使用算术锁")
            },
            onClick = {
                if (uiState.kidsModeActive || uiState.mobileSettings.hasParentalPin) {
                    stateHolder.requestProtectedAction(ParentalGateAction.MANAGE_PARENTAL_PIN)
                } else {
                    stateHolder.openKidsLibraryAuthSheet()
                }
            },
            testTagName = "row_kids_library_auth",
        )
    }
}

@Composable
private fun SettingsUpdateCard(
    uiState: MobileUiState,
    stateHolder: MobileAppStateHolder,
) {
    val readonlyKids = uiState.kidsBorrowingPersonalServer
    SettingsGroupCard(title = "应用更新与关于") {
        SettingsSwitchRow(
            title = "启动时自动检查更新",
            subtitle = if (readonlyKids) "儿童只读模式下已锁定，退出儿童模式后修改" else "优先使用高速镜像通道，异常自动回退官方直连下载",
            checked = uiState.corePrefs.autoCheckUpdate,
            enabled = !readonlyKids,
            onCheckedChange = { enabled ->
                stateHolder.updateCorePreferences { it.copy(autoCheckUpdate = enabled) }
            },
        )
        SettingsActionRow(
            icon = MobileIcon.DOWNLOAD,
            iconTint = if (uiState.updateInfo?.hasUpdate == true) MobileTokens.AccentGold else MobileTokens.TextPrimary,
            title = "当前版本 v${stateHolder.appVersion}",
            subtitle = if (uiState.updateInfo?.hasUpdate == true) {
                "发现新版本 ${uiState.updateInfo.latestVersion} · 点击校验并升级"
            } else {
                "Frama 帧影 · 私人影院播放器"
            },
            onClick = { stateHolder.openSheet(MobileSheet.OTA_UPDATE) },
            testTagName = "row_ota_update",
        )
        SettingsActionRow(
            icon = MobileIcon.FILE_TEXT,
            title = "开源许可与第三方声明",
            subtitle = "MPL-2.0 源码协议与 Media3 / FFmpeg / libass / ZXing 许可声明",
            onClick = { stateHolder.openSheet(MobileSheet.LICENSES) },
        )
        val diagSummary = uiState.playbackDiagnosticsSummary
        val diagCount = diagSummary?.totalSamples ?: 0
        SettingsActionRow(
            icon = MobileIcon.INFO,
            title = "播放故障诊断样本",
            subtitle = when {
                readonlyKids -> "儿童只读模式下已锁定（已记录 $diagCount 条脱敏样本）"
                diagCount > 0 -> "本地已收集 $diagCount 条脱敏异常样本（不含片名与凭据），点按清空"
                else -> "当前暂无播放异常样本（仅本地脱敏记录解码/网络错误码）"
            },
            onClick = { stateHolder.clearPlaybackDiagnosticsSamples() },
            enabled = !readonlyKids && diagCount > 0,
        )
    }
}

// ======================== Modal Sheet Host & Content ========================

@Composable
fun MobileSheetHost(
    uiState: MobileUiState,
    offlineRecords: List<OfflineDownloadRecord>,
    updateInstallState: UpdateInstallState,
    stateHolder: MobileAppStateHolder,
    lanDiscovery: LanServerDiscoveryManager,
) {
    val sheet = uiState.activeSheet ?: return
    if (sheet in setOf(
            MobileSheet.PLAYER_EPISODES,
            MobileSheet.PLAYER_TRACKS,
            MobileSheet.PLAYER_SPEED_SLEEP,
            MobileSheet.PLAYER_DIAGNOSTICS,
            MobileSheet.PLAYER_OFFLINE,
        )
    ) {
        return
    }

    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val title = when (sheet) {
        MobileSheet.SERVER_SWITCHER -> "媒体服务器与空间"
        MobileSheet.ADD_SERVER -> "添加媒体服务器"
        MobileSheet.OFFLINE_MANAGER -> "离线缓存 · ${uiState.activeProfile.name}"
        MobileSheet.PUSH_TO_TV -> "扫码推送配置给电视"
        MobileSheet.CONFIG_TRANSFER -> "加密配置包迁移"
        MobileSheet.OTA_UPDATE -> "应用更新"
        MobileSheet.LICENSES -> "开源许可与第三方声明"
        MobileSheet.KIDS_LIBRARY_AUTH -> "儿童片库授权与家长锁"
        else -> ""
    }

    val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .imePadding(),
        contentAlignment = Alignment.BottomCenter,
    ) {
        // Account for top status bar + sheet drag handle/header/footer so non-player landscape
        // phone sheets NEVER push into the status bar or get clipped at top edge.
        val sheetMaxContentHeight = (maxHeight - statusTop - navBottom - 104.dp).coerceIn(148.dp, 640.dp)
        // Sibling scrim layer dismisses the sheet when tapped outside without merging sheet semantics.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xC8000000))
                .clickable(
                    onClickLabel = "关闭底部面板",
                    onClick = stateHolder::closeSheet,
                ),
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = statusTop + 12.dp)
                .displayCutoutPadding()
                .widthIn(max = 540.dp)
                .semantics { paneTitle = title }
                .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                .background(Color(0xFA111218))
                .border(1.dp, MobileTokens.Hairline, RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            awaitPointerEvent().changes.forEach { it.consume() }
                        }
                    }
                }
                .padding(bottom = navBottom + 14.dp),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp, bottom = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .width(38.dp)
                        .height(4.dp)
                        .clip(RoundedCornerShape(99.dp))
                        .background(Color(0x47FFFFFF)),
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 18.dp, end = 8.dp, top = 4.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = title,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = MobileTokens.TextPrimary,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(role = Role.Button, onClick = stateHolder::closeSheet)
                        .semantics { contentDescription = "关闭弹窗" },
                    contentAlignment = Alignment.Center,
                ) {
                    MobileVectorIcon(MobileIcon.CLOSE, MobileTokens.TextSecondary, size = 18.dp)
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(MobileTokens.HairlineSubtle),
            )

            if (sheet == MobileSheet.PUSH_TO_TV) {
                PushToTvSheetLayout(
                    uiState = uiState,
                    stateHolder = stateHolder,
                    maxContentHeight = sheetMaxContentHeight,
                )
            } else {
                val scrollState = rememberScrollState()
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = sheetMaxContentHeight),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(scrollState)
                            .padding(horizontal = 18.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        when (sheet) {
                            MobileSheet.SERVER_SWITCHER -> ServerSwitcherSheetContent(uiState, stateHolder)
                            MobileSheet.ADD_SERVER -> AddServerSheetContent(stateHolder, lanDiscovery)
                            MobileSheet.OFFLINE_MANAGER -> OfflineManagerSheetContent(uiState, offlineRecords, stateHolder)
                            MobileSheet.CONFIG_TRANSFER -> ConfigTransferSheetContent(stateHolder)
                            MobileSheet.OTA_UPDATE -> OtaUpdateSheetContent(uiState, updateInstallState, stateHolder)
                            MobileSheet.LICENSES -> LicensesSheetContent()
                            MobileSheet.KIDS_LIBRARY_AUTH -> KidsLibraryAuthSheetContent(uiState, stateHolder)
                            else -> Unit
                        }
                    }
                    if (scrollState.canScrollForward) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .height(32.dp)
                                .background(
                                    Brush.verticalGradient(
                                        listOf(Color.Transparent, Color(0xF5111218)),
                                    ),
                                ),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ServerSwitcherSheetContent(
    uiState: MobileUiState,
    stateHolder: MobileAppStateHolder,
) {
    var pendingDeleteServerId by remember { mutableStateOf<String?>(null) }

    Text(
        text = "浏览空间与家长保护",
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        color = MobileTokens.TextSecondary,
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SpaceCardOption(
            title = "个人空间",
            badge = "主力空间",
            selected = !uiState.kidsModeActive,
            onClick = {
                if (uiState.kidsModeActive) {
                    stateHolder.requestProtectedAction(ParentalGateAction.EXIT_KIDS_MODE)
                }
            },
            modifier = Modifier.weight(1f),
        )
        SpaceCardOption(
            title = "儿童模式",
            badge = "家长保护",
            selected = uiState.kidsModeActive,
            onClick = { if (!uiState.kidsModeActive) stateHolder.switchKidsMode(true) },
            modifier = Modifier.weight(1f),
        )
    }

    if (uiState.kidsBorrowingPersonalServer) {
        FeedbackBanner(
            true to "当前处于儿童只读借用模式，已锁定服务器新增、切换与删除操作；如需调整媒体服务器，请先退出儿童模式。",
        )
    } else {
        MobilePrimaryCtaButton(
            text = "添加媒体服务器",
            icon = MobileIcon.PLUS,
            onClick = { stateHolder.openSheet(MobileSheet.ADD_SERVER) },
            modifier = Modifier.fillMaxWidth(),
        )
    }

    val visibleServers = if (uiState.kidsBorrowingPersonalServer) {
        listOfNotNull(uiState.activeServer)
    } else {
        uiState.servers
    }

    Text(
        text = if (uiState.kidsBorrowingPersonalServer) {
            "当前借用服务器（只读锁定）"
        } else {
            "已保存服务器（${visibleServers.size} 台）"
        },
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        color = MobileTokens.TextSecondary,
    )

    visibleServers.forEach { srv ->
        val selected = srv.id == uiState.activeServer?.id
        val dotColor = mobileServerAccent(srv.serverKind)
        val confirmingDelete = !uiState.kidsBorrowingPersonalServer && pendingDeleteServerId == srv.id
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = 56.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (selected) Color(0x1AF5C542) else MobileTokens.SurfaceElevated)
                        .border(
                            1.dp,
                            if (selected) Color(0x8CF5C542) else MobileTokens.HairlineSubtle,
                            RoundedCornerShape(14.dp),
                        )
                        .then(
                            if (uiState.kidsBorrowingPersonalServer) {
                                Modifier
                            } else {
                                Modifier
                                    .clickable(role = Role.RadioButton) { stateHolder.switchServer(srv.id) }
                                    .semantics { this.selected = selected }
                            },
                        )
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(dotColor),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = srv.name,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MobileTokens.TextPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            MobileSpecPill(
                                text = srv.serverKind.shortBadge,
                                textColor = dotColor,
                                borderColor = dotColor.copy(alpha = 0.45f),
                            )
                        }
                        Text(
                            text = "${srv.username} · ${srv.baseUrl}",
                            fontSize = 11.5.sp,
                            color = MobileTokens.TextMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (selected) {
                        Box(
                            modifier = Modifier
                                .size(22.dp)
                                .clip(CircleShape)
                                .background(MobileTokens.AccentGold),
                            contentAlignment = Alignment.Center,
                        ) {
                            MobileVectorIcon(MobileIcon.CHECK, MobileTokens.CtaText, size = 13.dp)
                        }
                    }
                }
                if (!uiState.kidsBorrowingPersonalServer) {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0x1EFF6B6B))
                            .border(1.dp, Color(0x55FF6B6B), RoundedCornerShape(12.dp))
                            .clickable(role = Role.Button) { pendingDeleteServerId = if (confirmingDelete) null else srv.id }
                            .semantics { contentDescription = "删除服务器 ${srv.name}" },
                        contentAlignment = Alignment.Center,
                    ) {
                        MobileVectorIcon(MobileIcon.TRASH, MobileTokens.Error, size = 18.dp)
                    }
                }
            }

            if (confirmingDelete) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0x26FF6B6B))
                        .border(1.dp, Color(0x66FF6B6B), RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "确认移除「${srv.name}」？（已下载的离线文件将保留）",
                        fontSize = 12.sp,
                        color = Color(0xFFFFC2C2),
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    MobileTonalButton(
                        text = "取消",
                        onClick = { pendingDeleteServerId = null },
                    )
                    Spacer(Modifier.width(6.dp))
                    MobileTonalButton(
                        text = "确认移除",
                        activeColor = MobileTokens.Error,
                        activeBg = Color(0x33FF6B6B),
                        activeBorder = Color(0x99FF6B6B),
                        onClick = {
                            pendingDeleteServerId = null
                            stateHolder.removeServer(srv.id)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun SpaceCardOption(
    title: String,
    badge: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .defaultMinSize(minHeight = 60.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) Color(0x1AF5C542) else MobileTokens.SurfaceElevated)
            .border(
                1.dp,
                if (selected) Color(0x8CF5C542) else MobileTokens.HairlineSubtle,
                RoundedCornerShape(14.dp),
            )
            .clickable(onClick = onClick)
            .semantics {
                role = Role.RadioButton
                this.selected = selected
            }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = MobileTokens.TextPrimary)
            Text(badge, fontSize = 11.5.sp, color = MobileTokens.TextMuted)
        }
        if (selected) {
            MobileVectorIcon(MobileIcon.CHECK, MobileTokens.AccentGold, size = 18.dp)
        }
    }
}

@Composable
private fun AddServerSheetContent(
    stateHolder: MobileAppStateHolder,
    lanDiscovery: LanServerDiscoveryManager,
) {
    val context = LocalContext.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val discovered by lanDiscovery.servers.collectAsState()
    val scanning by lanDiscovery.isScanning.collectAsState()
    val uiState by stateHolder.uiState.collectAsState()

    var selectedKind by remember { mutableStateOf(ServerKind.EMBY) }
    var displayName by remember { mutableStateOf("") }
    var serverUrl by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var plexPinCode by remember { mutableStateOf<String?>(null) }
    var plexDiscoveredToken by remember { mutableStateOf<String?>(null) }
    var plexDiscoveredServers by remember { mutableStateOf<List<PlexDiscoveredServer>>(emptyList()) }
    var showManualPlexForm by remember { mutableStateOf(false) }
    var activeImportDraft by remember { mutableStateOf<ImportedServerHint?>(null) }

    LaunchedEffect(Unit) {
        stateHolder.consumePendingAddServerDraft()?.let { draft ->
            activeImportDraft = draft
            selectedKind = draft.serverKind
            displayName = draft.name
            serverUrl = draft.baseUrl
            username = draft.username
            if (draft.serverKind == ServerKind.PLEX) {
                showManualPlexForm = true
            }
            val extraCount = MobileAppStateHolder.extractSecondaryImportEndpointUrls(
                primaryUrl = draft.baseUrl,
                candidateUrls = draft.endpointUrls,
            ).size
            val routeSuffix = if (extraCount > 0) "（登录成功后自动同步 $extraCount 条备用线路）" else ""
            feedback = true to "已从加密配置包带入「${draft.name}」$routeSuffix，请输入密码或令牌完成登录"
        }
        lanDiscovery.startScan()
    }
    DisposableEffect(Unit) {
        onDispose {
            lanDiscovery.stopScan()
            stateHolder.stopPollingPlexOAuth()
        }
    }

    // LAN NSD / UDP discovery header + Smart clipboard parse button
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (scanning) {
                androidx.compose.material3.CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 1.8.dp,
                    color = MobileTokens.AccentGold,
                    trackColor = Color(0x38F5C542),
                )
            }
            Text(
                text = if (scanning) "局域网扫描 NAS 中…" else "局域网自动发现 NAS",
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = MobileTokens.TextSecondary,
            )
            if (!scanning) {
                Box(
                    modifier = Modifier
                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                        .clickable(role = Role.Button) { lanDiscovery.startScan() },
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Text("重扫", fontSize = 12.sp, color = MobileTokens.AccentGold)
                }
            }
        }
        Row(
            modifier = Modifier
                .defaultMinSize(minHeight = MobileTokens.MinTouchTarget)
                .clickable(role = Role.Button) {
                    val clip = MobileNetworkHelper.readClipboardText(context)
                    if (clip?.trim()?.startsWith("FRAMA-CFG-V1:", ignoreCase = true) == true) {
                        stateHolder.openConfigTransferWithPayload(clip)
                        return@clickable
                    }
                    val parsed = parseClipboardServerText(clip)
                    if (parsed != null) {
                        if (activeImportDraft != null &&
                            (parsed.serverKind != activeImportDraft?.serverKind ||
                                !parsed.serverUrl.trimEnd('/').equals(activeImportDraft?.baseUrl?.trimEnd('/'), ignoreCase = true))
                        ) {
                            activeImportDraft = null
                        }
                        selectedKind = parsed.serverKind
                        serverUrl = parsed.serverUrl
                        parsed.username?.let { username = it }
                        parsed.password?.let { password = it }
                        if (displayName.isBlank()) {
                            displayName = parsed.displayNameHint.orEmpty()
                        }
                        if (parsed.serverKind == ServerKind.PLEX) {
                            showManualPlexForm = true
                        }
                        feedback = true to "已从剪贴板识别 ${parsed.serverKind.displayLabel} 服务器地址"
                    } else {
                        feedback = false to "未在剪贴板中识别到有效的 http/https 媒体服务器地址"
                    }
                }
                .testTag("btn_clipboard_parse")
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            MobileVectorIcon(MobileIcon.CLIPBOARD, MobileTokens.AccentGold, size = 15.dp)
            Text("剪贴板粘贴", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = MobileTokens.AccentGold)
        }
    }

    // One-tap shortcut for encrypted config migration directly from first-run Add Server sheet
    if (!uiState.kidsModeActive) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = MobileTokens.MinTouchTarget)
                .clip(RoundedCornerShape(12.dp))
                .background(MobileTokens.SurfaceElevated)
                .border(1.dp, MobileTokens.HairlineSubtle, RoundedCornerShape(12.dp))
                .clickable(role = Role.Button) { stateHolder.openSheet(MobileSheet.CONFIG_TRANSFER) }
                .testTag("btn_add_server_import_config")
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f),
            ) {
                MobileVectorIcon(MobileIcon.SHARE, MobileTokens.AccentGold, size = 15.dp)
                Text(
                    text = if (uiState.importedPendingServers.isNotEmpty()) {
                        "继续导入加密配置包（尚有 ${uiState.importedPendingServers.size} 台待登录）"
                    } else {
                        "从旧机或电视导入加密配置包"
                    },
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = MobileTokens.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            MobileVectorIcon(MobileIcon.CHEVRON_RIGHT, MobileTokens.TextMuted, size = 15.dp)
        }
    }

    if (discovered.isNotEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            discovered.forEach { lan ->
                val accent = mobileServerAccent(lan.serverKind)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 52.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MobileTokens.SurfaceElevated)
                        .border(1.dp, MobileTokens.HairlineSubtle, RoundedCornerShape(12.dp))
                        .clickable(role = Role.Button) {
                            if (activeImportDraft != null &&
                                (lan.serverKind != activeImportDraft?.serverKind ||
                                    !lan.url.trimEnd('/').equals(activeImportDraft?.baseUrl?.trimEnd('/'), ignoreCase = true))
                            ) {
                                activeImportDraft = null
                            }
                            selectedKind = lan.serverKind
                            serverUrl = lan.url
                            if (displayName.isBlank()) displayName = lan.name
                            if (lan.serverKind == ServerKind.PLEX) {
                                showManualPlexForm = true
                            }
                            feedback = true to "已填入局域网发现地址（${lan.discoverySource}）"
                        }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Box(modifier = Modifier.size(9.dp).clip(CircleShape).background(accent))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(lan.name, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = MobileTokens.TextPrimary, maxLines = 1)
                            Text(lan.url, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = MobileTokens.TextMuted, maxLines = 1)
                        }
                    }
                    MobileSpecPill(text = lan.discoverySource, textColor = MobileTokens.Success)
                }
            }
        }
    } else if (!scanning) {
        Text(
            text = "未发现局域网广播服务器，可直接填写下方地址或使用剪贴板粘贴。",
            fontSize = 11.5.sp,
            color = MobileTokens.TextMuted,
        )
    }

    // 4-server protocol selector (>= 48dp touch height)
    Text("选择媒体协议", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = MobileTokens.TextSecondary)
    ProtocolKindSelector(
        selectedKind = selectedKind,
        onSelect = { nextKind ->
            if (selectedKind == ServerKind.PLEX && nextKind != ServerKind.PLEX) {
                stateHolder.stopPollingPlexOAuth()
                plexPinCode = null
                plexDiscoveredToken = null
                plexDiscoveredServers = emptyList()
            }
            if (activeImportDraft != null && activeImportDraft?.serverKind != nextKind) {
                activeImportDraft = null
            }
            selectedKind = nextKind
            feedback = null
        },
    )

    if (selectedKind == ServerKind.PLEX) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(MobileTokens.SurfaceElevated)
                .border(1.dp, MobileTokens.Hairline, RoundedCornerShape(16.dp))
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("系统浏览器一键授权", fontSize = 14.5.sp, fontWeight = FontWeight.Bold, color = MobileTokens.TextPrimary)
                MobileSpecPill(text = "安全授权", textColor = MobileTokens.AccentGold)
            }
            Text(
                text = "拉起系统浏览器登录 Plex 账号，授权完成后自动发现名下服务器并支持自由选服。",
                fontSize = 12.5.sp,
                color = MobileTokens.TextSecondary,
            )
            plexPinCode?.let { code ->
                Text(
                    text = "等待浏览器完成授权（验证码：$code）…",
                    fontSize = 12.5.sp,
                    fontFamily = FontFamily.Monospace,
                    color = MobileTokens.AccentGold,
                )
            }
            if (plexDiscoveredServers.isNotEmpty() && plexDiscoveredToken != null) {
                Text(
                    text = "发现 ${plexDiscoveredServers.size} 台 Plex 服务器，请选择要接入的服务器：",
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MobileTokens.TextPrimary,
                )
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    plexDiscoveredServers.forEach { ps ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 52.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(MobileTokens.Surface)
                                .border(1.dp, MobileTokens.HairlineSubtle, RoundedCornerShape(12.dp))
                                .clickable(enabled = !busy, role = Role.Button) {
                                    val tok = plexDiscoveredToken ?: return@clickable
                                    busy = true
                                    feedback = null
                                    stateHolder.connectDiscoveredPlexServer(
                                        token = tok,
                                        server = ps,
                                        onConnected = { srv ->
                                            busy = false
                                            plexDiscoveredServers = emptyList()
                                            plexDiscoveredToken = null
                                            stateHolder.showToast("已接入 Plex：${srv.name}")
                                        },
                                        onError = { msg ->
                                            busy = false
                                            feedback = false to msg
                                        },
                                        extraEndpointUrls = activeImportDraft?.endpointUrls.orEmpty(),
                                        matchedImportHint = activeImportDraft,
                                    )
                                }
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(ps.name, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = MobileTokens.TextPrimary, maxLines = 1)
                                Text(ps.preferredUri, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = MobileTokens.TextMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Spacer(Modifier.width(8.dp))
                            MobileSpecPill(
                                text = if (ps.isLocal) "局域网" else "公网远程",
                                textColor = if (ps.isLocal) MobileTokens.Success else MobileTokens.AccentGold,
                            )
                        }
                    }
                }
            }
            if (!showManualPlexForm && serverUrl.isBlank()) {
                FeedbackBanner(feedback)
            }
            MobilePrimaryCtaButton(
                text = if (busy) "正在启动 Plex 授权…" else "通过浏览器授权接入 Plex",
                icon = MobileIcon.EXTERNAL_LINK,
                enabled = !busy,
                onClick = {
                    busy = true
                    feedback = null
                    plexDiscoveredServers = emptyList()
                    plexDiscoveredToken = null
                    stateHolder.launchAction {
                        stateHolder.startPlexOAuth().onSuccess { pin ->
                            busy = false
                            plexPinCode = pin.code
                            MobileNetworkHelper.openCustomTab(context, pin.authUrl)
                            feedback = true to "已打开系统浏览器，请在页面中确认授权"
                            stateHolder.startPollingPlexOAuth(
                                pinId = pin.pinId,
                                onConnected = { srv ->
                                    plexPinCode = null
                                    stateHolder.showToast("已接入 Plex：${srv.name}")
                                },
                                onMultipleServersDiscovered = { tok, list ->
                                    plexPinCode = null
                                    plexDiscoveredToken = tok
                                    plexDiscoveredServers = list
                                    feedback = true to "授权成功，请在上方选择要接入的 Plex 服务器"
                                },
                                onError = { msg ->
                                    plexPinCode = null
                                    feedback = false to msg
                                },
                                extraEndpointUrls = activeImportDraft?.endpointUrls.orEmpty(),
                                matchedImportHint = activeImportDraft,
                            )
                        }.onFailure { err ->
                            busy = false
                            feedback = false to redactSensitiveText(err.message ?: "启动 Plex 授权失败")
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            MobileTonalButton(
                text = if (showManualPlexForm) "收起手动地址与令牌连接" else "或手动填写服务器地址与访问令牌",
                onClick = { showManualPlexForm = !showManualPlexForm },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (showManualPlexForm || serverUrl.isNotBlank()) {
            MobileTextField(
                value = displayName,
                onValueChange = { displayName = it },
                label = "服务器备注（选填）",
                placeholder = "例如：客厅 Plex 主服",
            )
            MobileTextField(
                value = serverUrl,
                onValueChange = { serverUrl = it },
                label = "Plex 服务器地址",
                placeholder = ServerKind.PLEX.urlHint,
                keyboardType = KeyboardType.Uri,
                testTagName = "input_plex_url",
            )
            MobileTextField(
                value = password,
                onValueChange = { password = it },
                label = "Plex 访问令牌",
                placeholder = "请输入 Plex 访问令牌",
                isPassword = !showPassword,
                imeAction = ImeAction.Done,
                onImeAction = {
                    focusManager.clearFocus()
                    keyboardController?.hide()
                },
                trailing = {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clickable(role = Role.Button) { showPassword = !showPassword }
                            .semantics { contentDescription = if (showPassword) "隐藏令牌" else "显示令牌" },
                        contentAlignment = Alignment.Center,
                    ) {
                        MobileVectorIcon(
                            if (showPassword) MobileIcon.EYE_OFF else MobileIcon.EYE,
                            MobileTokens.TextSecondary,
                            size = 18.dp,
                        )
                    }
                },
                testTagName = "input_plex_token",
            )
            FeedbackBanner(feedback)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                MobileTonalButton(
                    text = "测试连接",
                    enabled = !busy && serverUrl.isNotBlank(),
                    onClick = {
                        busy = true
                        feedback = null
                        stateHolder.launchAction {
                            stateHolder.verifyServer(serverUrl.trim(), ServerKind.PLEX).onSuccess { info ->
                                busy = false
                                if (displayName.isBlank()) displayName = info.serverName
                                feedback = true to "连接成功：${info.serverName}（v${info.version}）"
                            }.onFailure { err ->
                                busy = false
                                feedback = false to redactSensitiveText(err.message ?: "连接失败，请检查地址与网络")
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
                MobilePrimaryCtaButton(
                    text = if (busy) "连接中…" else "保存并连接",
                    enabled = !busy && serverUrl.isNotBlank() && password.isNotBlank(),
                    onClick = {
                        busy = true
                        feedback = null
                        stateHolder.launchAction {
                            stateHolder.addAndLoginServer(
                                request = ServerLoginRequest(
                                    serverKind = ServerKind.PLEX,
                                    serverUrl = serverUrl.trim(),
                                    username = "Plex",
                                    password = password.trim(),
                                    displayName = displayName.trim().takeIf { it.isNotEmpty() },
                                    proxyUrl = null,
                                ),
                                extraEndpointUrls = activeImportDraft?.endpointUrls.orEmpty(),
                                matchedImportHint = activeImportDraft,
                            ).onSuccess { srv ->
                                busy = false
                                stateHolder.showToast("已接入 Plex：${srv.name}")
                            }.onFailure { err ->
                                busy = false
                                feedback = false to redactSensitiveText(err.message ?: "连接 Plex 失败，请检查地址与访问令牌")
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    } else {
        MobileTextField(
            value = displayName,
            onValueChange = { displayName = it },
            label = "服务器备注（选填）",
            placeholder = "例如：家庭影院主服",
            testTagName = "input_server_name",
        )
        MobileTextField(
            value = serverUrl,
            onValueChange = { serverUrl = it },
            label = "服务器地址",
            placeholder = selectedKind.urlHint,
            keyboardType = KeyboardType.Uri,
            testTagName = "input_server_url",
        )
        MobileTextField(
            value = username,
            onValueChange = { username = it },
            label = "用户名",
            placeholder = "请输入媒体服务器账号",
            testTagName = "input_server_user",
        )
        MobileTextField(
            value = password,
            onValueChange = { password = it },
            label = "密码",
            placeholder = "无密码账号可留空",
            isPassword = !showPassword,
            imeAction = ImeAction.Done,
            onImeAction = {
                focusManager.clearFocus()
                keyboardController?.hide()
            },
            trailing = {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clickable(role = Role.Button) { showPassword = !showPassword }
                        .semantics { contentDescription = if (showPassword) "隐藏密码" else "显示密码" },
                    contentAlignment = Alignment.Center,
                ) {
                    MobileVectorIcon(
                        if (showPassword) MobileIcon.EYE_OFF else MobileIcon.EYE,
                        MobileTokens.TextSecondary,
                        size = 18.dp,
                    )
                }
            },
            testTagName = "input_server_pass",
        )

        FeedbackBanner(feedback)

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            MobileTonalButton(
                text = "测试连接",
                enabled = !busy && serverUrl.isNotBlank(),
                onClick = {
                    busy = true
                    feedback = null
                    stateHolder.launchAction {
                        stateHolder.verifyServer(serverUrl.trim(), selectedKind).onSuccess { info ->
                            busy = false
                            if (displayName.isBlank()) displayName = info.serverName
                            feedback = true to "连接成功：${info.serverName}（v${info.version}）"
                        }.onFailure { err ->
                            busy = false
                            feedback = false to redactSensitiveText(err.message ?: "连接失败，请检查地址与网络")
                        }
                    }
                },
                modifier = Modifier
                    .weight(1f)
                    .testTag("btn_test_server"),
            )
            MobilePrimaryCtaButton(
                text = if (busy) "连接中…" else "保存并连接",
                enabled = !busy && serverUrl.isNotBlank() && username.isNotBlank(),
                onClick = {
                    busy = true
                    feedback = null
                    stateHolder.launchAction {
                        stateHolder.addAndLoginServer(
                            request = ServerLoginRequest(
                                serverKind = selectedKind,
                                serverUrl = serverUrl.trim(),
                                username = username.trim(),
                                password = password,
                                displayName = displayName.trim().takeIf { it.isNotEmpty() },
                                proxyUrl = null,
                            ),
                            extraEndpointUrls = activeImportDraft?.endpointUrls.orEmpty(),
                            matchedImportHint = activeImportDraft,
                        ).onSuccess { srv ->
                            busy = false
                            stateHolder.showToast("已连接服务器：${srv.name}")
                        }.onFailure { err ->
                            busy = false
                            feedback = false to redactSensitiveText(err.message ?: "登录失败，请检查账号密码")
                        }
                    }
                },
                modifier = Modifier
                    .weight(1f)
                    .testTag("btn_save_server"),
            )
        }
    }
}

@Composable
private fun OfflineManagerSheetContent(
    uiState: MobileUiState,
    records: List<OfflineDownloadRecord>,
    stateHolder: MobileAppStateHolder,
) {
    val totalUsedBytes = remember(records) { records.sumOf { it.downloadedBytes.coerceAtLeast(0L) } }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = if (totalUsedBytes > 0L) {
                "共 ${records.size} 项 · 已占 ${formatByteSize(totalUsedBytes)}"
            } else {
                "共 ${records.size} 项离线缓存（空间已隔离）"
            },
            fontSize = 12.5.sp,
            color = MobileTokens.TextSecondary,
        )
        val wifiOnly = uiState.mobileSettings.wifiOnlyDownload
        Box(
            modifier = Modifier
                .defaultMinSize(minHeight = MobileTokens.MinTouchTarget)
                .clickable {
                    stateHolder.requestToggleWifiOnlyDownload(!wifiOnly)
                }
                .clearAndSetSemantics {
                    role = Role.Switch
                    stateDescription = if (wifiOnly) "已开启" else "已关闭"
                    contentDescription = if (wifiOnly) "仅 Wi-Fi 缓存" else "允许 5G 缓存"
                },
            contentAlignment = Alignment.CenterEnd,
        ) {
            MobileSpecPill(
                text = if (wifiOnly) "仅 Wi-Fi 缓存" else "允许 5G 缓存",
                textColor = if (wifiOnly) MobileTokens.Success else MobileTokens.AccentGold,
                borderColor = if (wifiOnly) Color(0x664ADE80) else Color(0x73F5C542),
            )
        }
    }

    if (records.isEmpty()) {
        MobileEmptyState(
            icon = MobileIcon.DOWNLOAD,
            title = "当前空间暂无离线缓存",
            description = "可在任意影片详情页或分集列表一键缓存，通勤与航班无网直读播放。",
        )
        return
    }

    val groupedRecords = remember(records) {
        records.sortedWith(
            compareBy<OfflineDownloadRecord> { it.title.lowercase(java.util.Locale.ROOT) }
                .thenBy { it.seasonNumber ?: Int.MAX_VALUE }
                .thenBy { it.episodeNumber ?: Int.MAX_VALUE }
                .thenByDescending { it.createdAtMs },
        )
    }

    groupedRecords.forEach { rec ->
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(MobileTokens.SurfaceElevated)
                .border(1.dp, MobileTokens.HairlineSubtle, RoundedCornerShape(14.dp))
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .width(64.dp)
                        .height(38.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(MobileTokens.Surface)
                        .border(1.dp, MobileTokens.HairlineSubtle, RoundedCornerShape(8.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (!rec.posterUrl.isNullOrBlank()) {
                        AsyncImage(
                            model = rec.posterUrl,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        MobileVectorIcon(MobileIcon.PLAY, MobileTokens.TextMuted, size = 14.dp)
                    }
                    if (rec.status == OfflineDownloadStatus.COMPLETED && rec.lastPositionMs > 5_000L && (rec.durationMs ?: 0L) > 0L) {
                        val watchProgress = (rec.lastPositionMs.toFloat() / rec.durationMs!!.toFloat()).coerceIn(0f, 1f)
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .fillMaxWidth()
                                .height(2.5.dp)
                                .background(Color(0x55000000)),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(watchProgress)
                                    .fillMaxHeight()
                                    .background(MobileTokens.AccentGold),
                            )
                        }
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(rec.title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = MobileTokens.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (!rec.subtitle.isNullOrBlank()) {
                        Text(rec.subtitle!!, fontSize = 12.sp, color = MobileTokens.TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                val badge = when (rec.status) {
                    OfflineDownloadStatus.COMPLETED -> "已完成"
                    OfflineDownloadStatus.DOWNLOADING -> "下载 ${(rec.progressFraction * 100).toInt()}%"
                    OfflineDownloadStatus.PAUSED -> "已暂停"
                    OfflineDownloadStatus.QUEUED -> "排队中"
                    OfflineDownloadStatus.FAILED -> "失败"
                }
                MobileSpecPill(
                    text = badge,
                    textColor = when (rec.status) {
                        OfflineDownloadStatus.COMPLETED -> MobileTokens.Success
                        OfflineDownloadStatus.FAILED -> MobileTokens.Error
                        else -> MobileTokens.AccentGold
                    },
                )
            }

            if (rec.status == OfflineDownloadStatus.DOWNLOADING || rec.status == OfflineDownloadStatus.PAUSED) {
                LinearProgressIndicator(
                    progress = { rec.progressFraction },
                    color = MobileTokens.AccentGold,
                    trackColor = Color(0x26FFFFFF),
                    modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(99.dp)),
                )
            }

            val sizeLine = buildString {
                append(formatByteSize(rec.downloadedBytes))
                rec.totalBytes?.let { append(" / ${formatByteSize(it)}") }
                if (rec.status == OfflineDownloadStatus.COMPLETED && rec.lastPositionMs > 5_000L) {
                    append(" · 已看 ${formatMobileTimeMs(rec.lastPositionMs)}")
                    rec.durationMs?.takeIf { it > 0L }?.let { append(" / ${formatMobileTimeMs(it)}") }
                }
                rec.errorMessage?.let { append(" · $it") }
            }
            Text(text = sizeLine, fontSize = 11.5.sp, color = MobileTokens.TextMuted)

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when (rec.status) {
                    OfflineDownloadStatus.COMPLETED -> {
                        MobilePrimaryCtaButton(
                            text = if (rec.lastPositionMs > 5_000L) "继续离线播放" else "离线播放",
                            icon = MobileIcon.PLAY,
                            onClick = { stateHolder.playOfflineRecord(rec) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    OfflineDownloadStatus.DOWNLOADING, OfflineDownloadStatus.QUEUED -> {
                        MobileTonalButton(
                            text = if (rec.status == OfflineDownloadStatus.QUEUED) "暂停排队" else "暂停",
                            icon = MobileIcon.PAUSE,
                            onClick = { stateHolder.offlineManager.pauseDownload(rec.key) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    else -> {
                        MobilePrimaryCtaButton(
                            text = "继续下载",
                            icon = MobileIcon.DOWNLOAD,
                            onClick = {
                                val blocked = stateHolder.offlineManager.startOrResumeDownload(
                                    profileId = rec.profileId,
                                    serverId = rec.serverId,
                                    itemId = rec.itemId,
                                    episodeId = rec.episodeId,
                                    mediaSourceId = rec.mediaSourceId,
                                    title = rec.title,
                                    subtitle = rec.subtitle,
                                    posterUrl = rec.posterUrl,
                                    durationMs = rec.durationMs,
                                    seasonNumber = rec.seasonNumber,
                                    episodeNumber = rec.episodeNumber,
                                    initialResumePositionMs = rec.lastPositionMs,
                                    preferredSourceName = rec.mediaSourceName,
                                    preferredSourceBadge = rec.videoBadge,
                                )
                                if (blocked != null) stateHolder.showToast(blocked, isError = true)
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                MobileTonalButton(
                    text = "删除",
                    icon = MobileIcon.TRASH,
                    activeColor = MobileTokens.Error,
                    activeBg = Color(0x1CFF6B6B),
                    activeBorder = Color(0x55FF6B6B),
                    onClick = { stateHolder.requestDeleteOfflineRecord(rec.key) },
                )
            }
        }
    }
}

@Composable
private fun PushToTvSheetLayout(
    uiState: MobileUiState,
    stateHolder: MobileAppStateHolder,
    maxContentHeight: androidx.compose.ui.unit.Dp,
) {
    val active = uiState.activeServer
    var selectedSourceServerId by remember(active?.id) { mutableStateOf(active?.id) }
    var tvPairUrl by remember { mutableStateOf("") }
    var serverKind by remember(active?.id) { mutableStateOf(active?.serverKind ?: ServerKind.EMBY) }
    var serverUrl by remember(active?.id) { mutableStateOf(active?.baseUrl.orEmpty()) }
    var username by remember(active?.id) { mutableStateOf(active?.username.orEmpty()) }
    var password by remember { mutableStateOf("") }
    var showPushPassword by remember { mutableStateOf(false) }
    var allowEmptyPassword by remember { mutableStateOf(false) }
    var displayName by remember(active?.id) { mutableStateOf(active?.name.orEmpty()) }
    var includeTvProxy by remember { mutableStateOf(false) }
    var tvProxyDraft by remember { mutableStateOf("") }
    var showAdvancedFields by remember(active?.id) { mutableStateOf(active == null) }
    var feedback by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var pushing by remember { mutableStateOf(false) }
    var showScanner by remember { mutableStateOf(true) }
    val scrollState = rememberScrollState()

    val isLoopbackServer = remember(serverUrl) {
        val low = serverUrl.trim().lowercase()
        "://127.0.0.1" in low || "://localhost" in low || "://[::1]" in low
    }
    val canReuseActivePlexToken = remember(serverKind, serverUrl, active) {
        serverKind == ServerKind.PLEX &&
            active != null &&
            active.serverKind == ServerKind.PLEX &&
            active.baseUrl.trim().trimEnd('/').equals(serverUrl.trim().trimEnd('/'), ignoreCase = true)
    }
    val needsPasswordBeforePush = !canReuseActivePlexToken &&
        password.isEmpty() &&
        !allowEmptyPassword

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = maxContentHeight),
    ) {
        if (feedback != null) {
            Box(modifier = Modifier.padding(horizontal = 18.dp, vertical = 6.dp)) {
                FeedbackBanner(feedback)
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(scrollState)
                    .padding(horizontal = 18.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // Compact selected server summary card at top (zero redundant form clutter on first screen)
                if (active != null) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(MobileTokens.SurfaceElevated)
                            .border(1.dp, MobileTokens.HairlineSubtle, RoundedCornerShape(14.dp))
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                Box(modifier = Modifier.size(9.dp).clip(CircleShape).background(mobileServerAccent(serverKind)))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "推送服务器：${displayName.ifBlank { serverKind.displayLabel }}",
                                        fontSize = 13.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MobileTokens.TextPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = "${serverKind.displayLabel} · $username · $serverUrl",
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = MobileTokens.TextMuted,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            Box(
                                modifier = Modifier
                                    .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                    .clickable(role = Role.Button) { showAdvancedFields = !showAdvancedFields },
                                contentAlignment = Alignment.CenterEnd,
                            ) {
                                Text(
                                    text = if (showAdvancedFields) "收起" else "编辑",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MobileTokens.AccentGold,
                                )
                            }
                        }
                        if (uiState.servers.size > 1) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                uiState.servers.forEach { srv ->
                                    val picked = srv.id == selectedSourceServerId
                                    Box(
                                        modifier = Modifier
                                            .defaultMinSize(
                                                minWidth = MobileTokens.MinTouchTarget,
                                                minHeight = MobileTokens.MinTouchTarget,
                                            )
                                            .clickable {
                                                selectedSourceServerId = srv.id
                                                serverKind = srv.serverKind
                                                serverUrl = srv.baseUrl
                                                username = srv.username
                                                displayName = srv.name
                                                password = ""
                                                allowEmptyPassword = false
                                            }
                                            .semantics {
                                                role = Role.RadioButton
                                                this.selected = picked
                                            },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        MobileSpecPill(
                                            text = srv.name,
                                            textColor = if (picked) MobileTokens.AccentGold else MobileTokens.TextSecondary,
                                            borderColor = if (picked) Color(0x88F5C542) else MobileTokens.HairlineSubtle,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (isLoopbackServer) {
                    FeedbackBanner(false to "当前地址仅限本机访问，客厅电视无法连接，请点上方「编辑」改填 NAS 局域网或外网地址")
                }

                if (showScanner) {
                    TvQrScannerView(
                        onQrScanned = { scanned ->
                            val clean = scanned.trim()
                            if (isValidTvPairQrUrl(clean)) {
                                tvPairUrl = clean
                                showScanner = false
                                feedback = true to "已识别客厅 Android TV 配服二维码"
                                true
                            } else {
                                feedback = false to "未识别到客厅 Android TV 配服二维码，请对准电视端「扫码配服」页面"
                                false
                            }
                        },
                    )
                } else {
                    MobileTonalButton(
                        text = "重新扫描电视二维码",
                        icon = MobileIcon.SCAN,
                        onClick = { showScanner = true },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                MobileTextField(
                    value = tvPairUrl,
                    onValueChange = { tvPairUrl = it },
                    label = "电视配服地址",
                    placeholder = "http://tv.home.example:8080/pair/…",
                    testTagName = "input_tv_pair_url",
                )

                // Immediately visible credential confirmation on first screen (zero scrolling needed!)
                if (canReuseActivePlexToken) {
                    FeedbackBanner(true to "已自动安全复用本机 Plex 令牌，扫描电视二维码后可直接一键推送")
                } else {
                    MobileTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = if (serverKind == ServerKind.PLEX) "Plex 访问令牌" else "确认登录密码（仅用于电视独立登录）",
                        placeholder = if (serverKind == ServerKind.PLEX) "请输入 Plex 访问令牌" else "请输入 $username 的登录密码",
                        isPassword = !showPushPassword,
                        trailing = {
                            Box(
                                modifier = Modifier
                                    .size(48.dp)
                                    .clickable(role = Role.Button) { showPushPassword = !showPushPassword }
                                    .semantics { contentDescription = if (showPushPassword) "隐藏密码" else "显示密码" },
                                contentAlignment = Alignment.Center,
                            ) {
                                MobileVectorIcon(
                                    if (showPushPassword) MobileIcon.EYE_OFF else MobileIcon.EYE,
                                    MobileTokens.TextSecondary,
                                    size = 18.dp,
                                )
                            }
                        },
                        testTagName = "input_tv_push_password",
                    )
                    if (serverKind != ServerKind.PLEX) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = MobileTokens.MinTouchTarget)
                                .clickable(role = Role.Switch) { allowEmptyPassword = !allowEmptyPassword }
                                .semantics(mergeDescendants = true) {
                                    stateDescription = if (allowEmptyPassword) "已开启无密码账号推送" else "未开启无密码账号推送"
                                },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = "该账号无登录密码（允许空密码推送）",
                                fontSize = 12.5.sp,
                                color = MobileTokens.TextSecondary,
                            )
                            MobileToggleSwitch(
                                checked = allowEmptyPassword,
                                onCheckedChange = { allowEmptyPassword = it },
                                label = "允许空密码推送",
                                interactive = false,
                            )
                        }
                    }
                }

                if (showAdvancedFields) {
                    ProtocolKindSelector(
                        selectedKind = serverKind,
                        onSelect = { serverKind = it },
                    )
                    MobileTextField(
                        value = displayName,
                        onValueChange = { displayName = it },
                        label = "服务器名称（选填）",
                        placeholder = "例如：家庭影院主服",
                    )
                    MobileTextField(
                        value = serverUrl,
                        onValueChange = { serverUrl = it },
                        label = "媒体服务器地址",
                        placeholder = serverKind.urlHint,
                    )
                    MobileTextField(
                        value = username,
                        onValueChange = { username = it },
                        label = "用户名",
                        placeholder = "请输入账号",
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = MobileTokens.MinTouchTarget)
                        .clickable(role = Role.Switch) { includeTvProxy = !includeTvProxy }
                        .semantics(mergeDescendants = true) {
                            stateDescription = if (includeTvProxy) "已开启" else "已关闭"
                        },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("附带电视专用局域网代理", fontSize = 13.5.sp, fontWeight = FontWeight.Medium, color = MobileTokens.TextPrimary)
                        Text("仅发给客厅电视，绝不影响本机网络设置", fontSize = 11.5.sp, color = MobileTokens.TextMuted)
                    }
                    MobileToggleSwitch(
                        checked = includeTvProxy,
                        onCheckedChange = { includeTvProxy = it },
                        label = "附带电视专用代理",
                        interactive = false,
                    )
                }

                if (includeTvProxy) {
                    MobileTextField(
                        value = tvProxyDraft,
                        onValueChange = { tvProxyDraft = it },
                        label = "电视代理地址",
                        placeholder = "http://proxy.home.example:7890",
                    )
                }

                Text(
                    text = "请在家庭 Wi-Fi 内使用，配置仅在局域网内点对点直传至客厅电视。",
                    fontSize = 11.5.sp,
                    color = MobileTokens.TextMuted,
                )
                Spacer(Modifier.height(12.dp))
            }
            if (scrollState.canScrollForward) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(32.dp)
                        .background(
                            Brush.verticalGradient(
                                0.0f to Color.Transparent,
                                0.58f to Color(0xCC111218),
                                1.0f to Color(0xFA111218),
                            ),
                        ),
                )
            }
        }

        // Sticky footer with self-explanatory CTA text so user NEVER faces a mysterious greyed button
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFA111218))
                .padding(bottom = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(MobileTokens.HairlineSubtle),
            )
            val ctaLabel = when {
                pushing -> "正在推送至客厅电视…"
                isLoopbackServer -> "请先改填局域网/外网地址（不可推本机地址）"
                tvPairUrl.isBlank() -> "请先扫描或粘贴电视配服地址"
                needsPasswordBeforePush -> "请先填写上方登录密码或勾选无密码"
                else -> "一键推送配置给客厅电视"
            }
            Box(modifier = Modifier.padding(horizontal = 18.dp, vertical = 4.dp)) {
            MobilePrimaryCtaButton(
                text = ctaLabel,
                icon = MobileIcon.SHARE,
                enabled = !pushing && !isLoopbackServer && tvPairUrl.isNotBlank() && serverUrl.isNotBlank() &&
                    (username.isNotBlank() || canReuseActivePlexToken) &&
                    !needsPasswordBeforePush,
                onClick = {
                    pushing = true
                    feedback = null
                    stateHolder.launchAction {
                        stateHolder.pushServerToTv(
                            pairUrl = tvPairUrl,
                            serverKind = serverKind,
                            serverUrl = if (canReuseActivePlexToken && active != null) active.baseUrl else serverUrl,
                            username = username.ifBlank { if (serverKind == ServerKind.PLEX) "Plex" else "" },
                            password = password,
                            displayName = displayName,
                            optionalTvProxy = if (includeTvProxy) tvProxyDraft else null,
                        ).onSuccess {
                            pushing = false
                            password = ""
                            tvProxyDraft = ""
                            feedback = true to "已成功推送配置至客厅 Android TV"
                            stateHolder.showToast("已推送配置至客厅电视")
                        }.onFailure { err ->
                            pushing = false
                            feedback = false to redactSensitiveText(err.message ?: "推送失败，请确认与电视处于同一局域网")
                        }
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("btn_push_tv_submit"),
            )
            }
        }
    }
}

@Composable
private fun ProtocolKindSelector(
    selectedKind: ServerKind,
    onSelect: (ServerKind) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(MobileTokens.Surface)
            .border(1.dp, MobileTokens.HairlineSubtle, RoundedCornerShape(14.dp))
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        ServerKind.entries.forEach { kind ->
            val selected = selectedKind == kind
            val dot = mobileServerAccent(kind)
            Row(
                modifier = Modifier
                    .weight(1f)
                    .defaultMinSize(minHeight = MobileTokens.MinTouchTarget)
                    .clip(RoundedCornerShape(11.dp))
                    .background(if (selected) MobileTokens.SurfaceHigh else Color.Transparent)
                    .clickable { onSelect(kind) }
                    .semantics {
                        role = Role.Tab
                        this.selected = selected
                    }
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                Box(modifier = Modifier.size(7.dp).clip(CircleShape).background(dot))
                Spacer(Modifier.width(4.dp))
                Text(
                    text = kind.shortBadge,
                    fontSize = 12.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (selected) MobileTokens.TextPrimary else MobileTokens.TextSecondary,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun ConfigTransferSheetContent(stateHolder: MobileAppStateHolder) {
    val context = LocalContext.current
    val uiState by stateHolder.uiState.collectAsState()
    var exportPass by remember { mutableStateOf("") }
    var exportedCode by remember { mutableStateOf<String?>(null) }
    var importPayload by remember { mutableStateOf("") }
    var importPass by remember { mutableStateOf("") }
    var feedback by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    val importedPendingServers = uiState.importedPendingServers

    LaunchedEffect(Unit) {
        stateHolder.consumePendingImportPayload()?.let { prefilled ->
            importPayload = prefilled
            feedback = true to "已从剪贴板识别加密配置包，请输入解包口令完成导入"
        }
    }

    Text(
        text = "可导出或导入加密配置包（不含账号密码）。若包含电视专用代理，导入手机时将自动移除并沿用系统网络。",
        fontSize = 12.sp,
        color = MobileTokens.TextSecondary,
    )

    MobileTextField(value = exportPass, onValueChange = { exportPass = it }, label = "导出加密口令", placeholder = "至少 6 位字符", isPassword = true)
    MobileTonalButton(
        text = "生成加密配置包并复制",
        icon = MobileIcon.SHARE,
        enabled = exportPass.trim().length >= 6,
        onClick = {
            stateHolder.launchAction {
                stateHolder.exportEncryptedConfig(exportPass).onSuccess { bundle ->
                    exportedCode = bundle
                    MobileNetworkHelper.copyToClipboard(context, "Frama Config", bundle)
                    feedback = true to "已生成加密配置包并复制到剪贴板"
                }.onFailure { err ->
                    feedback = false to redactSensitiveText(err.message ?: "导出失败")
                }
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )

    exportedCode?.let { code ->
        Text(
            text = code.take(96) + if (code.length > 96) "…" else "",
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            color = MobileTokens.AccentGold,
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(Color(0xFF0B0B10))
                .padding(10.dp),
        )
    }

    MobileTextField(value = importPayload, onValueChange = { importPayload = it }, label = "加密配置包内容", placeholder = "粘贴已复制的加密配置文本")
    MobileTextField(value = importPass, onValueChange = { importPass = it }, label = "解包口令", placeholder = "输入导出时设置的口令", isPassword = true)
    FeedbackBanner(feedback)

    MobilePrimaryCtaButton(
        text = "解密并合并导入",
        enabled = importPayload.isNotBlank() && importPass.trim().length >= 6,
        onClick = {
            stateHolder.launchAction {
                stateHolder.importEncryptedConfigStripTvProxies(importPayload, importPass).onSuccess { report ->
                    stateHolder.setImportedPendingServers(report.pendingServers)
                    val strippedNote = if (report.strippedTvProxyCount > 0) {
                        "；已自动移除 ${report.strippedTvProxyCount} 条电视代理"
                    } else {
                        ""
                    }
                    feedback = true to "导入成功（合并 ${report.mergedRouteCount} 条线路，待登录 ${report.pendingServers.size} 台$strippedNote）"
                }.onFailure { err ->
                    feedback = false to redactSensitiveText(err.message ?: "导入失败，请核对口令或内容")
                }
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )

    if (importedPendingServers.isNotEmpty()) {
        Text(
            text = "待完成登录的导入服务器（已剥离电视代理）",
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = MobileTokens.AccentGold,
        )
        importedPendingServers.forEach { hint ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(MobileTokens.SurfaceElevated)
                    .border(1.dp, MobileTokens.HairlineSubtle, RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "${hint.name}（${hint.serverKind.shortBadge}）",
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MobileTokens.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val extraRouteCount = MobileAppStateHolder.extractSecondaryImportEndpointUrls(
                        primaryUrl = hint.baseUrl,
                        candidateUrls = hint.endpointUrls,
                    ).size
                    val routeHint = if (extraRouteCount > 0) " · 含 $extraRouteCount 条备用线路" else ""
                    Text(
                        text = "${hint.username} · ${hint.baseUrl}$routeHint",
                        fontSize = 11.5.sp,
                        color = MobileTokens.TextMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                MobileTonalButton(
                    text = "去登录",
                    activeColor = MobileTokens.AccentGold,
                    onClick = { stateHolder.prefillAddServerFromImport(hint) },
                )
            }
        }
    }
}

@Composable
private fun OtaUpdateSheetContent(
    uiState: MobileUiState,
    installState: UpdateInstallState,
    stateHolder: MobileAppStateHolder,
) {
    val isDownloading = installState.phase == UpdateInstallPhase.DOWNLOADING ||
        installState.phase == UpdateInstallPhase.VERIFYING
    val channel = uiState.mobileSettings.updateChannel
    val info = uiState.updateInfo

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val ociSelected = channel == "oci"
        MobileTonalButton(
            text = "高速镜像通道",
            enabled = !isDownloading,
            activeColor = if (ociSelected) MobileTokens.AccentGold else null,
            activeBg = if (ociSelected) Color(0x1CF5C542) else null,
            activeBorder = if (ociSelected) Color(0x88F5C542) else null,
            onClick = { stateHolder.updateOtaChannel("oci") },
            modifier = Modifier
                .weight(1f)
                .semantics {
                    role = Role.Tab
                    this.selected = ociSelected
                },
        )
        MobileTonalButton(
            text = "官方直连通道",
            enabled = !isDownloading,
            activeColor = if (!ociSelected) MobileTokens.AccentGold else null,
            activeBg = if (!ociSelected) Color(0x1CF5C542) else null,
            activeBorder = if (!ociSelected) Color(0x88F5C542) else null,
            onClick = { stateHolder.updateOtaChannel("github") },
            modifier = Modifier
                .weight(1f)
                .semantics {
                    role = Role.Tab
                    this.selected = !ociSelected
                },
        )
    }

    if (isDownloading) {
        Text("下载期间已锁定通道切换，完成后自动校验安装包完整性与应用签名。", fontSize = 11.5.sp, color = MobileTokens.TextMuted)
    }

    if (uiState.updateChecking) {
        Text("正在检查更新清单…", fontSize = 13.sp, color = MobileTokens.TextSecondary)
    } else if (uiState.updateError != null) {
        FeedbackBanner(false to uiState.updateError)
    } else if (info != null) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(MobileTokens.SurfaceElevated)
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = if (info.hasUpdate) "发现新版本：v${info.latestVersion}" else "已是最新版本（v${info.currentVersion}）",
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                color = if (info.hasUpdate) MobileTokens.AccentGold else MobileTokens.Success,
            )
            Text("通道来源：${info.sourceLabel}", fontSize = 12.sp, color = MobileTokens.TextSecondary)
            if (!info.notesPreview.isNullOrBlank()) {
                Text(info.notesPreview!!, fontSize = 12.5.sp, color = MobileTokens.TextPrimary)
            }
        }
    }

    if (installState.phase != UpdateInstallPhase.IDLE) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            installState.message?.let { Text(it, fontSize = 12.5.sp, color = MobileTokens.TextPrimary) }
            if (isDownloading) {
                LinearProgressIndicator(
                    progress = { installState.progress ?: 0f },
                    color = MobileTokens.AccentGold,
                    trackColor = Color(0x26FFFFFF),
                    modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(99.dp)),
                )
            }
        }
    }

    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
        if (isDownloading) {
            MobileTonalButton(
                text = "取消下载",
                activeColor = MobileTokens.Error,
                onClick = { stateHolder.appUpdater.cancel() },
                modifier = Modifier.fillMaxWidth(),
            )
        } else if (installState.phase == UpdateInstallPhase.PERMISSION_REQUIRED) {
            MobilePrimaryCtaButton(
                text = "前往授权安装",
                onClick = { stateHolder.appUpdater.openUnknownSourcesSettings() },
                modifier = Modifier.weight(1f),
            )
            MobileTonalButton(
                text = "重试安装",
                onClick = { stateHolder.appUpdater.retryInstallDownloaded() },
                modifier = Modifier.weight(1f),
            )
        } else {
            MobileTonalButton(
                text = "重新检查",
                onClick = { stateHolder.checkForUpdates(manual = true) },
                modifier = Modifier.weight(1f),
            )
            if (info?.hasUpdate == true) {
                MobilePrimaryCtaButton(
                    text = "立即下载升级",
                    icon = MobileIcon.DOWNLOAD,
                    onClick = stateHolder::startOtaDownload,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
    if (!isDownloading && info?.hasUpdate == true) {
        MobileTonalButton(
            text = "忽略此版本（v${info.latestVersion}）",
            onClick = stateHolder::dismissCurrentUpdateVersion,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun LicensesSheetContent() {
    val context = LocalContext.current
    val notices = remember(context) { MobileNetworkHelper.readBundledLicensesText(context) }
    Text(
        text = notices,
        fontSize = 11.5.sp,
        fontFamily = FontFamily.Monospace,
        color = MobileTokens.TextSecondary,
        lineHeight = 16.sp,
    )
}

@Composable
private fun FeedbackBanner(feedback: Pair<Boolean, String>?) {
    if (feedback == null) return
    val (ok, msg) = feedback
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("sheet_feedback_banner")
            .clip(RoundedCornerShape(10.dp))
            .background(if (ok) Color(0x1F4ADE80) else Color(0x1FFF6B6B))
            .border(
                1.dp,
                if (ok) Color(0x554ADE80) else Color(0x66FF6B6B),
                RoundedCornerShape(10.dp),
            )
            .padding(horizontal = 12.dp, vertical = 9.dp),
    ) {
        Text(
            text = msg,
            fontSize = 12.sp,
            color = if (ok) MobileTokens.Success else Color(0xFFFF9C9C),
        )
    }
}

@Composable
private fun MobileTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    label: String? = null,
    isPassword: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
    imeAction: ImeAction = ImeAction.Next,
    onImeAction: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    testTagName: String? = null,
) {
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        if (!label.isNullOrBlank()) {
            Text(
                text = label,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = MobileTokens.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            placeholder = {
                Text(
                    text = placeholder,
                    color = MobileTokens.TextMuted,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            singleLine = true,
            visualTransformation = if (isPassword) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType, imeAction = imeAction),
            keyboardActions = KeyboardActions(
                onDone = { onImeAction?.invoke() },
                onGo = { onImeAction?.invoke() },
            ),
            trailingIcon = trailing,
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = MobileTokens.TextPrimary,
                unfocusedTextColor = MobileTokens.TextPrimary,
                focusedBorderColor = MobileTokens.AccentGold,
                unfocusedBorderColor = MobileTokens.Hairline,
                focusedContainerColor = MobileTokens.SurfaceElevated,
                unfocusedContainerColor = MobileTokens.SurfaceElevated,
                cursorColor = MobileTokens.AccentGold,
            ),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .then(if (testTagName != null) Modifier.testTag(testTagName) else Modifier),
        )
    }
}

@Composable
private fun KidsLibraryAuthSheetContent(
    uiState: MobileUiState,
    stateHolder: MobileAppStateHolder,
) {
    val availableLibs = uiState.parentLibrariesForKids.ifEmpty {
        if (!uiState.kidsModeActive) uiState.homeData?.libraries.orEmpty() else emptyList()
    }
    val targetServerId = uiState.parentServerIdForKids
        ?: (if (!uiState.kidsModeActive) uiState.activeServer?.id else null)
    val availableLibIds = remember(availableLibs) { availableLibs.map { it.id }.toSet() }
    val sanitizedSavedIds = remember(
        uiState.mobileSettings.kidsAllowedLibraryIds,
        uiState.mobileSettings.kidsAuthorizedServerId,
        targetServerId,
        availableLibIds,
    ) {
        MobileAppStateHolder.sanitizeKidsAuthorizedLibraryIds(
            candidateIds = uiState.mobileSettings.kidsAllowedLibraryIds,
            availableLibraryIds = availableLibIds,
            authorizedServerId = uiState.mobileSettings.kidsAuthorizedServerId,
            targetServerId = targetServerId,
        )
    }
    var selectedIds by remember(sanitizedSavedIds, targetServerId, availableLibIds) {
        mutableStateOf(sanitizedSavedIds)
    }
    var pinDraft by remember { mutableStateOf("") }
    var pinFeedback by remember { mutableStateOf<Pair<Boolean, String>?>(null) }

    val hasDedicatedKidsServer = uiState.kidsModeActive &&
        !uiState.kidsBorrowingPersonalServer &&
        uiState.activeServer != null
    if (hasDedicatedKidsServer) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0x1FF5C542))
                .border(1.dp, Color(0x66F5C542), RoundedCornerShape(12.dp))
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            Text(
                text = "当前儿童空间已连接独立儿童服务器，系统会优先使用独立服务器；下方主空间片库授权仅在未配置独立儿童服务器时作为只读借用生效。",
                fontSize = 12.sp,
                color = MobileTokens.TextPrimary,
                lineHeight = 17.sp,
            )
        }
    }

    Text(
        text = "方式一 · 授权主空间儿童/动画片库（推荐）",
        fontSize = 13.5.sp,
        fontWeight = FontWeight.SemiBold,
        color = MobileTokens.TextPrimary,
    )
    Text(
        text = "勾选后，儿童空间仅展示以下片库并只读隔离，绝不记录或影响个人空间的播放进度与收藏。",
        fontSize = 12.sp,
        color = MobileTokens.TextMuted,
    )

    if (availableLibs.isEmpty()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(MobileTokens.SurfaceElevated)
                .border(1.dp, MobileTokens.HairlineSubtle, RoundedCornerShape(12.dp))
                .padding(14.dp),
        ) {
            Text(
                text = "主空间尚未加载片库，请先在个人空间连接媒体服务器，或直接为儿童空间添加独立儿童账号。",
                fontSize = 12.5.sp,
                color = MobileTokens.TextSecondary,
            )
        }
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            availableLibs.forEach { lib ->
                val checked = lib.id in selectedIds
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = MobileTokens.MinTouchTarget)
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (checked) Color(0x1FF5C542) else MobileTokens.SurfaceElevated)
                        .border(
                            1.dp,
                            if (checked) Color(0x88F5C542) else MobileTokens.HairlineSubtle,
                            RoundedCornerShape(12.dp),
                        )
                        .clickable {
                            selectedIds = if (checked) selectedIds - lib.id else selectedIds + lib.id
                        }
                        .semantics {
                            role = Role.Checkbox
                            stateDescription = if (checked) "已授权" else "未授权"
                        }
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = lib.name,
                        fontSize = 13.5.sp,
                        fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (checked) MobileTokens.AccentGold else MobileTokens.TextPrimary,
                    )
                    if (checked) {
                        Box(
                            modifier = Modifier
                                .size(22.dp)
                                .clip(CircleShape)
                                .background(MobileTokens.AccentGold),
                            contentAlignment = Alignment.Center,
                        ) {
                            MobileVectorIcon(MobileIcon.CHECK, MobileTokens.CtaText, size = 13.dp)
                        }
                    }
                }
            }
            MobilePrimaryCtaButton(
                text = if (selectedIds.isEmpty()) "保存（取消全部授权）" else "保存并授权 ${selectedIds.size} 个片库",
                onClick = { stateHolder.saveKidsAuthorizedLibraries(selectedIds) },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("btn_save_kids_libraries"),
            )
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(MobileTokens.HairlineSubtle),
    )

    Text(
        text = "家长锁密码（4 位 PIN）",
        fontSize = 13.5.sp,
        fontWeight = FontWeight.SemiBold,
        color = MobileTokens.TextPrimary,
    )
    Text(
        text = if (uiState.mobileSettings.hasParentalPin) {
            "当前已启用 4 位家长 PIN 锁。可输入新 4 位数字覆盖，或清除以恢复防误触算术题。"
        } else {
            "未设置 PIN 时使用乘法算术防误触锁；设置 4 位数字 PIN 可更可靠地防止高年级儿童自行退出。"
        },
        fontSize = 12.sp,
        color = MobileTokens.TextMuted,
    )
    MobileTextField(
        value = pinDraft,
        onValueChange = { pinDraft = it.filter(Char::isDigit).take(4) },
        label = "新 4 位数字 PIN",
        placeholder = "例如：2580",
        isPassword = true,
        keyboardType = KeyboardType.NumberPassword,
        testTagName = "input_parental_pin",
    )
    FeedbackBanner(pinFeedback)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (uiState.mobileSettings.hasParentalPin) {
            MobileTonalButton(
                text = "清除 PIN",
                onClick = {
                    if (stateHolder.updateParentalPin(null)) {
                        pinDraft = ""
                        pinFeedback = true to "已清除家长 PIN，已切换回算术防误触锁"
                    } else {
                        pinFeedback = false to "当前状态下无法清除家长 PIN"
                    }
                },
                modifier = Modifier.weight(1f),
            )
        }
        MobilePrimaryCtaButton(
            text = "保存 4 位 PIN",
            enabled = pinDraft.length == 4,
            onClick = {
                if (stateHolder.updateParentalPin(pinDraft)) {
                    pinDraft = ""
                    pinFeedback = true to "已保存 4 位家长 PIN 码"
                } else {
                    pinFeedback = false to "请输入 4 位纯数字 PIN"
                }
            },
            modifier = Modifier
                .weight(1f)
                .testTag("btn_save_parental_pin"),
        )
    }
}

/**
 * Validates that a scanned QR payload looks like a Frama Android TV LAN pairing URL
 * (`http(s)://<lan-host>:<port>/pair/<token>`), rejecting unrelated QR codes so the
 * scanner stays open instead of closing with garbage input.
 */
internal fun isValidTvPairQrUrl(raw: String): Boolean {
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return false
    val low = trimmed.lowercase(java.util.Locale.ROOT)
    if (!low.startsWith("http://") && !low.startsWith("https://")) return false
    val pairIdx = low.indexOf("/pair/")
    if (pairIdx < 0) return false
    val token = trimmed.substring(pairIdx + "/pair/".length)
    return token.length >= 4 && !token.contains('/')
}
