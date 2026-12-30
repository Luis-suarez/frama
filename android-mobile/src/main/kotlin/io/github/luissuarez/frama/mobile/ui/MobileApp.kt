package io.github.luissuarez.frama.mobile.ui

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsIgnoringVisibility
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.windowsizeclass.WindowHeightSizeClass
import androidx.compose.material3.windowsizeclass.WindowSizeClass
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.luissuarez.frama.mobile.platform.LanServerDiscoveryManager

@Composable
fun FramaMobileApp(
    stateHolder: MobileAppStateHolder,
    lanDiscovery: LanServerDiscoveryManager,
    windowSizeClass: WindowSizeClass,
    onRequestToggleFullscreen: (Boolean) -> Unit,
    onRequestEnterPip: () -> Unit,
) {
    val uiState by stateHolder.uiState.collectAsState()
    val allOffline by stateHolder.offlineManager.records.collectAsState()
    val updateInstallState by stateHolder.appUpdater.state.collectAsState()
    val config = LocalConfiguration.current

    val isTablet = windowSizeClass.widthSizeClass == WindowWidthSizeClass.Expanded &&
        windowSizeClass.heightSizeClass != WindowHeightSizeClass.Compact
    val isLandscape = config.orientation == Configuration.ORIENTATION_LANDSCAPE
    val isPlayerRoute = uiState.route is MobileRoute.Player
    val isolationProfileId = stateHolder.activeIsolationProfileId()
    val profileOfflineList = allOffline.values
        .filter { it.profileId == isolationProfileId }
        .sortedByDescending { it.createdAtMs }

    val showBottomNav = !isTablet && !isPlayerRoute && uiState.route is MobileRoute.Tab
    val showNavRail = isTablet && !isPlayerRoute
    val isPlayerSideCardSheet = uiState.activeSheet in setOf(
        MobileSheet.PLAYER_EPISODES,
        MobileSheet.PLAYER_TRACKS,
        MobileSheet.PLAYER_SPEED_SLEEP,
        MobileSheet.PLAYER_DIAGNOSTICS,
        MobileSheet.PLAYER_OFFLINE,
    )
    // Hide underlying content from TalkBack whenever a modal BottomSheet or ParentalGate is active
    // (including global BottomSheets opened over Portrait Player), while letting PlayerSideFloatingCard
    // manage its own sibling scrim inside MobilePlayerScreen.
    val modalBlocking = uiState.parentalGate != null ||
        (uiState.activeSheet != null && (!isPlayerRoute || !isPlayerSideCardSheet))

    FramaMobileTheme {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MobileTokens.Bg),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .then(
                        if (modalBlocking) {
                            Modifier.clearAndSetSemantics { hideFromAccessibility() }
                        } else {
                            Modifier
                        },
                    ),
            ) {
                if (showNavRail) {
                    Row(modifier = Modifier.fillMaxSize()) {
                        TabletNavigationRail(
                            uiState = uiState,
                            onSelectTab = stateHolder::selectTab,
                            onOpenServerSwitcher = { stateHolder.openSheet(MobileSheet.SERVER_SWITCHER) },
                            onToggleKidsMode = {
                                if (uiState.kidsModeActive) {
                                    stateHolder.requestProtectedAction(ParentalGateAction.EXIT_KIDS_MODE)
                                } else {
                                    stateHolder.switchKidsMode(true)
                                }
                            },
                        )
                        Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                            MobileRouteContent(
                                uiState = uiState,
                                allOffline = allOffline,
                                offlineCount = profileOfflineList.size,
                                isTablet = true,
                                isLandscape = isLandscape,
                                stateHolder = stateHolder,
                                onRequestToggleFullscreen = onRequestToggleFullscreen,
                                onRequestEnterPip = onRequestEnterPip,
                            )
                            // Unified tablet bottom Taskbar collision guard across ALL non-player routes
                            // (Home, 5-column Library, Search, Detail, Person, Settings):
                            // Anchor the 28dp obsidian dissolve STRICTLY ABOVE the opaque system Taskbar
                            // (`padding(bottom = tabletNavBottom)`) so scrolled headings/posters fade smoothly
                            // into `#070709` BEFORE reaching the Taskbar top edge (zero hard-cut glyphs).
                            val tabletNavBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                            if (tabletNavBottom > 0.dp) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.BottomCenter)
                                        .fillMaxWidth()
                                        .height(tabletNavBottom)
                                        .background(MobileTokens.Bg),
                                )
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.BottomCenter)
                                        .padding(bottom = tabletNavBottom)
                                        .fillMaxWidth()
                                        .height(28.dp)
                                        .background(
                                            Brush.verticalGradient(
                                                0.0f to Color.Transparent,
                                                0.55f to Color(0xB8070709),
                                                0.86f to Color(0xEE070709),
                                                1.0f to MobileTokens.Bg,
                                            ),
                                        ),
                                )
                            }
                        }
                    }
                } else {
                    Column(modifier = Modifier.fillMaxSize()) {
                        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                            MobileRouteContent(
                                uiState = uiState,
                                allOffline = allOffline,
                                offlineCount = profileOfflineList.size,
                                isTablet = isTablet,
                                isLandscape = isLandscape,
                                stateHolder = stateHolder,
                                onRequestToggleFullscreen = onRequestToggleFullscreen,
                                onRequestEnterPip = onRequestEnterPip,
                            )
                            if (showBottomNav) {
                                // Smooth 18dp obsidian dissolve directly above the fixed bottom nav divider
                                // so scrolled settings/list subtitles NEVER get hard-clipped waist-high.
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.BottomCenter)
                                        .fillMaxWidth()
                                        .height(18.dp)
                                        .background(
                                            Brush.verticalGradient(
                                                0.0f to Color.Transparent,
                                                0.60f to Color(0xB8070709),
                                                1.0f to MobileTokens.Bg,
                                            ),
                                        ),
                                )
                            }
                        }
                        if (showBottomNav) {
                            PhoneBottomNavigationBar(
                                currentTab = (uiState.route as? MobileRoute.Tab)?.tab ?: MobileTopTab.HOME,
                                hasUpdateDot = uiState.updateInfo?.hasUpdate == true,
                                onSelectTab = stateHolder::selectTab,
                            )
                        }
                    }
                }
            }

            // Global modal bottom sheets (non-player sheets)
            MobileSheetHost(
                uiState = uiState,
                offlineRecords = profileOfflineList,
                updateInstallState = updateInstallState,
                stateHolder = stateHolder,
                lanDiscovery = lanDiscovery,
            )

            // Parental protection dialog for Kids Mode exit / sensitive settings
            uiState.parentalGate?.let { gate ->
                ParentalGateDialog(
                    gate = gate,
                    onSubmit = stateHolder::submitParentalGateAnswer,
                    onDismiss = stateHolder::dismissParentalGate,
                )
            }

            // Floating cinema toast: top-anchored only in player / phone landscape; bottom-anchored above nav bar
            // in portrait phone & tablet so it NEVER obscures top banners (such as Kids Mode bar).
            uiState.toastMessage?.let { msg ->
                val topToast = isPlayerRoute || (isLandscape && !isTablet)
                val toastModifier = if (topToast) {
                    Modifier
                        .align(Alignment.TopCenter)
                        .statusBarsPadding()
                        .padding(top = 64.dp, start = 20.dp, end = 20.dp)
                } else {
                    Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(bottom = if (showBottomNav) 84.dp else 26.dp, start = 20.dp, end = 20.dp)
                }
                Row(
                    modifier = toastModifier
                        .defaultMinSize(minHeight = MobileTokens.MinTouchTarget)
                        .semantics { liveRegion = LiveRegionMode.Polite }
                        .clip(RoundedCornerShape(999.dp))
                        .background(if (uiState.toastIsError) Color(0xFF2A1014) else Color(0xFF181822))
                        .border(
                            1.dp,
                            if (uiState.toastIsError) MobileTokens.Error.copy(alpha = 0.65f) else MobileTokens.Hairline,
                            RoundedCornerShape(999.dp),
                        )
                        .clickable(onClickLabel = "关闭提示") { stateHolder.dismissToast() }
                        .padding(
                            start = 16.dp,
                            end = if (uiState.toastActionLabel != null) 8.dp else 16.dp,
                            top = if (uiState.toastActionLabel != null) 4.dp else 9.dp,
                            bottom = if (uiState.toastActionLabel != null) 4.dp else 9.dp,
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = msg,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (uiState.toastIsError) Color(0xFFFFB4B4) else MobileTokens.TextPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    uiState.toastActionLabel?.takeIf { it.isNotBlank() }?.let { actionLabel ->
                        Box(
                            modifier = Modifier
                                .defaultMinSize(minWidth = 48.dp, minHeight = MobileTokens.MinTouchTarget)
                                .clip(RoundedCornerShape(999.dp))
                                .background(Color(0x26F5C542))
                                .clickable(role = Role.Button) { stateHolder.invokeToastAction() }
                                .testTag("btn_toast_action")
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = actionLabel,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = MobileTokens.AccentGold,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ParentalGateDialog(
    gate: ParentalGateState,
    onSubmit: (String) -> Boolean,
    onDismiss: () -> Unit,
) {
    var answerInput by remember(gate.leftOperand, gate.rightOperand, gate.usesPin) { mutableStateOf("") }
    val title = when (gate.action) {
        ParentalGateAction.EXIT_KIDS_MODE -> "家长验证 · 退出儿童空间"
        ParentalGateAction.OPEN_SETTINGS -> "家长验证 · 进入应用设置"
        ParentalGateAction.OPEN_ADD_SERVER -> "家长验证 · 添加服务器"
        ParentalGateAction.MANAGE_SERVERS -> "家长验证 · 管理服务器"
        ParentalGateAction.DELETE_OFFLINE_RECORD -> "家长验证 · 删除离线缓存"
        ParentalGateAction.CONFIGURE_KIDS_LIBRARIES -> "家长验证 · 授权儿童片库"
        ParentalGateAction.MANAGE_PARENTAL_PIN -> "家长验证 · 管理家长锁 PIN"
        ParentalGateAction.TOGGLE_WIFI_ONLY_DOWNLOAD -> "家长验证 · 修改移动网络缓存策略"
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .semantics { paneTitle = title }
            .testTag("parental_gate_dialog"),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xB8000000))
                .clickable(
                    onClickLabel = "取消家长验证",
                    onClick = onDismiss,
                ),
        )
        Column(
            modifier = Modifier
                .widthIn(max = 360.dp)
                .fillMaxWidth(0.88f)
                .clip(RoundedCornerShape(22.dp))
                .background(MobileTokens.SurfaceOverlay)
                .border(1.dp, MobileTokens.Hairline, RoundedCornerShape(22.dp))
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            awaitPointerEvent().changes.forEach { it.consume() }
                        }
                    }
                }
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = title,
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                color = MobileTokens.TextPrimary,
            )
            Text(
                text = if (gate.usesPin) {
                    "已启用 4 位家长密码保护，请输入家长 PIN 码以继续。"
                } else {
                    "为防止儿童误操作，请先完成算术验证：${gate.promptText}"
                },
                fontSize = 13.sp,
                color = MobileTokens.TextSecondary,
            )
            OutlinedTextField(
                value = answerInput,
                onValueChange = { next -> answerInput = next.filter { it.isDigit() }.take(4) },
                placeholder = {
                    Text(
                        if (gate.usesPin) "请输入 4 位数字 PIN" else "请输入计算结果",
                        color = MobileTokens.TextMuted,
                        fontSize = 13.sp,
                    )
                },
                visualTransformation = if (gate.usesPin) {
                    androidx.compose.ui.text.input.PasswordVisualTransformation()
                } else {
                    androidx.compose.ui.text.input.VisualTransformation.None
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.NumberPassword,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(onDone = { onSubmit(answerInput) }),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = MobileTokens.TextPrimary,
                    unfocusedTextColor = MobileTokens.TextPrimary,
                    focusedBorderColor = MobileTokens.AccentGold,
                    unfocusedBorderColor = MobileTokens.Hairline,
                    cursorColor = MobileTokens.AccentGold,
                    focusedContainerColor = MobileTokens.Surface,
                    unfocusedContainerColor = MobileTokens.Surface,
                ),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("parental_gate_input"),
            )
            gate.errorMessage?.let { err ->
                Text(text = err, fontSize = 12.sp, color = MobileTokens.Error)
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                MobileTonalButton(
                    text = "取消",
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                )
                MobilePrimaryCtaButton(
                    text = "确认验证",
                    onClick = { onSubmit(answerInput) },
                    enabled = answerInput.isNotBlank(),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("parental_gate_confirm"),
                )
            }
        }
    }
}

