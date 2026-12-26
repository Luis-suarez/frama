package io.github.luissuarez.frama.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.luissuarez.frama.domain.BackendCapabilities
import io.github.luissuarez.frama.domain.EmbyRepository
import io.github.luissuarez.frama.domain.LibraryQuery
import io.github.luissuarez.frama.domain.MediaCard
import io.github.luissuarez.frama.domain.MediaLibraryView
import io.github.luissuarez.frama.domain.ServerKind
import io.github.luissuarez.frama.ui.theme.FramaTokens
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

enum class LibrarySortOption(
    val label: String,
    val sortBy: String,
    val defaultAscending: Boolean,
) {
    RECENT("最近入库", "DateCreated,SortName", false),
    RATING("最高评分", "CommunityRating,SortName", false),
    YEAR("上映年份", "ProductionYear,SortName", false),
    TITLE("片名", "SortName", true),
    LAST_PLAYED("最近观看", "DatePlayed,SortName", false),
}

enum class LibraryFilterOption(
    val label: String,
    val includeTypes: String?,
    val filters: String?,
    val icon: FramaIconKind? = null,
) {
    ALL("全部", null, null),
    UNWATCHED("未看", null, "IsUnplayed", FramaIconKind.UNWATCHED),
    FAVORITE("已收藏", null, "IsFavorite", FramaIconKind.STAR_FILLED),
    MOVIES("电影", "Movie", null),
    SERIES("剧集", "Series", null),
    BOXSET("合集", "BoxSet", null),
}

enum class LibraryYearBucket(
    val label: String,
    val minYear: Int?,
    val maxYear: Int?,
) {
    ALL("全部年代", null, null),
    RECENT_2024("2024+", 2024, null),
    ERA_2020S("2020-23", 2020, 2023),
    ERA_2010S("2010s", 2010, 2019),
    CLASSIC("经典", 1900, 2009),
}

private enum class LibraryPopoverMode {
    NONE,
    FILTER,
    SORT,
}

/**
 * Persistent browse session state per library so navigating to DetailScreen and pressing Back
 * restores exact loaded items, filters, scroll offset, and focused poster card with zero flicker.
 */
data class LibraryBrowseSessionState(
    val sortOption: LibrarySortOption = LibrarySortOption.RECENT,
    val sortAscending: Boolean = LibrarySortOption.RECENT.defaultAscending,
    val filterOption: LibraryFilterOption = LibraryFilterOption.ALL,
    val yearBucket: LibraryYearBucket = LibraryYearBucket.ALL,
    val items: List<MediaCard> = emptyList(),
    val totalCount: Int = 0,
    val firstVisibleItemIndex: Int = 0,
    val firstVisibleItemScrollOffset: Int = 0,
    val focusedItemId: String? = null,
    val focusedIndex: Int = 0,
) {
    val querySignature: String
        get() = "${sortOption.name}|$sortAscending|${filterOption.name}|${yearBucket.name}"
}

internal fun availableFiltersForLibrary(
    collectionType: String?,
    serverKind: ServerKind = ServerKind.EMBY,
): List<LibraryFilterOption> = availableFiltersForLibrary(
    collectionType = collectionType,
    capabilities = serverKind.defaultCapabilities(),
)

internal fun availableFiltersForLibrary(
    collectionType: String?,
    capabilities: BackendCapabilities,
): List<LibraryFilterOption> {
    val base = when (collectionType?.trim()?.lowercase()) {
        "movies" -> listOf(
            LibraryFilterOption.ALL,
            LibraryFilterOption.UNWATCHED,
            LibraryFilterOption.FAVORITE,
            LibraryFilterOption.BOXSET,
        )
        "tvshows" -> listOf(
            LibraryFilterOption.ALL,
            LibraryFilterOption.UNWATCHED,
            LibraryFilterOption.FAVORITE,
        )
        else -> LibraryFilterOption.entries
    }
    return base.filter { option ->
        when (option) {
            LibraryFilterOption.UNWATCHED -> capabilities.supportsUnplayedFilter
            LibraryFilterOption.FAVORITE -> capabilities.supportsFavoriteFilter
            LibraryFilterOption.BOXSET -> capabilities.supportsBoxsetFilter
            else -> true
        }
    }
}

