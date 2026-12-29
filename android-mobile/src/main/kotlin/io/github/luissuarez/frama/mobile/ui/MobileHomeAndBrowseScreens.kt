package io.github.luissuarez.frama.mobile.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import io.github.luissuarez.frama.domain.MediaCard
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun MobileHomeScreen(
    uiState: MobileUiState,
    offlineCount: Int,
    isTablet: Boolean,
    onOpenServerSwitcher: () -> Unit,
    onOpenOfflineManager: () -> Unit,
    onOpenAddServer: () -> Unit,
    onOpenConfigTransfer: () -> Unit,
    onConfigureKidsLibraries: () -> Unit,
    onExitKidsMode: () -> Unit,
    onOpenDetail: (String) -> Unit,
    onQuickPlay: (itemId: String, itemType: String) -> Unit,
    onOpenLibrary: (String) -> Unit,
    onOpenFavorites: () -> Unit,
    onRetryHome: () -> Unit,
) {
    val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBottom = WindowInsets.navigationBarsIgnoringVisibility.asPaddingValues().calculateBottomPadding()
    val layoutDir = LocalLayoutDirection.current
    val cutoutPad = WindowInsets.displayCutout.asPaddingValues()
    val horizontalPad = (if (isTablet) 28.dp else 16.dp) +
        maxOf(cutoutPad.calculateStartPadding(layoutDir), cutoutPad.calculateEndPadding(layoutDir))

    if (uiState.activeServer == null && !uiState.isLoadingBootstrap) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MobileTokens.Bg)
                .padding(top = statusTop + 12.dp),
        ) {
            if (uiState.kidsModeActive) {
                Row(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .padding(horizontal = horizontalPad, vertical = 8.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0x24F5C542))
                        .border(1.dp, Color(0x66F5C542), RoundedCornerShape(14.dp))
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        MobileVectorIcon(MobileIcon.SHIELD, MobileTokens.AccentGold, size = 18.dp)
                        Column {
                            Text(
                                text = "儿童模式已开启",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MobileTokens.AccentGold,
                            )
                            Text(
                                text = "片库、进度、收藏与离线缓存均与个人空间严格隔离",
                                fontSize = 11.5.sp,
                                color = MobileTokens.TextSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                    Box(
                        modifier = Modifier
                            .defaultMinSize(
                                minWidth = MobileTokens.MinTouchTarget,
                                minHeight = MobileTokens.MinTouchTarget,
                            )
                            .clip(RoundedCornerShape(999.dp))
                            .clickable(role = Role.Button, onClick = onExitKidsMode)
                            .padding(horizontal = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "退出",
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MobileTokens.TextPrimary,
                        )
                    }
                }
            }
            MobileEmptyState(
                icon = if (uiState.kidsModeActive) MobileIcon.SHIELD else MobileIcon.SERVER,
                title = if (uiState.kidsModeActive) "儿童模式 · 独立片库空间" else "欢迎使用 Frama 帧影",
                description = if (uiState.kidsModeActive) {
                    "可从主空间一键勾选授权动画/儿童片库（零影响个人观看记录），或为孩子单独绑定专属儿童账号服务器。"
                } else {
                    "连接您的 Emby、Jellyfin、Plex 或飞牛影视媒体服务器，开启私人影院之旅。"
                },
                actionText = if (uiState.kidsModeActive) "授权主空间儿童片库" else "添加媒体服务器",
                onAction = if (uiState.kidsModeActive) onConfigureKidsLibraries else onOpenAddServer,
                secondaryActionText = if (uiState.kidsModeActive) "添加独立儿童服务器" else "导入加密配置包",
                secondaryActionIcon = if (uiState.kidsModeActive) MobileIcon.PLUS else MobileIcon.SHARE,
                onSecondaryAction = if (uiState.kidsModeActive) onOpenAddServer else onOpenConfigTransfer,
                modifier = Modifier.align(Alignment.Center),
            )
        }
        return
    }

    val homeData = uiState.homeData
    val heroCandidates = remember(homeData) {
        val list = buildList {
            homeData?.resumeItems?.take(2)?.let(::addAll)
            homeData?.latestSections?.firstOrNull()?.items?.take(3)?.let(::addAll)
        }.distinctBy { it.id }.take(5)
        list
    }

    val homeListState = rememberLazyListState()
    val showStatusBarScrim by remember {
        derivedStateOf {
            homeListState.firstVisibleItemIndex > 0 || homeListState.firstVisibleItemScrollOffset > 40
        }
    }

    PullToRefreshBox(
        isRefreshing = uiState.homeLoading && homeData != null,
        onRefresh = onRetryHome,
        modifier = Modifier
            .fillMaxSize()
            .background(MobileTokens.Bg)
            .testTag("screen_home"),
    ) {
        LazyColumn(
            state = homeListState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = if (isTablet) navBottom + 32.dp else 28.dp),
        ) {
            // Surface Kids Mode status & Exit immediately at top of viewport when Kids Mode is active
            if (uiState.kidsModeActive && heroCandidates.isNotEmpty()) {
                item(key = "kids_top_pill") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(
                                top = statusTop + 10.dp,
                                start = horizontalPad,
                                end = horizontalPad,
                                bottom = 6.dp,
                            )
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color(0x26F5C542))
                            .border(1.dp, Color(0x66F5C542), RoundedCornerShape(14.dp))
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.weight(1f),
                        ) {
                            MobileVectorIcon(MobileIcon.SHIELD, MobileTokens.AccentGold, size = 16.dp)
                            Text(
                                text = if (uiState.kidsBorrowingPersonalServer) {
                                    "儿童模式 · 已隔离个人观看与收藏"
                                } else {
                                    "儿童模式已开启"
                                },
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MobileTokens.AccentGold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Box(
                            modifier = Modifier
                                .defaultMinSize(minWidth = 48.dp, minHeight = MobileTokens.MinTouchTarget)
                                .clip(RoundedCornerShape(999.dp))
                                .clickable(role = Role.Button, onClick = onExitKidsMode)
                                .padding(horizontal = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "退出",
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MobileTokens.TextPrimary,
                            )
                        }
                    }
                }
            }

            // Hero stage (full-bleed edge-to-edge under status bar with cutout-safe top chrome)
            item(key = "hero") {
                HomeHeroStage(
                    heroes = heroCandidates,
                    isTablet = isTablet,
                    statusTop = if (uiState.kidsModeActive && heroCandidates.isNotEmpty()) 4.dp else statusTop,
                    horizontalPad = horizontalPad,
                    uiState = uiState,
                    offlineCount = offlineCount,
                    onOpenServerSwitcher = onOpenServerSwitcher,
                    onOpenOfflineManager = onOpenOfflineManager,
                    onOpenDetail = onOpenDetail,
                    onQuickPlay = onQuickPlay,
                )
            }

            if (uiState.kidsModeActive && heroCandidates.isEmpty()) {
                item(key = "kids_banner") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = horizontalPad, vertical = 10.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color(0x24F5C542))
                            .border(1.dp, Color(0x66F5C542), RoundedCornerShape(14.dp))
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.weight(1f),
                        ) {
                            MobileVectorIcon(MobileIcon.SHIELD, MobileTokens.AccentGold, size = 18.dp)
                            Column {
                                Text(
                                    text = "儿童模式已开启",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MobileTokens.AccentGold,
                                )
                                Text(
                                    text = if (uiState.kidsBorrowingPersonalServer) {
                                        "仅展示已授权儿童片库 · 零写入个人观看与收藏"
                                    } else {
                                        "片库、进度、收藏与离线缓存均与个人空间严格隔离"
                                    },
                                    fontSize = 11.5.sp,
                                    color = MobileTokens.TextSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        Spacer(Modifier.width(8.dp))
                        Box(
                            modifier = Modifier
                                .defaultMinSize(
                                    minWidth = MobileTokens.MinTouchTarget,
                                    minHeight = MobileTokens.MinTouchTarget,
                                )
                                .clip(RoundedCornerShape(999.dp))
                                .clickable(role = Role.Button, onClick = onExitKidsMode)
                                .padding(horizontal = 12.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "退出",
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MobileTokens.TextPrimary,
                            )
                        }
                    }
                }
            }

            if (uiState.homeLoading && homeData == null) {
                item(key = "loading_skeleton") {
                    Column(
                        modifier = Modifier.padding(horizontal = horizontalPad, vertical = 18.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        MobileStaticPosterSkeletonRow(count = if (isTablet) 5 else 3)
                        MobileStaticPosterSkeletonRow(count = if (isTablet) 5 else 3)
                    }
                }
            }

            uiState.homeError?.let { err ->
                item(key = "home_error") {
                    MobileEmptyState(
                        icon = MobileIcon.WARNING,
                        title = "无法加载媒体库",
                        description = err,
                        actionText = "重试",
                        onAction = onRetryHome,
                        secondaryActionText = "查看离线缓存",
                        onSecondaryAction = onOpenOfflineManager,
                    )
                }
            }

            // Continue Watching shelf
            if (homeData != null && homeData.resumeItems.isNotEmpty()) {
                item(key = "continue_watching") {
                    Column(modifier = Modifier.padding(top = 18.dp)) {
                        SectionHeaderRow(
                            title = "继续观看",
                            trailingText = "${homeData.resumeItems.size} 项",
                            horizontalPad = horizontalPad,
                        )
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = horizontalPad),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            items(homeData.resumeItems, key = { "cw_${it.id}" }) { card ->
                                MobileContinueWatchingCard(
                                    item = card,
                                    onClick = { onOpenDetail(card.id) },
                                    onQuickPlay = { onQuickPlay(card.id, card.itemType) },
                                )
                            }
                        }
                    }
                }
            }

            // Library quick chips
            if (homeData != null && homeData.libraries.isNotEmpty()) {
                item(key = "libraries_strip") {
                    Column(modifier = Modifier.padding(top = 20.dp)) {
                        SectionHeaderRow(
                            title = "媒体库",
                            trailingText = "${homeData.libraries.size} 个分类",
                            horizontalPad = horizontalPad,
                        )
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = horizontalPad),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            items(homeData.libraries, key = { "lib_${it.id}" }) { lib ->
                                Box(
                                    modifier = Modifier
                                        .defaultMinSize(minHeight = MobileTokens.MinTouchTarget)
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(MobileTokens.Surface)
                                        .border(1.dp, MobileTokens.HairlineSubtle, RoundedCornerShape(14.dp))
                                        .clickable(role = Role.Button) { onOpenLibrary(lib.id) }
                                        .padding(horizontal = 16.dp, vertical = 12.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = lib.name,
                                        fontSize = 13.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MobileTokens.TextPrimary,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Favorites shelf (capability-gated)
            if (homeData != null && uiState.capabilities.supportsFavoritesShelf && homeData.favoriteItems.isNotEmpty()) {
                item(key = "favorites_shelf") {
                    PosterShelfSection(
                        title = "我的收藏",
                        items = homeData.favoriteItems,
                        isTablet = isTablet,
                        horizontalPad = horizontalPad,
                        actionLabel = "全部",
                        onActionClick = onOpenFavorites,
                        onOpenDetail = onOpenDetail,
                    )
                }
            }

            // Latest sections
            if (homeData != null) {
                items(homeData.latestSections, key = { "sec_${it.id}" }) { sec ->
                    if (sec.items.isNotEmpty()) {
                        PosterShelfSection(
                            title = sec.title,
                            items = sec.items,
                            isTablet = isTablet,
                            horizontalPad = horizontalPad,
                            actionLabel = "全部",
                            onActionClick = {
                                val matchedLib = homeData.libraries.firstOrNull {
                                    it.id == sec.id || sec.title.contains(it.name)
                                }
                                onOpenLibrary(matchedLib?.id ?: homeData.libraries.firstOrNull()?.id ?: sec.id)
                            },
                            onOpenDetail = onOpenDetail,
                        )
                    }
                }
            }
        }

        // Persistent top status-bar collision guard gradient when user scrolls past the Hero stage
        if (showStatusBarScrim && statusTop > 0.dp) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .height(statusTop + 18.dp)
                    .background(
                        Brush.verticalGradient(
                            0.0f to MobileTokens.Bg,
                            0.68f to Color(0xEB070709),
                            1.0f to Color.Transparent,
                        ),
                    ),
            )
        }
    }
}