@Composable
private fun MobileRouteContent(
    uiState: MobileUiState,
    allOffline: Map<String, io.github.luissuarez.frama.domain.OfflineDownloadRecord>,
    offlineCount: Int,
    isTablet: Boolean,
    isLandscape: Boolean,
    stateHolder: MobileAppStateHolder,
    onRequestToggleFullscreen: (Boolean) -> Unit,
    onRequestEnterPip: () -> Unit,
) {
    when (val route = uiState.route) {
        is MobileRoute.Tab -> when (route.tab) {
            MobileTopTab.HOME -> MobileHomeScreen(
                uiState = uiState,
                offlineCount = offlineCount,
                isTablet = isTablet,
                onOpenServerSwitcher = { stateHolder.openSheet(MobileSheet.SERVER_SWITCHER) },
                onOpenOfflineManager = { stateHolder.openSheet(MobileSheet.OFFLINE_MANAGER) },
                onOpenAddServer = { stateHolder.openSheet(MobileSheet.ADD_SERVER) },
                onOpenConfigTransfer = { stateHolder.openSheet(MobileSheet.CONFIG_TRANSFER) },
                onConfigureKidsLibraries = { stateHolder.requestProtectedAction(ParentalGateAction.CONFIGURE_KIDS_LIBRARIES) },
                onExitKidsMode = { stateHolder.requestProtectedAction(ParentalGateAction.EXIT_KIDS_MODE) },
                onOpenDetail = stateHolder::openDetail,
                onQuickPlay = stateHolder::playMediaCard,
                onOpenLibrary = { libId ->
                    stateHolder.selectLibrary(libId)
                    stateHolder.selectTab(MobileTopTab.LIBRARY)
                },
                onOpenFavorites = stateHolder::openLibraryFavorites,
                onRetryHome = { stateHolder.loadHome() },
            )

            MobileTopTab.LIBRARY -> MobileLibraryScreen(
                uiState = uiState,
                isTablet = isTablet,
                onSelectLibrary = stateHolder::selectLibrary,
                onSelectSort = stateHolder::updateLibrarySort,
                onToggleUnplayed = stateHolder::toggleLibraryUnplayed,
                onToggleFavorites = stateHolder::toggleLibraryFavorites,
                onSelectYearRange = stateHolder::updateLibraryYearRange,
                onSelectGenre = stateHolder::updateLibraryGenre,
                onResetFilters = stateHolder::resetLibraryFilters,
                onLoadMore = { stateHolder.loadLibraryItems(reset = false) },
                onRefresh = { stateHolder.loadLibraryItems(reset = true) },
                onOpenOfflineManager = { stateHolder.openSheet(MobileSheet.OFFLINE_MANAGER) },
                onOpenDetail = stateHolder::openDetail,
            )

            MobileTopTab.SEARCH -> MobileSearchScreen(
                uiState = uiState,
                isTablet = isTablet,
                onQueryChange = { q -> stateHolder.updateSearchQuery(q, immediate = false) },
                onCommitSearch = stateHolder::commitSearchTerm,
                onClearRecent = stateHolder::clearRecentSearches,
                onOpenDetail = stateHolder::openDetail,
            )

            MobileTopTab.SETTINGS -> MobileSettingsScreen(
                uiState = uiState,
                offlineCount = offlineCount,
                isTablet = isTablet,
                stateHolder = stateHolder,
            )
        }

        is MobileRoute.Detail -> MobileDetailScreen(
            uiState = uiState,
            isolationProfileId = stateHolder.activeIsolationProfileId(),
            offlineRecords = allOffline,
            isTablet = isTablet,
            onBack = { stateHolder.navigateBack() },
            onPlay = { itemId, sourceId, startFromBeginning, preferredSourceName, preferredSourceBadge, offlinePreferredSourceId ->
                stateHolder.playItem(
                    itemId = itemId,
                    mediaSourceId = sourceId,
                    startFromBeginning = startFromBeginning,
                    preferredSourceName = preferredSourceName,
                    preferredSourceBadge = preferredSourceBadge,
                    offlinePreferredSourceId = offlinePreferredSourceId,
                )
            },
            onToggleFavorite = stateHolder::toggleDetailFavorite,
            onTogglePlayed = stateHolder::toggleDetailPlayed,
            onDownloadItem = { ep, sourceId, preferredName, preferredBadge ->
                stateHolder.startOfflineDownloadForDetail(ep, sourceId, preferredName, preferredBadge)
            },
            onDownloadSeason = { primaryEpId, sourceId, preferredName, preferredBadge ->
                stateHolder.startOfflineDownloadForSeason(primaryEpId, sourceId, preferredName, preferredBadge)
            },
            onRememberSource = stateHolder::rememberDetailMediaSource,
            onOpenOfflineManager = { stateHolder.openSheet(MobileSheet.OFFLINE_MANAGER) },
            onSelectSeason = stateHolder::selectDetailSeason,
            onRetryDetail = { stateHolder.loadDetail(route.itemId) },
            onOpenPerson = stateHolder::openPerson,
        )

        is MobileRoute.Person -> MobilePersonScreen(
            uiState = uiState,
            isTablet = isTablet,
            onBack = { stateHolder.navigateBack() },
            onOpenDetail = stateHolder::openDetail,
        )

        is MobileRoute.Player -> MobilePlayerScreen(
            uiState = uiState,
            stateHolder = stateHolder,
            isTablet = isTablet,
            isLandscape = isLandscape,
            onRequestToggleFullscreen = onRequestToggleFullscreen,
            onRequestEnterPip = onRequestEnterPip,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PhoneBottomNavigationBar(
    currentTab: MobileTopTab,
    hasUpdateDot: Boolean,
    onSelectTab: (MobileTopTab) -> Unit,
) {
    val navBottom = WindowInsets.navigationBarsIgnoringVisibility.asPaddingValues().calculateBottomPadding()
    val safeNavBottom = maxOf(navBottom, 16.dp)
    val layoutDir = LocalLayoutDirection.current
    val cutoutPad = WindowInsets.displayCutout.asPaddingValues()
    val startCutout = cutoutPad.calculateStartPadding(layoutDir)
    val endCutout = cutoutPad.calculateEndPadding(layoutDir)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(0xF5111116)),
    ) {
        // Single crisp 1dp top hairline divider (replaces 4-sided closed border)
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
                .padding(
                    start = 8.dp + startCutout,
                    end = 8.dp + endCutout,
                    top = 6.dp,
                    bottom = safeNavBottom + 6.dp,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MobileTopTab.entries.forEach { tab ->
                val selected = tab == currentTab
                val icon = tabIcon(tab, selected)
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = 52.dp)
                        .clickable { onSelectTab(tab) }
                        .testTag("nav_tab_${tab.name.lowercase()}")
                        .semantics {
                            role = Role.Tab
                            this.selected = selected
                            if (tab == MobileTopTab.SETTINGS && hasUpdateDot) {
                                stateDescription = "有新版本可更新"
                            }
                        },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .width(60.dp)
                            .height(30.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(if (selected) Color(0x26FFFFFF) else Color.Transparent),
                        contentAlignment = Alignment.Center,
                    ) {
                        MobileVectorIcon(
                            icon = icon,
                            tint = if (selected) MobileTokens.TextPrimary else MobileTokens.TextSecondary,
                            size = 20.dp,
                        )
                        if (tab == MobileTopTab.SETTINGS && hasUpdateDot) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(top = 4.dp, end = 12.dp)
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(MobileTokens.AccentGold),
                            )
                        }
                    }
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = tab.label,
                        fontSize = 11.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (selected) MobileTokens.TextPrimary else MobileTokens.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TabletNavigationRail(
    uiState: MobileUiState,
    onSelectTab: (MobileTopTab) -> Unit,
    onOpenServerSwitcher: () -> Unit,
    onToggleKidsMode: () -> Unit,
) {
    val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBottom = WindowInsets.navigationBarsIgnoringVisibility.asPaddingValues().calculateBottomPadding()
    val currentTab = (uiState.route as? MobileRoute.Tab)?.tab
    val serverColor = uiState.activeServer?.let { mobileServerAccent(it.serverKind) } ?: MobileTokens.Emby

    Row(modifier = Modifier.fillMaxHeight()) {
    Column(
        modifier = Modifier
            .width(MobileTokens.TabletNavRailWidth)
            .fillMaxHeight()
            .background(MobileTokens.Surface)
            // 7dp + (48dp - 34dp)/2 = 14dp visual top edge, aligning the brand mark precisely
            // with the statusTop + 14dp header baseline across all tablet routes.
            .padding(top = statusTop + 7.dp, bottom = navBottom + 16.dp, start = 8.dp, end = 8.dp)
            .testTag("tablet_nav_rail"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Top Brand Logo + server status dot -> opens Server Switcher
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .clickable(role = Role.Button, onClick = onOpenServerSwitcher)
                    .semantics { contentDescription = "切换媒体服务器" },
                contentAlignment = Alignment.Center,
            ) {
                FramaBrandLogoMark(size = 34.dp)
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(4.dp)
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(serverColor)
                        .border(2.dp, MobileTokens.Surface, CircleShape),
                )
            }

            Spacer(Modifier.height(4.dp))

            MobileTopTab.entries.forEach { tab ->
                val selected = currentTab == tab
                Column(
                    modifier = Modifier
                        .width(64.dp)
                        .defaultMinSize(minHeight = 56.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .clickable { onSelectTab(tab) }
                        .testTag("rail_tab_${tab.name.lowercase()}")
                        .semantics {
                            role = Role.Tab
                            this.selected = selected
                            if (tab == MobileTopTab.SETTINGS && uiState.updateInfo?.hasUpdate == true) {
                                stateDescription = "有新版本可更新"
                            }
                        },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .width(56.dp)
                            .height(32.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(if (selected) Color(0x26FFFFFF) else Color.Transparent),
                        contentAlignment = Alignment.Center,
                    ) {
                        MobileVectorIcon(
                            icon = tabIcon(tab, selected),
                            tint = if (selected) MobileTokens.TextPrimary else MobileTokens.TextSecondary,
                            size = 21.dp,
                        )
                        if (tab == MobileTopTab.SETTINGS && uiState.updateInfo?.hasUpdate == true) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(top = 4.dp, end = 12.dp)
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(MobileTokens.AccentGold),
                            )
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = tab.label,
                        fontSize = 11.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (selected) MobileTokens.TextPrimary else MobileTokens.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        // Bottom space switcher button with unmistakable shield icon + label so users never confuse it with Personal Center
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 56.dp)
                .clip(RoundedCornerShape(14.dp))
                .clickable(onClick = onToggleKidsMode)
                .testTag("tablet_kids_toggle")
                .clearAndSetSemantics {
                    role = Role.Button
                    contentDescription = if (uiState.kidsModeActive) "退出儿童模式" else "进入儿童模式"
                }
                .padding(vertical = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(if (uiState.kidsModeActive) Color(0x26F5C542) else MobileTokens.SurfaceElevated)
                    .border(
                        1.dp,
                        if (uiState.kidsModeActive) Color(0x8CF5C542) else MobileTokens.HairlineSubtle,
                        CircleShape,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                MobileVectorIcon(
                    MobileIcon.SHIELD,
                    if (uiState.kidsModeActive) MobileTokens.AccentGold else MobileTokens.TextSecondary,
                    size = 18.dp,
                )
            }
            Spacer(Modifier.height(3.dp))
            Text(
                text = if (uiState.kidsModeActive) "退出童锁" else "儿童模式",
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium,
                color = if (uiState.kidsModeActive) MobileTokens.AccentGold else MobileTokens.TextMuted,
                maxLines = 1,
            )
        }
    }
    Box(
        modifier = Modifier
            .width(1.dp)
            .fillMaxHeight()
            .background(MobileTokens.HairlineSubtle),
    )
    }
}

private fun tabIcon(tab: MobileTopTab, selected: Boolean): MobileIcon = when (tab) {
    MobileTopTab.HOME -> if (selected) MobileIcon.HOME_FILLED else MobileIcon.HOME
    MobileTopTab.LIBRARY -> if (selected) MobileIcon.LIBRARY_FILLED else MobileIcon.LIBRARY
    MobileTopTab.SEARCH -> MobileIcon.SEARCH
    MobileTopTab.SETTINGS -> MobileIcon.SETTINGS
}
