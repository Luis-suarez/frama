package io.github.luissuarez.frama.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import io.github.luissuarez.frama.domain.HomeData
import io.github.luissuarez.frama.domain.MediaCard
import io.github.luissuarez.frama.domain.MediaLibraryView
import io.github.luissuarez.frama.ui.theme.FramaTokens
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val HomeRowPadding = PaddingValues(
    start = FramaTokens.OverscanHorizontal,
    top = 8.dp,
    end = FramaTokens.OverscanHorizontal + 28.dp,
    bottom = 8.dp,
)

private val HomeFallbackBackdropBrush = Brush.radialGradient(
    colors = listOf(Color(0xFF1B161B), FramaTokens.Background),
)

private val HomeLeftScrimBrush = Brush.horizontalGradient(
    0.0f to Color(0xF5070709),
    0.42f to Color(0xAE070709),
    0.72f to Color(0x28070709),
    1.0f to Color.Transparent,
)

private val HomeBottomScrimBrush = Brush.verticalGradient(
    0.0f to Color(0x45070709),
    0.36f to Color(0x10070709),
    0.64f to Color(0xA4070709),
    0.86f to Color(0xEE070709),
    1.0f to FramaTokens.Background,
)

/**
 * Persistent browse session memory for HomeOverviewScreen across Detail/Library navigation:
 * preserves each shelf's last focused index & scroll state so Up/Down row switching and Back return
 * never drift sideways or jump to the wrong card.
 */
@Stable
class HomeBrowseSessionState {
    var activeServerId: String? = null
    var lastFocusedRowKey: String? = null
    val rowFocusedIndices: MutableMap<String, Int> = mutableMapOf()
    val rowScrollPositions: MutableMap<String, Pair<Int, Int>> = mutableMapOf()

    fun resetIfServerChanged(serverId: String) {
        if (activeServerId != serverId) {
            activeServerId = serverId
            lastFocusedRowKey = null
            rowFocusedIndices.clear()
            rowScrollPositions.clear()
        }
    }
}

/**
 * Deterministic vertical shelf target index resolver preventing horizontal drift when moving
 * between heterogeneous TV rows (e.g., 288dp 16:9 Continue Watching cards <-> 138dp 2:3 Posters):
 * 1. If the target row was previously focused by the user, return its remembered index (clamped).
 * 2. Otherwise land cleanly on the target row's leftmost currently visible item (never skipping index 0).
 */
internal fun resolveVerticalRowTargetIndex(
    targetRowSize: Int,
    rememberedTargetIndex: Int?,
    targetFirstVisibleIndex: Int,
    sourceIsSameCardWidth: Boolean,
    sourceVisualColumnOffset: Int,
): Int {
    if (targetRowSize <= 0) return 0
    val lastIdx = targetRowSize - 1
    if (rememberedTargetIndex != null) {
        return rememberedTargetIndex.coerceIn(0, lastIdx)
    }
    if (sourceIsSameCardWidth && sourceVisualColumnOffset >= 0) {
        return (targetFirstVisibleIndex + sourceVisualColumnOffset).coerceIn(0, lastIdx)
    }
    return targetFirstVisibleIndex.coerceIn(0, lastIdx)
}

internal fun calculateVerticalShelfScrollDistance(
    offset: Float,
    size: Float,
    containerSize: Float,
    bottomSafeMargin: Float,
): Float {
    val effectiveBottom = (containerSize - bottomSafeMargin).coerceAtLeast(size)
    val trailingEdge = offset + size
    return when {
        offset < 0f -> offset
        trailingEdge > effectiveBottom -> trailingEdge - effectiveBottom
        else -> 0f
    }
}

internal fun calculateHorizontalShelfScrollDistance(
    offset: Float,
    size: Float,
    containerSize: Float,
    startSafeMargin: Float,
    endSafeMargin: Float,
): Float {
    val safeStart = startSafeMargin.coerceAtLeast(0f)
    val safeEnd = (containerSize - endSafeMargin.coerceAtLeast(0f)).coerceAtLeast(safeStart + size)
    val trailingEdge = offset + size
    return when {
        offset < safeStart && trailingEdge > safeEnd -> 0f
        offset < safeStart -> offset - safeStart
        trailingEdge > safeEnd -> trailingEdge - safeEnd
        else -> 0f
    }
}