internal fun buildLibraryQuery(
    parentId: String,
    startIndex: Int,
    sortOption: LibrarySortOption,
    sortAscending: Boolean,
    filterOption: LibraryFilterOption,
    yearBucket: LibraryYearBucket,
    collectionType: String? = null,
): LibraryQuery {
    val effectiveIncludeTypes = filterOption.includeTypes ?: when (collectionType?.trim()?.lowercase()) {
        "movies" -> "Movie"
        "tvshows" -> "Series"
        else -> null
    }
    return LibraryQuery(
        parentId = parentId,
        startIndex = startIndex,
        limit = FramaTokens.LibraryPageSize, // 36 = 6x6 full rows (zero orphan tail rows)
        sortBy = sortOption.sortBy,
        sortOrder = if (sortAscending) "Ascending" else "Descending",
        includeItemTypes = effectiveIncludeTypes,
        filters = filterOption.filters,
        minYear = yearBucket.minYear,
        maxYear = yearBucket.maxYear,
    )
}

/**
 * Isolated focus-position & focused-card tracker for [LibraryScreen] so moving D-pad Left/Right
 * across poster cards updates ONLY the compact header meta bar instead of recomposing the 6-column grid.
 */
@Stable
internal class LibraryFocusTracker(
    initialIndex: Int = 0,
    initialItemId: String? = null,
    initialCard: MediaCard? = null,
) {
    var focusedIndex by mutableStateOf(initialIndex)
    var focusedItemId: String? = initialItemId
    var focusedCard by mutableStateOf(initialCard)
    var gridHasFocus: Boolean = false
}