@Composable
private fun HomeHeroStage(
    heroes: List<MediaCard>,
    isTablet: Boolean,
    statusTop: androidx.compose.ui.unit.Dp,
    horizontalPad: androidx.compose.ui.unit.Dp,
    uiState: MobileUiState,
    offlineCount: Int,
    onOpenServerSwitcher: () -> Unit,
    onOpenOfflineManager: () -> Unit,
    onOpenDetail: (String) -> Unit,
    onQuickPlay: (itemId: String, itemType: String) -> Unit,
) {
    val heroHeight = if (isTablet) 368.dp else 432.dp
    val server = uiState.activeServer
    val serverColor = server?.let { mobileServerAccent(it.serverKind) } ?: MobileTokens.Emby
    val pageCount = heroes.size.coerceAtLeast(1)
    val pagerState = rememberPagerState(initialPage = 0, pageCount = { pageCount })
    val pagerScope = rememberCoroutineScope()
    LaunchedEffect(server?.id) {
        if (pagerState.currentPage != 0) {
            pagerState.scrollToPage(0)
        }
    }
    val hero = heroes.getOrNull(pagerState.currentPage.coerceIn(0, (heroes.size - 1).coerceAtLeast(0)))

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(heroHeight)
            .background(MobileTokens.Surface),
    ) {
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize(),
        ) { page ->
            val pageHero = heroes.getOrNull(page)
            val artUrl = pageHero?.backdropUrl ?: pageHero?.posterUrl
            if (!artUrl.isNullOrBlank()) {
                AsyncImage(
                    model = artUrl,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.linearGradient(
                                listOf(Color(0xFF1A1C28), Color(0xFF0E0E15), MobileTokens.Bg),
                            ),
                        ),
                )
            }
        }

        // Top subtle status protection scrim
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(statusTop + 72.dp)
                .background(
                    Brush.verticalGradient(
                        listOf(Color(0xCC070709), Color(0x55070709), Color.Transparent),
                    ),
                ),
        )

        // Tablet left-side horizontal scrim aligned with android-mobile.html (.hero-scrim-left)
        if (isTablet) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.horizontalGradient(
                            0.0f to Color(0xE0070709),
                            0.44f to Color(0x85070709),
                            0.76f to Color(0x0F070709),
                            1.0f to Color.Transparent,
                        ),
                    ),
            )
        }

        // Bottom 5-stop smooth obsidian merge
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0.0f to Color.Transparent,
                        0.42f to Color(0x14070709),
                        0.68f to Color(0x88070709),
                        0.88f to Color(0xE0070709),
                        1.0f to MobileTokens.Bg,
                    ),
                ),
        )

        // Floating top bar (Brand + Offline Cache button + Active Server switcher pill)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = statusTop + 8.dp, start = horizontalPad, end = horizontalPad),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            if (isTablet) {
                Spacer(Modifier.width(1.dp))
            } else {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(9.dp),
                ) {
                    FramaBrandLogoMark(size = 30.dp)
                    Text(
                        text = "Frama",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = MobileTokens.TextPrimary,
                        style = TextStyle(
                            shadow = Shadow(color = Color(0xCC000000), blurRadius = 8f),
                        ),
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // Offline downloads entry (48dp touch area)
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clickable(onClick = onOpenOfflineManager)
                        .testTag("btn_home_offline")
                        .clearAndSetSemantics {
                            role = Role.Button
                            contentDescription = "离线缓存管理，当前 $offlineCount 项"
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(Color(0xD10E0E14))
                            .border(1.dp, MobileTokens.Hairline, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        MobileVectorIcon(MobileIcon.DOWNLOAD, MobileTokens.TextPrimary, size = 17.dp)
                    }
                    if (offlineCount > 0) {
                        val badgeLabel = if (offlineCount > 99) "99+" else offlineCount.toString()
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(top = 2.dp, end = 2.dp)
                                .height(18.dp)
                                .defaultMinSize(minWidth = 18.dp)
                                .clip(CircleShape)
                                .background(MobileTokens.AccentGold)
                                .border(1.5.dp, MobileTokens.Bg, CircleShape)
                                .padding(horizontal = if (badgeLabel.length == 1) 0.dp else 4.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = badgeLabel,
                                color = MobileTokens.CtaText,
                                fontSize = 10.sp,
                                lineHeight = 11.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                            )
                        }
                    }
                }

                // Active server switcher capsule (48dp touch height)
                Box(
                    modifier = Modifier
                        .defaultMinSize(minHeight = MobileTokens.MinTouchTarget)
                        .clickable(onClick = onOpenServerSwitcher)
                        .testTag("btn_server_capsule")
                        .clearAndSetSemantics {
                            role = Role.Button
                            contentDescription = "切换服务器，当前 ${server?.name ?: "未连接"}"
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Row(
                        modifier = Modifier
                            .height(36.dp)
                            .widthIn(max = if (isTablet) 240.dp else 196.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(Color(0xD10E0E14))
                            .border(1.dp, MobileTokens.Hairline, RoundedCornerShape(999.dp))
                            .padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(serverColor),
                        )
                        Text(
                            text = server?.name ?: "添加服务器",
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = MobileTokens.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        MobileVectorIcon(MobileIcon.CHEVRON_DOWN, MobileTokens.TextSecondary, size = 14.dp)
                    }
                }
            }
        }

        // Bottom hero info & primary CTA
        if (hero != null) {
            Column(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .padding(horizontal = horizontalPad, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    hero.rating?.takeIf { it > 0f }?.let { r ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            MobileVectorIcon(MobileIcon.STAR, MobileTokens.AccentGold, size = 13.dp)
                            Text(
                                text = String.format(Locale.US, "%.1f", r),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                color = MobileTokens.AccentGold,
                            )
                        }
                    }
                    hero.year?.let { y ->
                        Text(text = y.toString(), fontSize = 12.5.sp, color = MobileTokens.TextSecondary)
                    }
                    if (!hero.subtitle.isNullOrBlank()) {
                        MobileSpecPill(text = hero.subtitle!!)
                    }
                }

                Text(
                    text = hero.title,
                    fontSize = if (isTablet) 28.sp else 24.sp,
                    lineHeight = if (isTablet) 34.sp else 30.sp,
                    fontWeight = FontWeight.Bold,
                    color = MobileTokens.TextPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(
                        shadow = Shadow(color = Color(0xCC000000), blurRadius = 10f),
                    ),
                )

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val ctaLabel = if (hero.resumePositionMs > 5_000L) {
                        "继续播放 · ${formatMobileTimeMs(hero.resumePositionMs)}"
                    } else {
                        "立即播放"
                    }
                    MobilePrimaryCtaButton(
                        text = ctaLabel,
                        icon = MobileIcon.PLAY,
                        onClick = { onQuickPlay(hero.id, hero.itemType) },
                        modifier = Modifier.testTag("btn_hero_play"),
                    )
                    MobileTonalButton(
                        text = "详情",
                        icon = MobileIcon.INFO,
                        onClick = { onOpenDetail(hero.id) },
                        modifier = Modifier.testTag("btn_hero_detail"),
                    )
                }

                if (heroes.size > 1) {
                    Row(
                        modifier = Modifier.offset(x = (-8).dp),
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        repeat(heroes.size) { idx ->
                            val selected = idx == pagerState.currentPage
                            Box(
                                modifier = Modifier
                                    .defaultMinSize(
                                        minWidth = MobileTokens.MinTouchTarget,
                                        minHeight = MobileTokens.MinTouchTarget,
                                    )
                                    .clickable(role = Role.Button) {
                                        pagerScope.launch { pagerState.animateScrollToPage(idx) }
                                    }
                                    .semantics { contentDescription = "切换到第 ${idx + 1} 张推荐海报" },
                                contentAlignment = Alignment.Center,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .height(4.dp)
                                        .width(if (selected) 32.dp else 18.dp)
                                        .clip(RoundedCornerShape(99.dp))
                                        .background(if (selected) MobileTokens.TextPrimary else Color(0x55FFFFFF)),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionHeaderRow(
    title: String,
    trailingText: String? = null,
    actionLabel: String? = null,
    onActionClick: (() -> Unit)? = null,
    horizontalPad: androidx.compose.ui.unit.Dp,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = horizontalPad, end = horizontalPad, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            color = MobileTokens.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (actionLabel != null && onActionClick != null) {
            Row(
                modifier = Modifier
                    .defaultMinSize(
                        minWidth = MobileTokens.MinTouchTarget,
                        minHeight = MobileTokens.MinTouchTarget,
                    )
                    .clickable(role = Role.Button, onClick = onActionClick)
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(text = actionLabel, fontSize = 13.sp, color = MobileTokens.TextSecondary)
                MobileVectorIcon(MobileIcon.CHEVRON_RIGHT, MobileTokens.TextSecondary, size = 15.dp)
            }
        } else if (!trailingText.isNullOrBlank()) {
            Text(text = trailingText, fontSize = 12.sp, color = MobileTokens.TextMuted)
        }
    }
}

@Composable
private fun PosterShelfSection(
    title: String,
    items: List<MediaCard>,
    isTablet: Boolean,
    horizontalPad: androidx.compose.ui.unit.Dp,
    actionLabel: String? = null,
    onActionClick: (() -> Unit)? = null,
    onOpenDetail: (String) -> Unit,
) {
    Column(modifier = Modifier.padding(top = 20.dp)) {
        SectionHeaderRow(
            title = title,
            actionLabel = actionLabel,
            onActionClick = onActionClick,
            horizontalPad = horizontalPad,
        )
        if (isTablet) {
            // Exact 5-column poster width aligned with Library grid, yet scrollable when > 5 items exist
            androidx.compose.foundation.layout.BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val cols = MobileTokens.TabletPosterColumns
                val gap = 12.dp
                val cardWidth = ((maxWidth - horizontalPad * 2 - gap * (cols - 1)) / cols).coerceAtLeast(112.dp)
                LazyRow(
                    contentPadding = PaddingValues(horizontal = horizontalPad),
                    horizontalArrangement = Arrangement.spacedBy(gap),
                ) {
                    items(items, key = { "shelf_${title}_${it.id}" }) { card ->
                        MobilePosterCard(
                            item = card,
                            onClick = { onOpenDetail(card.id) },
                            modifier = Modifier.width(cardWidth),
                        )
                    }
                }
            }
        } else {
            LazyRow(
                contentPadding = PaddingValues(horizontal = horizontalPad),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(items, key = { "shelf_${title}_${it.id}" }) { card ->
                    MobilePosterCard(
                        item = card,
                        onClick = { onOpenDetail(card.id) },
                        modifier = Modifier.width(112.dp),
                    )
                }
            }
        }
    }
}

// ======================== Library Screen (3-col Phone / 5-col Tablet) ========================

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun MobileLibraryScreen(
    uiState: MobileUiState,
    isTablet: Boolean,
    onSelectLibrary: (String) -> Unit,
    onSelectSort: (LibrarySortOption) -> Unit,
    onToggleUnplayed: () -> Unit,
    onToggleFavorites: () -> Unit,
    onSelectYearRange: (Int?, Int?) -> Unit,
    onSelectGenre: (String?) -> Unit,
    onResetFilters: () -> Unit = {},
    onLoadMore: () -> Unit,
    onRefresh: () -> Unit,
    onOpenOfflineManager: () -> Unit,
    onOpenDetail: (String) -> Unit,
) {
    val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBottom = WindowInsets.navigationBarsIgnoringVisibility.asPaddingValues().calculateBottomPadding()
    val layoutDir = LocalLayoutDirection.current
    val cutoutPad = WindowInsets.displayCutout.asPaddingValues()
    val horizontalPad = (if (isTablet) 28.dp else 16.dp) +
        maxOf(cutoutPad.calculateStartPadding(layoutDir), cutoutPad.calculateEndPadding(layoutDir))
    val screenW = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp
    val columns = when {
        isTablet || screenW >= 840 -> MobileTokens.TabletPosterColumns
        screenW >= 600 -> 4
        else -> MobileTokens.PhonePosterColumns
    }
    val libraries = uiState.homeData?.libraries.orEmpty()
    val gridState = rememberLazyGridState()
    val hasActiveFilters = (!uiState.kidsBorrowingPersonalServer && (uiState.libraryUnplayedOnly || uiState.libraryFavoritesOnly)) ||
        uiState.libraryMinYear != null ||
        uiState.libraryMaxYear != null ||
        uiState.librarySelectedGenre != null

    val shouldLoadMore by remember(uiState.libraryItems.size, uiState.libraryTotalCount, uiState.libraryLoading) {
        derivedStateOf {
            val lastVisible = gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            !uiState.libraryLoading &&
                uiState.libraryItems.isNotEmpty() &&
                uiState.libraryItems.size < uiState.libraryTotalCount &&
                lastVisible >= uiState.libraryItems.size - 8
        }
    }
    LaunchedEffect(shouldLoadMore) {
        if (shouldLoadMore) onLoadMore()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MobileTokens.Bg)
            .padding(top = statusTop + if (isTablet) 14.dp else 10.dp)
            .testTag("screen_library"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = horizontalPad),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column {
                Text(
                    text = "片库",
                    style = MaterialTheme.typography.headlineMedium,
                    color = MobileTokens.TextPrimary,
                )
                val sub = buildString {
                    append(uiState.activeServer?.name ?: "未连接")
                    if (uiState.libraryTotalCount > 0) append(" · 共 ${uiState.libraryTotalCount} 部")
                }
                Text(text = sub, fontSize = 12.5.sp, color = MobileTokens.TextMuted)
            }
            if (hasActiveFilters) {
                FilterChipButton(
                    label = "重置筛选",
                    selected = true,
                    accentGold = true,
                    onClick = onResetFilters,
                )
            }
        }

        if (libraries.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = horizontalPad),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (libraries.size > 1 || uiState.selectedLibraryId == MobileAppStateHolder.ALL_LIBRARIES_SENTINEL) {
                    val allSelected = uiState.selectedLibraryId == MobileAppStateHolder.ALL_LIBRARIES_SENTINEL
                    FilterChipButton(
                        label = "全部",
                        selected = allSelected,
                        onClick = { onSelectLibrary(MobileAppStateHolder.ALL_LIBRARIES_SENTINEL) },
                    )
                }
                libraries.forEach { lib ->
                    val selected = lib.id == uiState.selectedLibraryId
                    FilterChipButton(
                        label = lib.name,
                        selected = selected,
                        onClick = { onSelectLibrary(lib.id) },
                    )
                }
            }
        }

        // Row 1: Sort & watch-state filter (hides parent watched/favorite filters in borrowed Kids Mode)
        Spacer(Modifier.height(4.dp))
        val sortScrollState = rememberScrollState()
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min)
                .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
                .drawWithContent {
                    drawContent()
                    if (sortScrollState.canScrollForward) {
                        drawRect(
                            brush = Brush.horizontalGradient(
                                0.0f to Color.Black,
                                0.88f to Color.Black,
                                1.0f to Color.Transparent,
                            ),
                            blendMode = BlendMode.DstIn,
                        )
                    }
                },
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(sortScrollState)
                    .padding(start = horizontalPad, end = horizontalPad + 24.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LibrarySortOption.entries.forEach { sort ->
                    val isSelected = uiState.librarySort == sort
                    val sortText = if (isSelected) {
                        "${sort.label}${if (uiState.librarySortAscending) " ↑" else " ↓"}"
                    } else {
                        sort.label
                    }
                    FilterChipButton(
                        label = sortText,
                        selected = isSelected,
                        accentGold = true,
                        onClick = { onSelectSort(sort) },
                    )
                }
                if (!uiState.kidsBorrowingPersonalServer && uiState.capabilities.supportsUnplayedFilter) {
                    FilterChipButton(
                        label = "仅看未播",
                        selected = uiState.libraryUnplayedOnly,
                        accentGold = true,
                        onClick = onToggleUnplayed,
                    )
                }
                if (!uiState.kidsBorrowingPersonalServer && uiState.capabilities.supportsFavoriteFilter) {
                    FilterChipButton(
                        label = "仅看收藏",
                        selected = uiState.libraryFavoritesOnly,
                        accentGold = true,
                        onClick = onToggleFavorites,
                    )
                }
            }
        }

        // Row 2: Immediately discoverable Year & Genre chips (eliminates burying genres 3 screens off-screen on phone)
        if (uiState.capabilities.supportsYearFilter || uiState.libraryAvailableGenres.isNotEmpty()) {
            val facetScrollState = rememberScrollState()
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min)
                    .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
                    .drawWithContent {
                        drawContent()
                        if (facetScrollState.canScrollForward) {
                            drawRect(
                                brush = Brush.horizontalGradient(
                                    0.0f to Color.Black,
                                    0.88f to Color.Black,
                                    1.0f to Color.Transparent,
                                ),
                                blendMode = BlendMode.DstIn,
                            )
                        }
                    },
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(facetScrollState)
                        .padding(start = horizontalPad, end = horizontalPad + 24.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (uiState.capabilities.supportsYearFilter) {
                        val recentYearSelected = uiState.libraryMinYear == 2020 && uiState.libraryMaxYear == null
                        val decade2010Selected = uiState.libraryMinYear == 2010 && uiState.libraryMaxYear == 2019
                        val classicSelected = uiState.libraryMinYear == null && uiState.libraryMaxYear == 2009
                        FilterChipButton(
                            label = "2020+",
                            selected = recentYearSelected,
                            accentGold = true,
                            onClick = { onSelectYearRange(if (recentYearSelected) null else 2020, null) },
                        )
                        FilterChipButton(
                            label = "2010年代",
                            selected = decade2010Selected,
                            accentGold = true,
                            onClick = {
                                if (decade2010Selected) onSelectYearRange(null, null) else onSelectYearRange(2010, 2019)
                            },
                        )
                        FilterChipButton(
                            label = "2009及更早",
                            selected = classicSelected,
                            accentGold = true,
                            onClick = {
                                if (classicSelected) onSelectYearRange(null, null) else onSelectYearRange(null, 2009)
                            },
                        )
                    }
                    if (uiState.capabilities.supportsYearFilter && uiState.libraryAvailableGenres.isNotEmpty()) {
                        Box(
                            modifier = Modifier
                                .width(1.dp)
                                .height(18.dp)
                                .background(MobileTokens.Hairline),
                        )
                    }
                    uiState.libraryAvailableGenres.forEach { genre ->
                        val selectedGenre = uiState.librarySelectedGenre == genre
                        FilterChipButton(
                            label = genre,
                            selected = selectedGenre,
                            accentGold = true,
                            onClick = { onSelectGenre(if (selectedGenre) null else genre) },
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))

        when {
            uiState.libraryLoading && uiState.libraryItems.isEmpty() -> {
                Column(
                    modifier = Modifier.padding(horizontal = horizontalPad, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    MobileStaticPosterSkeletonRow(count = columns)
                    MobileStaticPosterSkeletonRow(count = columns)
                }
            }

            uiState.libraryError != null && uiState.libraryItems.isEmpty() -> {
                MobileEmptyState(
                    icon = MobileIcon.WARNING,
                    title = "加载片库失败",
                    description = uiState.libraryError,
                    actionText = "重新加载",
                    onAction = onRefresh,
                    secondaryActionText = "查看离线缓存",
                    onSecondaryAction = onOpenOfflineManager,
                )
            }

            uiState.activeServer == null -> {
                MobileEmptyState(
                    icon = if (uiState.kidsModeActive) MobileIcon.SHIELD else MobileIcon.SERVER,
                    title = if (uiState.kidsModeActive) "儿童空间尚未配置片库" else "尚未连接媒体服务器",
                    description = if (uiState.kidsModeActive) {
                        "请先在「首页」授权主空间儿童片库，或添加独立儿童账号服务器。"
                    } else {
                        "请先在「首页」添加媒体服务器后再浏览片库。"
                    },
                )
            }

            uiState.libraryItems.isEmpty() -> {
                MobileEmptyState(
                    icon = MobileIcon.LIBRARY,
                    title = "当前筛选下暂无影片",
                    description = "可尝试切换媒体库或关闭「仅看未播 / 仅看收藏」筛选条件。",
                )
            }

            else -> {
                PullToRefreshBox(
                    isRefreshing = uiState.libraryLoading && uiState.libraryItems.isNotEmpty(),
                    onRefresh = onRefresh,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    LazyVerticalGrid(
                        state = gridState,
                        columns = GridCells.Fixed(columns),
                        contentPadding = PaddingValues(
                            start = horizontalPad,
                            end = horizontalPad,
                            top = 6.dp,
                            bottom = if (isTablet) navBottom + 32.dp else 28.dp,
                        ),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        items(uiState.libraryItems, key = { it.id }) { card ->
                            MobilePosterCard(
                                item = card,
                                onClick = { onOpenDetail(card.id) },
                            )
                        }
                        if (uiState.libraryLoading) {
                            item(span = { GridItemSpan(columns) }) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 12.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text("正在加载更多…", fontSize = 12.5.sp, color = MobileTokens.TextMuted)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FilterChipButton(
    label: String,
    selected: Boolean,
    accentGold: Boolean = false,
    onClick: () -> Unit,
) {
    val bg = when {
        selected && accentGold -> Color(0x26F5C542)
        selected -> Color(0xFFF4F4F8)
        else -> MobileTokens.Surface
    }
    val border = when {
        selected && accentGold -> Color(0x73F5C542)
        selected -> Color(0xFFF4F4F8)
        else -> MobileTokens.HairlineSubtle
    }
    val textColor = when {
        selected && accentGold -> MobileTokens.AccentGold
        selected -> Color(0xFF08080A)
        else -> MobileTokens.TextSecondary
    }
    Box(
        modifier = Modifier
            .defaultMinSize(
                minWidth = MobileTokens.MinTouchTarget,
                minHeight = MobileTokens.MinTouchTarget,
            )
            .clickable(onClick = onClick)
            .semantics {
                role = Role.Tab
                this.selected = selected
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .height(34.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(bg)
                .border(1.dp, border, RoundedCornerShape(999.dp))
                .padding(horizontal = 14.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                fontSize = 12.5.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = textColor,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun RecentSearchActionChip(
    label: String,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .defaultMinSize(
                minWidth = MobileTokens.MinTouchTarget,
                minHeight = MobileTokens.MinTouchTarget,
            )
            .clickable(onClick = onClick)
            .clearAndSetSemantics {
                role = Role.Button
                contentDescription = "搜索历史：$label"
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .height(34.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(MobileTokens.Surface)
                .border(1.dp, MobileTokens.HairlineSubtle, RoundedCornerShape(999.dp))
                .padding(horizontal = 14.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
                color = MobileTokens.TextSecondary,
                maxLines = 1,
            )
        }
    }
}

// ======================== Search Screen ========================

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MobileSearchScreen(
    uiState: MobileUiState,
    isTablet: Boolean,
    onQueryChange: (String) -> Unit,
    onCommitSearch: (String) -> Unit,
    onClearRecent: () -> Unit,
    onOpenDetail: (String) -> Unit,
) {
    val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBottom = WindowInsets.navigationBarsIgnoringVisibility.asPaddingValues().calculateBottomPadding()
    val layoutDir = LocalLayoutDirection.current
    val cutoutPad = WindowInsets.displayCutout.asPaddingValues()
    val horizontalPad = (if (isTablet) 28.dp else 16.dp) +
        maxOf(cutoutPad.calculateStartPadding(layoutDir), cutoutPad.calculateEndPadding(layoutDir))
    val searchScreenW = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp
    val columns = when {
        isTablet || searchScreenW >= 840 -> MobileTokens.TabletPosterColumns
        searchScreenW >= 600 -> 4
        else -> MobileTokens.PhonePosterColumns
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MobileTokens.Bg)
            .padding(top = statusTop + if (isTablet) 14.dp else 12.dp, start = horizontalPad, end = horizontalPad)
            .testTag("screen_search"),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "搜索片库",
                style = MaterialTheme.typography.headlineMedium,
                color = MobileTokens.TextPrimary,
            )
            Text(
                text = buildString {
                    append(uiState.activeServer?.name ?: "")
                    if (uiState.kidsModeActive) append(" · 儿童模式")
                },
                fontSize = 12.sp,
                color = MobileTokens.TextMuted,
            )
        }

        Spacer(Modifier.height(14.dp))

        // Pill search input (>= 48dp height)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(MobileTokens.SurfaceElevated)
                .border(1.dp, MobileTokens.Hairline, RoundedCornerShape(999.dp))
                .padding(start = 16.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MobileVectorIcon(MobileIcon.SEARCH, MobileTokens.TextSecondary, size = 18.dp)
            Spacer(Modifier.width(10.dp))
            Box(modifier = Modifier.weight(1f)) {
                if (uiState.searchQuery.isEmpty()) {
                    Text(
                        text = if (uiState.kidsModeActive && uiState.kidsBorrowingPersonalServer) {
                            "在已授权儿童片库中搜索片名"
                        } else {
                            "输入片名、剧集名或演员关键词"
                        },
                        color = MobileTokens.TextMuted,
                        fontSize = 14.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicTextField(
                    value = uiState.searchQuery,
                    onValueChange = onQueryChange,
                    singleLine = true,
                    textStyle = TextStyle(color = MobileTokens.TextPrimary, fontSize = 14.5.sp),
                    cursorBrush = SolidColor(MobileTokens.AccentGold),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { onCommitSearch(uiState.searchQuery) }),
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = "搜索影片、剧集或演员" }
                        .testTag("input_search"),
                )
            }
            if (uiState.searchQuery.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(role = Role.Button) { onQueryChange("") }
                        .semantics { contentDescription = "清空搜索词" },
                    contentAlignment = Alignment.Center,
                ) {
                    MobileVectorIcon(MobileIcon.CLOSE, MobileTokens.TextSecondary, size = 16.dp)
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        when {
            uiState.activeServer == null -> {
                MobileEmptyState(
                    icon = if (uiState.kidsModeActive) MobileIcon.SHIELD else MobileIcon.SERVER,
                    title = if (uiState.kidsModeActive) "儿童空间尚未配置片库" else "尚未连接媒体服务器",
                    description = if (uiState.kidsModeActive) {
                        "请先在「首页」授权主空间儿童片库或绑定独立儿童服务器后，即可安全检索内容。"
                    } else {
                        "请先在「首页」添加媒体服务器后再使用片库搜索。"
                    },
                )
            }

            uiState.searchQuery.isBlank() -> {
                if (uiState.recentSearches.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("最近搜索", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = MobileTokens.TextSecondary)
                        Box(
                            modifier = Modifier
                                .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                .clickable(role = Role.Button, onClick = onClearRecent),
                            contentAlignment = Alignment.CenterEnd,
                        ) {
                            Text("清空", fontSize = 12.5.sp, color = MobileTokens.TextMuted)
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        uiState.recentSearches.forEach { term ->
                            RecentSearchActionChip(
                                label = term,
                                onClick = { onCommitSearch(term) },
                            )
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                }
                MobileEmptyState(
                    icon = MobileIcon.SEARCH,
                    title = "输入关键词实时检索",
                    description = "搜索结果严格限定于当前服务器与当前空间（个人空间 / 儿童模式独立隔离）。",
                )
            }

            uiState.searchLoading -> {
                MobileStaticPosterSkeletonRow(count = columns)
            }

            uiState.searchError != null -> {
                MobileEmptyState(
                    icon = MobileIcon.WARNING,
                    title = "搜索失败",
                    description = uiState.searchError,
                )
            }

            uiState.searchResults.isEmpty() -> {
                MobileEmptyState(
                    icon = MobileIcon.SEARCH,
                    title = "未找到匹配影片",
                    description = "在当前片库中未找到与「${uiState.searchQuery}」相关的内容。",
                    actionText = "清空搜索词",
                    onAction = { onQueryChange("") },
                )
            }

            else -> {
                Text(
                    text = "找到 ${uiState.searchResults.size} 项结果",
                    fontSize = 12.5.sp,
                    color = MobileTokens.TextSecondary,
                    modifier = Modifier.padding(bottom = 10.dp),
                )
                LazyVerticalGrid(
                    columns = GridCells.Fixed(columns),
                    contentPadding = PaddingValues(bottom = if (isTablet) navBottom + 32.dp else 28.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    items(uiState.searchResults, key = { it.id }) { card ->
                        MobilePosterCard(
                            item = card,
                            onClick = { onOpenDetail(card.id) },
                        )
                    }
                }
            }
        }
    }
}