@OptIn(ExperimentalFoundationApi::class)
internal fun createHorizontalShelfBringIntoViewSpec(
    startSafeMarginPx: Float,
    endSafeMarginPx: Float,
) = object : BringIntoViewSpec {
    @Deprecated("Override calculateScrollDistance", level = DeprecationLevel.HIDDEN)
    override val scrollAnimationSpec = tween<Float>(
        durationMillis = 175,
        easing = FastOutSlowInEasing,
    )

    override fun calculateScrollDistance(
        offset: Float,
        size: Float,
        containerSize: Float,
    ): Float = calculateHorizontalShelfScrollDistance(
        offset = offset,
        size = size,
        containerSize = containerSize,
        startSafeMargin = startSafeMarginPx,
        endSafeMargin = endSafeMarginPx,
    )
}

@OptIn(ExperimentalFoundationApi::class)
internal fun createVerticalShelfBringIntoViewSpec(bottomSafeMarginPx: Float) = object : BringIntoViewSpec {
    @Deprecated("Override calculateScrollDistance", level = DeprecationLevel.HIDDEN)
    override val scrollAnimationSpec = tween<Float>(
        durationMillis = 175,
        easing = FastOutSlowInEasing,
    )

    override fun calculateScrollDistance(
        offset: Float,
        size: Float,
        containerSize: Float,
    ): Float = calculateVerticalShelfScrollDistance(
        offset = offset,
        size = size,
        containerSize = containerSize,
        bottomSafeMargin = bottomSafeMarginPx,
    )
}

@OptIn(ExperimentalFoundationApi::class)
private val ZeroBringIntoViewSpec = object : BringIntoViewSpec {
    override fun calculateScrollDistance(
        offset: Float,
        size: Float,
        containerSize: Float,
    ): Float = 0f
}

@Stable
private class HomeSpotlightState(initial: MediaCard?) {
    var current by mutableStateOf(initial)
}

private enum class HomeShelfGeometry {
    WIDE_CONTINUE,
    VERTICAL_POSTER,
    LIBRARY_TILE,
}

internal const val HOME_VIEW_ALL_MIN_ITEMS = 8

internal fun shouldShowSectionViewAllCard(
    itemCount: Int,
    hasMatchingLibrary: Boolean,
): Boolean = hasMatchingLibrary && itemCount >= HOME_VIEW_ALL_MIN_ITEMS

private data class HomeShelfDescriptor(
    val key: String,
    val count: Int,
    val geometry: HomeShelfGeometry,
)

/**
 * Apple TV+ / Infuse cinema Home layout engineered for 60fps jitter-free TV D-pad browsing:
 * - Spotlight state is isolated inside [HomeSpotlightState]; moving focus left/right NEVER
 *   recomposes the LazyColumn or any poster shelf below.
 * - Deterministic cross-row Up/Down navigation via [HomeBrowseSessionState] eliminates
 *   horizontal focus drift between wide 16:9 Continue cards and 2:3 vertical posters.
 */