@Composable
private fun LibraryFocusHeaderMeta(
    focusTracker: LibraryFocusTracker,
    totalCount: Int,
    hasItems: Boolean,
    modifier: Modifier = Modifier,
) {
    val card = focusTracker.focusedCard
    val summary = buildList {
        if (totalCount > 0) {
            if (hasItems) {
                add("${(focusTracker.focusedIndex + 1).coerceIn(1, totalCount)}/$totalCount")
            } else {
                add("$totalCount 部")
            }
        }
        card?.year?.takeIf { it > 0 }?.let { add(it.toString()) }
        card?.itemType?.let { localizeItemType(it) }?.takeIf { it.isNotBlank() }?.let(::add)
        card?.rating?.takeIf { it > 0f }?.let { add("★ ${formatRating(it)}") }
    }.joinToString(" · ")
    Text(
        text = summary,
        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
        color = FramaTokens.TextSecondary,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}

internal fun shouldPrefetchNextLibraryPage(
    focusedIndex: Int,
    loadedCount: Int,
    totalCount: Int,
    loadingMore: Boolean,
    exhausted: Boolean = false,
    columns: Int = FramaTokens.PosterGridColumns,
): Boolean {
    if (loadingMore || exhausted || loadedCount <= 0 || loadedCount >= totalCount) return false
    return focusedIndex >= (loadedCount - columns * 2).coerceAtLeast(0)
}

internal fun resolveGridVerticalMoveIndex(
    currentIndex: Int,
    totalItems: Int,
    deltaRow: Int,
    columns: Int = FramaTokens.PosterGridColumns,
): Int? {
    if (totalItems <= 0 || currentIndex !in 0 until totalItems) return null
    val target = currentIndex + deltaRow * columns
    return when {
        target in 0 until totalItems -> target
        deltaRow > 0 && currentIndex / columns < (totalItems - 1) / columns -> totalItems - 1
        else -> null
    }
}

/**
 * Full-bleed 6-column Apple TV+ / Infuse style poster wall:
 * - Single minimalist header bar (<= 62dp) with crisp Filter & Sort popovers so posters own the screen.
 * - Guaranteed frame-verified initial focus & Detail Back position/focus restoration.
 * - Strict 6x6 full-row pagination (36 items/page) + silent near-bottom auto-prefetch.
 * - Deterministic column-locked D-pad Up/Down movement across visible & offscreen rows.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun LibraryScreen(
    library: MediaLibraryView,
    repository: EmbyRepository,
    serverKind: ServerKind = ServerKind.EMBY,
    savedSession: LibraryBrowseSessionState? = null,
    onSessionChanged: (LibraryBrowseSessionState) -> Unit = {},
    onRegisterBackHandler: ((() -> Boolean)?) -> Unit = {},
    onBack: () -> Unit,
    onOpenItem: (MediaCard) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val verticalGridScrollSpec = remember(density) {
        createVerticalShelfBringIntoViewSpec(with(density) { 42.dp.toPx() })
    }
    val capabilities = remember(repository, serverKind) {
        repository.getBackendCapabilities(serverKind)
    }
    val allowedFilters = remember(library.collectionType, capabilities) {
        availableFiltersForLibrary(library.collectionType, capabilities)
    }

    var sortOption by remember(library.id) {
        mutableStateOf(savedSession?.sortOption ?: LibrarySortOption.RECENT)
    }
    var sortAscending by remember(library.id) {
        mutableStateOf(savedSession?.sortAscending ?: LibrarySortOption.RECENT.defaultAscending)
    }
    var filterOption by remember(library.id) {
        val saved = savedSession?.filterOption
        mutableStateOf(if (saved != null && saved in allowedFilters) saved else LibraryFilterOption.ALL)
    }
    var yearBucket by remember(library.id) {
        mutableStateOf(savedSession?.yearBucket ?: LibraryYearBucket.ALL)
    }

    val initialSignature = remember(library.id) {
        "${sortOption.name}|$sortAscending|${filterOption.name}|${yearBucket.name}"
    }
    val hasWarmCache = savedSession != null &&
        savedSession.items.isNotEmpty() &&
        savedSession.querySignature == initialSignature

    var items by remember(library.id) {
        mutableStateOf(if (hasWarmCache) savedSession!!.items else emptyList())
    }
    var totalCount by remember(library.id) {
        mutableStateOf(if (hasWarmCache) savedSession!!.totalCount else 0)
    }
    var loading by remember(library.id) { mutableStateOf(!hasWarmCache) }
    var loadingMore by remember(library.id) { mutableStateOf(false) }
    var exhausted by remember(library.id) { mutableStateOf(false) }
    var errorMsg by remember(library.id) { mutableStateOf<String?>(null) }
    val focusTracker = remember(library.id) {
        val initialCard = if (hasWarmCache) {
            savedSession!!.focusedItemId?.let { id -> savedSession.items.firstOrNull { it.id == id } }
                ?: savedSession.items.firstOrNull()
        } else {
            null
        }
        LibraryFocusTracker(
            initialIndex = savedSession?.focusedIndex ?: 0,
            initialItemId = savedSession?.focusedItemId,
            initialCard = initialCard,
        )
    }
    var loadedSignature by remember(library.id) {
        mutableStateOf(if (hasWarmCache) initialSignature else "")
    }
    var popoverMode by remember(library.id) { mutableStateOf(LibraryPopoverMode.NONE) }
    var focusRestoreNonce by remember(library.id) { mutableStateOf(1) }
    var scrollToTopOnRestore by remember(library.id) { mutableStateOf(false) }
    var requestGeneration by remember(library.id) { mutableStateOf(0L) }
    var appendJob by remember(library.id) { mutableStateOf<Job?>(null) }

    val gridState = rememberLazyGridState(
        initialFirstVisibleItemIndex = if (hasWarmCache) savedSession!!.firstVisibleItemIndex else 0,
        initialFirstVisibleItemScrollOffset = if (hasWarmCache) savedSession!!.firstVisibleItemScrollOffset else 0,
    )
    val itemFocusRequesters = remember(library.id) { HashMap<Int, FocusRequester>() }
    val filterChipFocus = remember(library.id) { FocusRequester() }
    val sortChipFocus = remember(library.id) { FocusRequester() }
    val popoverFirstItemFocus = remember(library.id) { FocusRequester() }
    val emptyActionFocus = remember(library.id) { FocusRequester() }

    fun snapshotSession(): LibraryBrowseSessionState = LibraryBrowseSessionState(
        sortOption = sortOption,
        sortAscending = sortAscending,
        filterOption = filterOption,
        yearBucket = yearBucket,
        items = items,
        totalCount = totalCount,
        firstVisibleItemIndex = gridState.firstVisibleItemIndex,
        firstVisibleItemScrollOffset = gridState.firstVisibleItemScrollOffset,
        focusedItemId = focusTracker.focusedItemId,
        focusedIndex = focusTracker.focusedIndex,
    )

    fun focusTargetPosterCard() {
        val targetIdx = focusTracker.focusedItemId
            ?.let { id -> items.indexOfFirst { it.id == id }.takeIf { it >= 0 } }
            ?: focusTracker.focusedIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0))
        val req = itemFocusRequesters[targetIdx] ?: itemFocusRequesters[0]
        if (req != null) {
            runCatching { req.requestFocus() }
        } else {
            focusRestoreNonce += 1
        }
    }

    fun closePopover(restoreToGrid: Boolean = false) {
        val prev = popoverMode
        popoverMode = LibraryPopoverMode.NONE
        if (restoreToGrid) {
            focusTracker.gridHasFocus = false
            focusRestoreNonce += 1
        } else {
            scope.launch {
                withFrameNanos { }
                val target = if (prev == LibraryPopoverMode.SORT) sortChipFocus else filterChipFocus
                runCatching { target.requestFocus() }
            }
        }
    }

    DisposableEffect(library.id) {
        onRegisterBackHandler {
            if (popoverMode != LibraryPopoverMode.NONE) {
                closePopover(restoreToGrid = false)
                true
            } else {
                false
            }
        }
        onDispose {
            onRegisterBackHandler(null)
            appendJob?.cancel()
            onSessionChanged(snapshotSession())
        }
    }

    suspend fun fetchPage(startIndex: Int, append: Boolean, generation: Long) {
        if (append) {
            if (loadingMore || exhausted) return
            loadingMore = true
        } else {
            loading = true
            exhausted = false
            items = emptyList()
        }
        errorMsg = null
        val activeSig = "${sortOption.name}|$sortAscending|${filterOption.name}|${yearBucket.name}"
        val result = runCatching {
            repository.getLibraryItems(
                buildLibraryQuery(
                    parentId = library.id,
                    startIndex = startIndex,
                    sortOption = sortOption,
                    sortAscending = sortAscending,
                    filterOption = filterOption,
                    yearBucket = yearBucket,
                    collectionType = library.collectionType,
                ),
            )
        }
        if (generation != requestGeneration) return

        result.onSuccess { paged ->
            totalCount = paged.totalCount
            if (append) {
                val prevSize = items.size
                val merged = (items + paged.items).distinctBy { it.id }
                items = merged
                if (paged.items.isEmpty() || merged.size == prevSize) {
                    exhausted = true
                }
            } else {
                items = paged.items
                focusTracker.focusedIndex = 0
                focusTracker.focusedItemId = paged.items.firstOrNull()?.id
                focusTracker.focusedCard = paged.items.firstOrNull()
                exhausted = paged.items.isEmpty() || paged.items.size >= paged.totalCount
                scrollToTopOnRestore = true
                focusTracker.gridHasFocus = false
                focusRestoreNonce += 1
            }
            loadedSignature = activeSig
            loading = false
            loadingMore = false
            onSessionChanged(snapshotSession())
        }.onFailure { err ->
            errorMsg = err.message ?: "加载媒体库失败"
            loading = false
            loadingMore = false
        }
    }

    val currentSignature = "${sortOption.name}|$sortAscending|${filterOption.name}|${yearBucket.name}"
    LaunchedEffect(library.id, currentSignature) {
        if (loadedSignature != currentSignature) {
            appendJob?.cancel()
            appendJob = null
            loadingMore = false
            val nextGen = requestGeneration + 1L
            requestGeneration = nextGen
            fetchPage(startIndex = 0, append = false, generation = nextGen)
        }
    }

    // Frame-synchronized focus restoration (never self-cancels; verifies posterGridHasFocus actually became true).
    LaunchedEffect(library.id, loading, focusRestoreNonce, items.isEmpty()) {
        if (loading || popoverMode != LibraryPopoverMode.NONE) return@LaunchedEffect
        if (items.isEmpty()) {
            for (attempt in 0 until 6) {
                withFrameNanos { }
                if (runCatching { emptyActionFocus.requestFocus() }.isSuccess) break
                delay(25L)
            }
            return@LaunchedEffect
        }
        val shouldScrollTop = scrollToTopOnRestore
        scrollToTopOnRestore = false
        if (shouldScrollTop) {
            runCatching { gridState.scrollToItem(0, 0) }
        }
        val targetIdx = focusTracker.focusedItemId
            ?.let { id -> items.indexOfFirst { it.id == id }.takeIf { it >= 0 } }
            ?: focusTracker.focusedIndex.coerceIn(0, items.lastIndex)

        if (!shouldScrollTop && targetIdx !in gridState.layoutInfo.visibleItemsInfo.map { it.index }) {
            runCatching { gridState.scrollToItem(targetIdx) }
        }

        for (attempt in 0 until 12) {
            withFrameNanos { }
            if (focusTracker.gridHasFocus && attempt > 0) break
            val requester = itemFocusRequesters[targetIdx] ?: itemFocusRequesters[0]
            if (requester != null) {
                runCatching { requester.requestFocus() }
            }
            delay(30L)
            if (focusTracker.gridHasFocus) break
        }
    }

    // Move focus cleanly into Filter/Sort popover once opened.
    LaunchedEffect(popoverMode) {
        if (popoverMode != LibraryPopoverMode.NONE) {
            for (i in 0 until 6) {
                withFrameNanos { }
                val ok = runCatching { popoverFirstItemFocus.requestFocus() }.isSuccess
                if (ok) break
                delay(25L)
            }
        }
    }

    fun triggerAppendNextPage() {
        if (loading || loadingMore || exhausted || items.size >= totalCount) return
        val gen = requestGeneration
        appendJob?.cancel()
        appendJob = scope.launch {
            fetchPage(startIndex = items.size, append = true, generation = gen)
        }
    }

    val filterSummary = buildString {
        append(filterOption.label)
        if (yearBucket != LibraryYearBucket.ALL) {
            append(" · ")
            append(yearBucket.label)
        }
    }
    val hasActiveFilter = filterOption != LibraryFilterOption.ALL ||
        yearBucket != LibraryYearBucket.ALL ||
        sortOption != LibrarySortOption.RECENT ||
        sortAscending != LibrarySortOption.RECENT.defaultAscending

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onPreviewKeyEvent { ev ->
                if (popoverMode != LibraryPopoverMode.NONE &&
                    ev.type == KeyEventType.KeyDown &&
                    (ev.key == Key.Back || ev.key == Key.Escape)
                ) {
                    closePopover(restoreToGrid = false)
                    return@onPreviewKeyEvent true
                }
                false
            },
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = FramaTokens.OverscanVertical),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            // Single Minimalist Header Bar (<= 34dp content height; 3~4 clean pills max so long library names never overflow)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(34.dp)
                    .padding(horizontal = FramaTokens.OverscanHorizontal)
                    .onPreviewKeyEvent { ev ->
                        if (ev.type == KeyEventType.KeyDown && ev.key == Key.DirectionDown && items.isNotEmpty()) {
                            focusTargetPosterCard()
                            return@onPreviewKeyEvent true
                        }
                        false
                    },
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = library.name,
                        style = MaterialTheme.typography.headlineMedium,
                        color = FramaTokens.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 220.dp),
                    )
                    LibraryFocusHeaderMeta(
                        focusTracker = focusTracker,
                        totalCount = totalCount,
                        hasItems = items.isNotEmpty(),
                        modifier = Modifier.weight(1f),
                    )
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CinemaFocusableChip(
                        title = "筛选：$filterSummary",
                        icon = FramaIconKind.FILTER,
                        selected = filterOption != LibraryFilterOption.ALL || yearBucket != LibraryYearBucket.ALL,
                        compact = true,
                        modifier = Modifier.focusRequester(filterChipFocus),
                        onClick = { popoverMode = LibraryPopoverMode.FILTER },
                    )
                    CinemaFocusableChip(
                        title = sortOption.label,
                        icon = if (sortAscending) FramaIconKind.ARROW_UP else FramaIconKind.ARROW_DOWN,
                        selected = sortOption != LibrarySortOption.RECENT || sortAscending != LibrarySortOption.RECENT.defaultAscending,
                        compact = true,
                        modifier = Modifier.focusRequester(sortChipFocus),
                        onClick = { popoverMode = LibraryPopoverMode.SORT },
                    )
                    if (capabilities.supportsUnplayedFilter) {
                        CinemaFocusableChip(
                            title = "只看未看",
                            icon = FramaIconKind.UNWATCHED,
                            selected = filterOption == LibraryFilterOption.UNWATCHED,
                            compact = true,
                            onClick = {
                                filterOption = if (filterOption == LibraryFilterOption.UNWATCHED) {
                                    LibraryFilterOption.ALL
                                } else {
                                    LibraryFilterOption.UNWATCHED
                                }
                            },
                        )
                    }
                    if (hasActiveFilter) {
                        CinemaFocusableChip(
                            title = "重置",
                            icon = FramaIconKind.REFRESH,
                            compact = true,
                            onClick = {
                                filterOption = LibraryFilterOption.ALL
                                yearBucket = LibraryYearBucket.ALL
                                sortOption = LibrarySortOption.RECENT
                                sortAscending = LibrarySortOption.RECENT.defaultAscending
                            },
                        )
                    }
                }
            }

            if (errorMsg != null) {
                Row(
                    modifier = Modifier.padding(horizontal = FramaTokens.OverscanHorizontal),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(errorMsg.orEmpty(), color = FramaTokens.Error, style = MaterialTheme.typography.bodyLarge)
                    CinemaActionButton(
                        text = "重试",
                        primary = false,
                        onClick = {
                            val nextGen = requestGeneration + 1L
                            requestGeneration = nextGen
                            scope.launch { fetchPage(0, append = false, generation = nextGen) }
                        },
                    )
                }
            }

            when {
                loading -> PosterGridSkeleton()
                items.isEmpty() -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            Text(
                                text = "当前筛选条件下暂无影片",
                                style = MaterialTheme.typography.titleMedium,
                                color = FramaTokens.TextSecondary,
                            )
                            if (filterOption != LibraryFilterOption.ALL || yearBucket != LibraryYearBucket.ALL) {
                                CinemaActionButton(
                                    text = "清空筛选条件",
                                    primary = true,
                                    modifier = Modifier.focusRequester(emptyActionFocus),
                                    onClick = {
                                        filterOption = LibraryFilterOption.ALL
                                        yearBucket = LibraryYearBucket.ALL
                                    },
                                )
                            } else {
                                CinemaActionButton(
                                    text = "返回",
                                    primary = false,
                                    modifier = Modifier.focusRequester(emptyActionFocus),
                                    onClick = onBack,
                                )
                            }
                        }
                    }
                }
                else -> {
                    CompositionLocalProvider(LocalBringIntoViewSpec provides verticalGridScrollSpec) {
                    LazyVerticalGrid(
                        state = gridState,
                        columns = GridCells.Fixed(FramaTokens.LibraryGridColumns),
                        horizontalArrangement = Arrangement.spacedBy(FramaTokens.LibraryGridColumnGap),
                        verticalArrangement = Arrangement.spacedBy(FramaTokens.LibraryGridRowGap),
                        contentPadding = PaddingValues(
                            start = FramaTokens.OverscanHorizontal,
                            top = 6.dp,
                            end = FramaTokens.OverscanHorizontal,
                            bottom = 28.dp,
                        ),
                        modifier = Modifier
                            .fillMaxSize()
                            .onFocusChanged { focusTracker.gridHasFocus = it.hasFocus },
                    ) {
                        itemsIndexed(items, key = { _, it -> it.id }) { idx, card ->
                            val cardRequester = remember(library.id, idx) { FocusRequester() }
                            DisposableEffect(idx, cardRequester) {
                                itemFocusRequesters[idx] = cardRequester
                                onDispose {
                                    if (itemFocusRequesters[idx] === cardRequester) {
                                        itemFocusRequesters.remove(idx)
                                    }
                                }
                            }

                            CinemaPosterCard(
                                card = card,
                                fillWidth = true,
                                showMetaSubline = false,
                                focusRequester = cardRequester,
                                modifier = Modifier.onPreviewKeyEvent { keyEvent ->
                                    if (keyEvent.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                    when (keyEvent.key) {
                                        Key.DirectionDown -> {
                                            val nextIdx = resolveGridVerticalMoveIndex(
                                                currentIndex = idx,
                                                totalItems = items.size,
                                                deltaRow = 1,
                                            )
                                            if (nextIdx != null) {
                                                val targetReq = itemFocusRequesters[nextIdx]
                                                if (targetReq != null) {
                                                    runCatching { targetReq.requestFocus() }
                                                } else {
                                                    scope.launch {
                                                        runCatching { gridState.animateScrollToItem(nextIdx) }
                                                        withFrameNanos { }
                                                        delay(30L)
                                                        runCatching { itemFocusRequesters[nextIdx]?.requestFocus() }
                                                    }
                                                }
                                                return@onPreviewKeyEvent true
                                            }
                                            false
                                        }
                                        Key.DirectionUp -> {
                                            val prevIdx = resolveGridVerticalMoveIndex(
                                                currentIndex = idx,
                                                totalItems = items.size,
                                                deltaRow = -1,
                                            )
                                            if (prevIdx != null) {
                                                val targetReq = itemFocusRequesters[prevIdx]
                                                if (targetReq != null) {
                                                    runCatching { targetReq.requestFocus() }
                                                } else {
                                                    scope.launch {
                                                        runCatching { gridState.animateScrollToItem(prevIdx) }
                                                        withFrameNanos { }
                                                        delay(30L)
                                                        runCatching { itemFocusRequesters[prevIdx]?.requestFocus() }
                                                    }
                                                }
                                                return@onPreviewKeyEvent true
                                            }
                                            // Row 0 -> move up cleanly into the compact top filter/sort bar.
                                            runCatching { filterChipFocus.requestFocus() }
                                            true
                                        }
                                        Key.DirectionLeft -> idx % FramaTokens.PosterGridColumns == 0
                                        Key.DirectionRight ->
                                            idx % FramaTokens.PosterGridColumns == FramaTokens.PosterGridColumns - 1 ||
                                                idx == items.lastIndex
                                        else -> false
                                    }
                                },
                                onFocused = {
                                    focusTracker.gridHasFocus = true
                                    focusTracker.focusedIndex = idx
                                    focusTracker.focusedItemId = card.id
                                    focusTracker.focusedCard = card
                                    if (shouldPrefetchNextLibraryPage(idx, items.size, totalCount, loadingMore, exhausted)) {
                                        triggerAppendNextPage()
                                    }
                                },
                                onClick = {
                                    focusTracker.focusedIndex = idx
                                    focusTracker.focusedItemId = card.id
                                    focusTracker.focusedCard = card
                                    onSessionChanged(snapshotSession())
                                    onOpenItem(card)
                                },
                            )
                        }

                        if (items.size < totalCount && !exhausted) {
                            item(key = "load-more-footer", span = { GridItemSpan(maxLineSpan) }) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 12.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    CinemaActionButton(
                                        text = if (loadingMore) "正在加载更多…" else "加载更多 (${items.size}/$totalCount)",
                                        primary = false,
                                        enabled = !loadingMore,
                                        onClick = { triggerAppendNextPage() },
                                    )
                                }
                            }
                        }
                    }
                    }
                }
            }
        }

        // Compact Top-Right Floating Popover for Filter / Sort (clean cinema overlay, zero web-form clutter)
        if (popoverMode != LibraryPopoverMode.NONE) {
            val shape = RoundedCornerShape(FramaTokens.PanelCorner)
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0x66070709))
                    .onPreviewKeyEvent { ev ->
                        ev.type == KeyEventType.KeyDown &&
                            (ev.key == Key.DirectionLeft || ev.key == Key.DirectionRight)
                    },
            ) {
                Column(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = FramaTokens.TopBarInset, end = FramaTokens.OverscanHorizontal)
                        .width(244.dp)
                        .heightIn(max = 396.dp)
                        .clip(shape)
                        .background(FramaTokens.SurfaceOverlay)
                        .border(1.dp, FramaTokens.Hairline, shape)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (popoverMode == LibraryPopoverMode.FILTER) "筛选与年代" else "排序方式",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = FramaTokens.TextPrimary,
                        )
                        Text(
                            text = "返回关闭",
                            style = MaterialTheme.typography.labelMedium,
                            color = FramaTokens.TextSecondary,
                        )
                    }
                    Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(FramaTokens.HairlineSubtle))

                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (popoverMode == LibraryPopoverMode.FILTER) {
                            item(key = "pop-sec-status") {
                                Text("内容筛选", style = MaterialTheme.typography.labelMedium, color = FramaTokens.TextMuted)
                            }
                            allowedFilters.forEachIndexed { idx, opt ->
                                item(key = "pop-f-${opt.name}") {
                                    LibraryPopoverOptionRow(
                                        title = opt.label,
                                        selected = filterOption == opt,
                                        modifier = if (idx == 0) Modifier.focusRequester(popoverFirstItemFocus) else Modifier,
                                        onClick = {
                                            filterOption = opt
                                            closePopover(restoreToGrid = true)
                                        },
                                    )
                                }
                            }
                            item(key = "pop-sec-year") {
                                Spacer(Modifier.height(4.dp))
                                Text("上映年代", style = MaterialTheme.typography.labelMedium, color = FramaTokens.TextMuted)
                            }
                            LibraryYearBucket.entries.forEach { bucket ->
                                item(key = "pop-y-${bucket.name}") {
                                    LibraryPopoverOptionRow(
                                        title = bucket.label,
                                        selected = yearBucket == bucket,
                                        onClick = {
                                            yearBucket = bucket
                                            closePopover(restoreToGrid = true)
                                        },
                                    )
                                }
                            }
                        } else {
                            LibrarySortOption.entries.forEachIndexed { idx, opt ->
                                item(key = "pop-s-${opt.name}") {
                                    val isSel = sortOption == opt
                                    LibraryPopoverOptionRow(
                                        title = opt.label,
                                        subtitle = if (isSel) (if (sortAscending) "当前升序" else "当前降序") else null,
                                        selected = isSel,
                                        modifier = if (idx == 0) Modifier.focusRequester(popoverFirstItemFocus) else Modifier,
                                        onClick = {
                                            if (sortOption == opt) {
                                                sortAscending = !sortAscending
                                            } else {
                                                sortOption = opt
                                                sortAscending = opt.defaultAscending
                                            }
                                            closePopover(restoreToGrid = true)
                                        },
                                    )
                                }
                            }
                            item(key = "pop-order-divider") {
                                Spacer(Modifier.height(2.dp))
                                Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(FramaTokens.HairlineSubtle))
                            }
                            item(key = "pop-order-flip") {
                                LibraryPopoverOptionRow(
                                    title = if (sortAscending) "切换为降序 (↓)" else "切换为升序 (↑)",
                                    selected = false,
                                    onClick = {
                                        sortAscending = !sortAscending
                                        closePopover(restoreToGrid = true)
                                    },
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
private fun LibraryPopoverOptionRow(
    title: String,
    subtitle: String? = null,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(10.dp)
    val bg = when {
        focused -> FramaTokens.FocusFill
        selected -> Color(0x28FFFFFF)
        else -> Color(0x14FFFFFF)
    }
    val fg = if (focused) FramaTokens.OnFocusFill else FramaTokens.TextPrimary
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(bg)
            .border(1.dp, if (selected && !focused) Color(0x48FFFFFF) else Color.Transparent, shape)
            .onFocusChanged { focused = it.isFocused || it.hasFocus }
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (focused) FramaTokens.OnFocusFill.copy(alpha = 0.7f) else FramaTokens.AccentGold,
                    maxLines = 1,
                )
            }
        }
        if (selected) {
            FramaVectorIcon(
                kind = FramaIconKind.CHECK,
                tint = if (focused) FramaTokens.OnFocusFill else FramaTokens.AccentGold,
                size = 15.dp,
            )
        }
    }
}