@Composable
fun HomeOverviewScreen(
    home: HomeData,
    listState: LazyListState = rememberLazyListState(),
    browseSession: HomeBrowseSessionState = remember { HomeBrowseSessionState() },
    firstShelfFocusRequester: FocusRequester? = null,
    onOpenLibrary: (MediaLibraryView) -> Unit,
    onOpenItem: (MediaCard) -> Unit,
    onQuickPlayItem: ((MediaCard) -> Unit)? = null,
) {
    browseSession.resetIfServerChanged(home.activeServer.id)

    val defaultSpotlight = remember(home) {
        home.resumeItems.firstOrNull()
            ?: home.favoriteItems.firstOrNull()
            ?: home.latestSections.firstOrNull()?.items?.firstOrNull()
    }
    val spotlightState = remember(home.activeServer.id) { HomeSpotlightState(defaultSpotlight) }

    LaunchedEffect(home) {
        val currentId = spotlightState.current?.id
        spotlightState.current = if (currentId != null) {
            home.resumeItems.firstOrNull { it.id == currentId }
                ?: home.favoriteItems.firstOrNull { it.id == currentId }
                ?: home.latestSections.asSequence().flatMap { it.items.asSequence() }.firstOrNull { it.id == currentId }
                ?: defaultSpotlight
        } else {
            defaultSpotlight
        }
    }

    val onFocusCard = remember(spotlightState) {
        { card: MediaCard ->
            if (spotlightState.current?.id != card.id) {
                spotlightState.current = card
            }
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(FramaTokens.Background),
    ) {
        // Calibrated responsive stage top-offset: leaves >= 316dp dock room on 540dp 1080p TVs
        // so 2:3 poster rows (171dp + 6dp + 17dp + 16dp pad + 26dp heading = 236dp) never clip or overflow.
        val shelvesTopPadding = (maxHeight * 0.415f).coerceIn(176.dp, 232.dp)
        HomeBackdropLayer(spotlightState = spotlightState)
        HomeStageMetaLayer(
            spotlightState = spotlightState,
            stageBottomOffset = shelvesTopPadding - 10.dp,
            supportsQuickPlay = onQuickPlayItem != null,
        )
        HomeShelvesLayer(
            home = home,
            listState = listState,
            browseSession = browseSession,
            shelvesTopPadding = shelvesTopPadding,
            firstShelfFocusRequester = firstShelfFocusRequester,
            onFocusCard = onFocusCard,
            onOpenLibrary = onOpenLibrary,
            onOpenItem = onOpenItem,
            onQuickPlayItem = onQuickPlayItem,
        )
    }
}

@Composable
private fun HomeBackdropLayer(spotlightState: HomeSpotlightState) {
    val hero = spotlightState.current
    val targetUrl = hero?.backdropUrl ?: hero?.posterUrl
    var settledUrl by remember { mutableStateOf(targetUrl) }

    LaunchedEffect(targetUrl) {
        if (settledUrl == null) {
            settledUrl = targetUrl
        } else if (targetUrl != settledUrl) {
            delay(220L)
            settledUrl = targetUrl
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .fillMaxHeight(0.62f),
    ) {
        Crossfade(
            targetState = settledUrl,
            animationSpec = tween(durationMillis = 260),
            label = "homeBackdrop",
        ) { imageUrl ->
            if (!imageUrl.isNullOrBlank()) {
                AsyncImage(
                    model = imageUrl,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(HomeFallbackBackdropBrush),
                )
            }
        }

        Box(modifier = Modifier.fillMaxSize().background(HomeLeftScrimBrush))
        Box(modifier = Modifier.fillMaxSize().background(HomeBottomScrimBrush))
    }
}

@Composable
private fun HomeStageMetaLayer(
    spotlightState: HomeSpotlightState,
    stageBottomOffset: androidx.compose.ui.unit.Dp,
    supportsQuickPlay: Boolean,
) {
    val hero = spotlightState.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = FramaTokens.OverscanHorizontal,
                end = FramaTokens.OverscanHorizontal,
                top = FramaTokens.TopBarInset,
            )
            .height((stageBottomOffset - FramaTokens.TopBarInset).coerceAtLeast(102.dp)),
        contentAlignment = Alignment.BottomStart,
    ) {
        if (hero != null) {
            Column(
                modifier = Modifier.fillMaxWidth(0.66f),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val heroEyebrow = hero.subtitle?.takeIf { it.isNotBlank() }
                    ?: localizeItemType(hero.itemType).takeIf { it.isNotBlank() }
                if (heroEyebrow != null) {
                    Text(
                        text = heroEyebrow,
                        style = MaterialTheme.typography.labelMedium,
                        color = FramaTokens.AccentGold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = hero.title,
                    style = MaterialTheme.typography.displaySmall,
                    color = FramaTokens.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    hero.rating?.takeIf { it > 0f }?.let { r ->
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(3.5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            FramaVectorIcon(
                                kind = FramaIconKind.STAR_FILLED,
                                tint = FramaTokens.AccentGold,
                                size = 12.5.dp,
                            )
                            Text(
                                text = formatRating(r),
                                style = MaterialTheme.typography.titleMedium,
                                color = FramaTokens.AccentGold,
                            )
                        }
                    }
                    hero.year?.takeIf { it > 0 }?.let { y ->
                        Text(
                            text = y.toString(),
                            style = MaterialTheme.typography.bodyLarge,
                            color = FramaTokens.TextPrimary.copy(alpha = 0.88f),
                        )
                    }
                    hero.durationMs?.takeIf { it > 0L }?.let { dur ->
                        Text(
                            text = formatDurationMs(dur),
                            style = MaterialTheme.typography.bodyLarge,
                            color = FramaTokens.TextSecondary,
                        )
                    }
                    if (hero.resumePositionMs > 0L) {
                        CinemaBadge(
                            text = "已看至 ${formatDurationMs(hero.resumePositionMs)}",
                            accent = true,
                        )
                        if (supportsQuickPlay) {
                            Text(
                                text = "按播放键直接续播",
                                style = MaterialTheme.typography.labelMedium,
                                color = FramaTokens.TextSecondary,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HomeShelvesLayer(
    home: HomeData,
    listState: LazyListState,
    browseSession: HomeBrowseSessionState,
    shelvesTopPadding: androidx.compose.ui.unit.Dp,
    firstShelfFocusRequester: FocusRequester?,
    onFocusCard: (MediaCard) -> Unit,
    onOpenLibrary: (MediaLibraryView) -> Unit,
    onOpenItem: (MediaCard) -> Unit,
    onQuickPlayItem: ((MediaCard) -> Unit)?,
) {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val horizontalScrollSpec = remember(density) {
        createHorizontalShelfBringIntoViewSpec(
            startSafeMarginPx = with(density) { FramaTokens.OverscanHorizontal.toPx() },
            endSafeMarginPx = with(density) { 64.dp.toPx() },
        )
    }

    val libraryById = remember(home.libraries) {
        home.libraries.associateBy { it.id }
    }

    val shelves = remember(home, libraryById) {
        buildList {
            if (home.resumeItems.isNotEmpty()) {
                add(HomeShelfDescriptor("resume", home.resumeItems.size, HomeShelfGeometry.WIDE_CONTINUE))
            }
            if (home.favoriteItems.isNotEmpty()) {
                add(HomeShelfDescriptor("favorites", home.favoriteItems.size, HomeShelfGeometry.VERTICAL_POSTER))
            }
            home.latestSections.forEach { sec ->
                if (sec.items.isNotEmpty()) {
                    val hasViewAll = shouldShowSectionViewAllCard(
                        itemCount = sec.items.size,
                        hasMatchingLibrary = libraryById[sec.id] != null,
                    )
                    val totalCards = sec.items.size + if (hasViewAll) 1 else 0
                    add(HomeShelfDescriptor("sec-${sec.id}", totalCards, HomeShelfGeometry.VERTICAL_POSTER))
                }
            }
            if (home.libraries.isNotEmpty()) {
                add(HomeShelfDescriptor("libraries", home.libraries.size, HomeShelfGeometry.LIBRARY_TILE))
            }
        }
    }

    // Track mounted card FocusRequesters & row LazyListStates for deterministic Up/Down row jumps.
    val rowListStates = remember(home.activeServer.id) { mutableMapOf<String, LazyListState>() }
    val cardRequesters = remember(home.activeServer.id) {
        mutableStateMapOf<Pair<String, Int>, FocusRequester>()
    }

    fun getOrCreateRowState(rowKey: String): LazyListState = rowListStates.getOrPut(rowKey) {
        val (idx, offset) = browseSession.rowScrollPositions[rowKey] ?: (0 to 0)
        LazyListState(firstVisibleItemIndex = idx, firstVisibleItemScrollOffset = offset)
    }

    fun saveRowScrollPositions() {
        rowListStates.forEach { (k, st) ->
            browseSession.rowScrollPositions[k] = st.firstVisibleItemIndex to st.firstVisibleItemScrollOffset
        }
    }

    DisposableEffect(home.activeServer.id) {
        onDispose { saveRowScrollPositions() }
    }

    fun moveVertically(currentRowKey: String, currentIdx: Int, deltaRow: Int): Boolean {
        val currentRowPos = shelves.indexOfFirst { it.key == currentRowKey }
        if (currentRowPos < 0) return false
        val targetRowPos = currentRowPos + deltaRow
        // Moving UP from top shelf lets Compose naturally hand focus to Top Navigation Pill.
        if (targetRowPos < 0) return false
        // Pressing DOWN on the very last shelf does not drift away.
        if (targetRowPos >= shelves.size) return true

        val sourceShelf = shelves[currentRowPos]
        val targetShelf = shelves[targetRowPos]
        val sourceListState = rowListStates[currentRowKey]
        val targetListState = rowListStates[targetShelf.key]

        val sourceFirstVisible = sourceListState?.firstVisibleItemIndex ?: 0
        val targetFirstVisible = targetListState?.firstVisibleItemIndex ?: 0
        val sourceVisualCol = (currentIdx - sourceFirstVisible).coerceAtLeast(0)

        val targetIdx = resolveVerticalRowTargetIndex(
            targetRowSize = targetShelf.count,
            rememberedTargetIndex = browseSession.rowFocusedIndices[targetShelf.key],
            targetFirstVisibleIndex = targetFirstVisible,
            sourceIsSameCardWidth = sourceShelf.geometry == targetShelf.geometry,
            sourceVisualColumnOffset = sourceVisualCol,
        )

        val directRequester = cardRequesters[targetShelf.key to targetIdx]
        val rowCurrentlyVisible = listState.layoutInfo.visibleItemsInfo.any { it.index == targetRowPos }

        // Netflix / Apple TV+ anchored shelf scrolling: ALWAYS dock the target row cleanly beneath the Hero
        // and verify focus transfer after layout frames so row 3+ never falls into an offscreen focus void.
        scope.launch {
            runCatching { listState.animateScrollToItem(index = targetRowPos, scrollOffset = 0) }
            if (targetListState != null &&
                targetIdx !in targetListState.layoutInfo.visibleItemsInfo.map { it.index }
            ) {
                runCatching { targetListState.scrollToItem(targetIdx) }
            }
            for (attempt in 0 until 8) {
                withFrameNanos { }
                val req = cardRequesters[targetShelf.key to targetIdx]
                    ?: cardRequesters[targetShelf.key to (targetListState?.firstVisibleItemIndex ?: 0)]
                    ?: cardRequesters[targetShelf.key to 0]
                if (req != null) {
                    val ok = runCatching { req.requestFocus() }.isSuccess
                    if (ok && browseSession.lastFocusedRowKey == targetShelf.key) break
                }
                delay(30L)
            }
        }
        // If target row & card are already visible in viewport, give immediate snappy visual feedback too.
        if (rowCurrentlyVisible && directRequester != null) {
            runCatching { directRequester.requestFocus() }
        }
        return true
    }

    // Restore exact focused shelf & card once per server/entry (never steals TopNav focus on silent refreshes).
    var initialFocusApplied by remember(home.activeServer.id) { mutableStateOf(false) }
    LaunchedEffect(home.activeServer.id, shelves.isNotEmpty(), cardRequesters.isNotEmpty()) {
        if (initialFocusApplied || shelves.isEmpty()) return@LaunchedEffect
        val targetRowKey = browseSession.lastFocusedRowKey
            ?.takeIf { key -> shelves.any { it.key == key } }
            ?: shelves.first().key
        val targetRowPos = shelves.indexOfFirst { it.key == targetRowKey }.coerceAtLeast(0)
        val targetShelf = shelves[targetRowPos]
        val targetIdx = (browseSession.rowFocusedIndices[targetRowKey] ?: 0)
            .coerceIn(0, (targetShelf.count - 1).coerceAtLeast(0))

        for (attempt in 0 until 6) {
            delay(if (attempt == 0) 35L else 45L)
            val direct = cardRequesters[targetRowKey to targetIdx] ?: cardRequesters[targetRowKey to 0]
            if (direct != null) {
                if (runCatching { direct.requestFocus() }.isSuccess) {
                    initialFocusApplied = true
                    return@LaunchedEffect
                }
            } else if (attempt == 1) {
                runCatching { listState.scrollToItem(targetRowPos) }
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(top = shelvesTopPadding)
            .clipToBounds(),
    ) {
        val topShelfKey = shelves.firstOrNull()?.key
        // Vertical shelf docking is 100% owned by moveVertically() -> animateScrollToItem(row, 0).
        // Using ZeroBringIntoViewSpec prevents immediate focus transitions on visible rows from
        // cancelling the top-dock scroll animation and leaving ghost captions from the previous shelf.
        CompositionLocalProvider(LocalBringIntoViewSpec provides ZeroBringIntoViewSpec) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                contentPadding = PaddingValues(top = 6.dp, bottom = 52.dp),
            ) {
                // Row 1: Continue Watching
                if (home.resumeItems.isNotEmpty()) {
                    item(key = "resume") {
                        val rowKey = "resume"
                        val rowState = getOrCreateRowState(rowKey)
                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            SectionHeading("继续观看")
                            CompositionLocalProvider(LocalBringIntoViewSpec provides horizontalScrollSpec) {
                                LazyRow(
                                    state = rowState,
                                    contentPadding = HomeRowPadding,
                                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                                ) {
                                    itemsIndexed(home.resumeItems, key = { _, it -> it.id }) { index, card ->
                                        val isTopEntry = rowKey == topShelfKey && index == 0
                                        val req = remember(rowKey, index, isTopEntry, firstShelfFocusRequester) {
                                            if (isTopEntry && firstShelfFocusRequester != null) {
                                                firstShelfFocusRequester
                                            } else {
                                                FocusRequester()
                                            }
                                        }
                                        DisposableEffect(rowKey, index, req) {
                                            cardRequesters[rowKey to index] = req
                                            onDispose {
                                                if (cardRequesters[rowKey to index] === req) {
                                                    cardRequesters.remove(rowKey to index)
                                                }
                                            }
                                        }
                                        CinemaContinueCard(
                                            card = card,
                                            showMetaSubline = false,
                                            focusRequester = req,
                                            onPlayKey = onQuickPlayItem?.let { cb ->
                                                {
                                                    browseSession.lastFocusedRowKey = rowKey
                                                    browseSession.rowFocusedIndices[rowKey] = index
                                                    saveRowScrollPositions()
                                                    cb(card)
                                                }
                                            },
                                            modifier = Modifier.onPreviewKeyEvent { ev ->
                                                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                                when (ev.key) {
                                                    Key.DirectionDown -> moveVertically(rowKey, index, 1)
                                                    Key.DirectionUp -> moveVertically(rowKey, index, -1)
                                                    Key.DirectionLeft -> index == 0
                                                    Key.DirectionRight -> index == home.resumeItems.lastIndex
                                                    else -> false
                                                }
                                            },
                                            onFocused = {
                                                browseSession.lastFocusedRowKey = rowKey
                                                browseSession.rowFocusedIndices[rowKey] = index
                                                onFocusCard(card)
                                            },
                                            onClick = {
                                                browseSession.lastFocusedRowKey = rowKey
                                                browseSession.rowFocusedIndices[rowKey] = index
                                                saveRowScrollPositions()
                                                onOpenItem(card)
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Row 2: Favorites
                if (home.favoriteItems.isNotEmpty()) {
                    item(key = "favorites") {
                        val rowKey = "favorites"
                        val rowState = getOrCreateRowState(rowKey)
                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            SectionHeading("我的收藏")
                            CompositionLocalProvider(LocalBringIntoViewSpec provides horizontalScrollSpec) {
                                LazyRow(
                                    state = rowState,
                                    contentPadding = HomeRowPadding,
                                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                                ) {
                                    itemsIndexed(home.favoriteItems, key = { _, it -> "fav-${it.id}" }) { index, card ->
                                        val isTopEntry = rowKey == topShelfKey && index == 0
                                        val req = remember(rowKey, index, isTopEntry, firstShelfFocusRequester) {
                                            if (isTopEntry && firstShelfFocusRequester != null) {
                                                firstShelfFocusRequester
                                            } else {
                                                FocusRequester()
                                            }
                                        }
                                        DisposableEffect(rowKey, index, req) {
                                            cardRequesters[rowKey to index] = req
                                            onDispose {
                                                if (cardRequesters[rowKey to index] === req) {
                                                    cardRequesters.remove(rowKey to index)
                                                }
                                            }
                                        }
                                        CinemaPosterCard(
                                            card = card,
                                            cardWidth = FramaTokens.HomePosterWidth,
                                            cardHeight = FramaTokens.HomePosterHeight,
                                            showMetaSubline = false,
                                            focusRequester = req,
                                            modifier = Modifier.onPreviewKeyEvent { ev ->
                                                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                                when (ev.key) {
                                                    Key.DirectionDown -> moveVertically(rowKey, index, 1)
                                                    Key.DirectionUp -> moveVertically(rowKey, index, -1)
                                                    Key.DirectionLeft -> index == 0
                                                    Key.DirectionRight -> index == home.favoriteItems.lastIndex
                                                    else -> false
                                                }
                                            },
                                            onFocused = {
                                                browseSession.lastFocusedRowKey = rowKey
                                                browseSession.rowFocusedIndices[rowKey] = index
                                                onFocusCard(card)
                                            },
                                            onClick = {
                                                browseSession.lastFocusedRowKey = rowKey
                                                browseSession.rowFocusedIndices[rowKey] = index
                                                saveRowScrollPositions()
                                                onOpenItem(card)
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Row 3..N: Latest / Popular poster shelves (+ seamless "View All" tail card to full library)
                itemsIndexed(home.latestSections, key = { _, it -> it.id }) { _, section ->
                    val rowKey = "sec-${section.id}"
                    val rowState = getOrCreateRowState(rowKey)
                    val matchedLib = libraryById[section.id]
                    val showViewAll = shouldShowSectionViewAllCard(
                        itemCount = section.items.size,
                        hasMatchingLibrary = matchedLib != null,
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        SectionHeading(section.title)
                        CompositionLocalProvider(LocalBringIntoViewSpec provides horizontalScrollSpec) {
                            LazyRow(
                                state = rowState,
                                contentPadding = HomeRowPadding,
                                horizontalArrangement = Arrangement.spacedBy(14.dp),
                            ) {
                                itemsIndexed(section.items, key = { _, it -> "${section.id}-${it.id}" }) { index, card ->
                                    val isTopEntry = rowKey == topShelfKey && index == 0
                                    val req = remember(rowKey, index, isTopEntry, firstShelfFocusRequester) {
                                        if (isTopEntry && firstShelfFocusRequester != null) {
                                            firstShelfFocusRequester
                                        } else {
                                            FocusRequester()
                                        }
                                    }
                                    DisposableEffect(rowKey, index, req) {
                                        cardRequesters[rowKey to index] = req
                                        onDispose {
                                            if (cardRequesters[rowKey to index] === req) {
                                                cardRequesters.remove(rowKey to index)
                                            }
                                        }
                                    }
                                    CinemaPosterCard(
                                        card = card,
                                        cardWidth = FramaTokens.HomePosterWidth,
                                        cardHeight = FramaTokens.HomePosterHeight,
                                        showMetaSubline = false,
                                        focusRequester = req,
                                        modifier = Modifier.onPreviewKeyEvent { ev ->
                                            if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                            when (ev.key) {
                                                Key.DirectionDown -> moveVertically(rowKey, index, 1)
                                                Key.DirectionUp -> moveVertically(rowKey, index, -1)
                                                Key.DirectionLeft -> index == 0
                                                Key.DirectionRight -> !showViewAll && index == section.items.lastIndex
                                                else -> false
                                            }
                                        },
                                        onFocused = {
                                            browseSession.lastFocusedRowKey = rowKey
                                            browseSession.rowFocusedIndices[rowKey] = index
                                            onFocusCard(card)
                                        },
                                        onClick = {
                                            browseSession.lastFocusedRowKey = rowKey
                                            browseSession.rowFocusedIndices[rowKey] = index
                                            saveRowScrollPositions()
                                            onOpenItem(card)
                                        },
                                    )
                                }

                                if (showViewAll && matchedLib != null) {
                                    item(key = "${section.id}-view-all") {
                                        val tailIdx = section.items.size
                                        val req = remember(rowKey, tailIdx) { FocusRequester() }
                                        DisposableEffect(rowKey, tailIdx, req) {
                                            cardRequesters[rowKey to tailIdx] = req
                                            onDispose {
                                                if (cardRequesters[rowKey to tailIdx] === req) {
                                                    cardRequesters.remove(rowKey to tailIdx)
                                                }
                                            }
                                        }
                                        HomeViewAllPosterCard(
                                            libraryName = matchedLib.name,
                                            focusRequester = req,
                                            modifier = Modifier.onPreviewKeyEvent { ev ->
                                                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                                when (ev.key) {
                                                    Key.DirectionDown -> moveVertically(rowKey, tailIdx, 1)
                                                    Key.DirectionUp -> moveVertically(rowKey, tailIdx, -1)
                                                    Key.DirectionRight -> true
                                                    else -> false
                                                }
                                            },
                                            onFocused = {
                                                browseSession.lastFocusedRowKey = rowKey
                                                browseSession.rowFocusedIndices[rowKey] = tailIdx
                                            },
                                            onClick = {
                                                browseSession.lastFocusedRowKey = rowKey
                                                browseSession.rowFocusedIndices[rowKey] = tailIdx
                                                saveRowScrollPositions()
                                                onOpenLibrary(matchedLib)
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Quick Library Strip at bottom
                if (home.libraries.isNotEmpty()) {
                    item(key = "libraries") {
                        val rowKey = "libraries"
                        val rowState = getOrCreateRowState(rowKey)
                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            SectionHeading("全部媒体库")
                            CompositionLocalProvider(LocalBringIntoViewSpec provides horizontalScrollSpec) {
                                LazyRow(
                                    state = rowState,
                                    contentPadding = HomeRowPadding,
                                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                                ) {
                                    itemsIndexed(home.libraries, key = { _, it -> it.id }) { index, lib ->
                                        val req = remember(rowKey, index) { FocusRequester() }
                                        DisposableEffect(rowKey, index, req) {
                                            cardRequesters[rowKey to index] = req
                                            onDispose {
                                                if (cardRequesters[rowKey to index] === req) {
                                                    cardRequesters.remove(rowKey to index)
                                                }
                                            }
                                        }
                                        CinemaLibraryCard(
                                            view = lib,
                                            focusRequester = req,
                                            modifier = Modifier.onPreviewKeyEvent { ev ->
                                                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                                when (ev.key) {
                                                    Key.DirectionDown -> moveVertically(rowKey, index, 1)
                                                    Key.DirectionUp -> moveVertically(rowKey, index, -1)
                                                    Key.DirectionLeft -> index == 0
                                                    Key.DirectionRight -> index == home.libraries.lastIndex
                                                    else -> false
                                                }
                                            },
                                            onFocused = {
                                                browseSession.lastFocusedRowKey = rowKey
                                                browseSession.rowFocusedIndices[rowKey] = index
                                            },
                                            onClick = {
                                                browseSession.lastFocusedRowKey = rowKey
                                                browseSession.rowFocusedIndices[rowKey] = index
                                                saveRowScrollPositions()
                                                onOpenLibrary(lib)
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                item(key = "bottom-spacer") {
                    Spacer(Modifier.height(22.dp))
                }
            }
        }
    }
}

@Composable
private fun HomeViewAllPosterCard(
    libraryName: String,
    focusRequester: FocusRequester,
    onFocused: () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    val scaleState = animateFloatAsState(
        targetValue = if (focused) FramaTokens.PosterFocusScale else 1.0f,
        animationSpec = tween(durationMillis = 100),
        label = "viewAllScale",
    )
    val shape = RoundedCornerShape(FramaTokens.CardCorner)
    val cardBrush = Brush.verticalGradient(
        colors = listOf(Color(0xFF1A1B24), Color(0xFF101117)),
    )

    Column(
        modifier = modifier.width(FramaTokens.HomePosterWidth),
        verticalArrangement = Arrangement.spacedBy(FramaTokens.PosterTitleGap),
    ) {
        Box(
            modifier = Modifier
                .width(FramaTokens.HomePosterWidth)
                .height(FramaTokens.HomePosterHeight)
                .graphicsLayer {
                    val s = scaleState.value
                    scaleX = s
                    scaleY = s
                }
                .cinemaDualRingFocusFrame(focused = focused)
                .clip(shape)
                .background(if (focused) FramaTokens.FocusFill else Color.Transparent)
                .then(if (!focused) Modifier.background(cardBrush) else Modifier)
                .focusRequester(focusRequester)
                .onFocusChanged {
                    focused = it.isFocused || it.hasFocus
                    if (focused) onFocused()
                }
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(horizontal = 10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(if (focused) Color(0x1808080A) else Color(0x18FFFFFF)),
                    contentAlignment = Alignment.Center,
                ) {
                    FramaVectorIcon(
                        kind = FramaIconKind.LIBRARY,
                        tint = if (focused) FramaTokens.OnFocusFill else FramaTokens.AccentGold,
                        size = 18.dp,
                    )
                }
                Text(
                    text = "查看全部",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = if (focused) FramaTokens.OnFocusFill else FramaTokens.TextPrimary,
                    maxLines = 1,
                )
                Text(
                    text = libraryName,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (focused) FramaTokens.OnFocusFill.copy(alpha = 0.68f) else FramaTokens.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.height(17.dp))
    }
}

@Composable
private fun SectionHeading(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.headlineSmall,
        color = FramaTokens.TextPrimary,
        modifier = Modifier.padding(horizontal = FramaTokens.OverscanHorizontal),
    )
}
