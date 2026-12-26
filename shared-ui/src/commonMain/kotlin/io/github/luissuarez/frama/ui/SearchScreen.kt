package io.github.luissuarez.frama.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.itemsIndexed as lazyRowItemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import io.github.luissuarez.frama.domain.EmbyRepository
import io.github.luissuarez.frama.domain.MediaCard
import io.github.luissuarez.frama.ui.theme.FramaTokens
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

enum class SearchMediaFilter(
    val label: String,
    val includeTypes: String,
) {
    ALL("全部", "Movie,Series"),
    MOVIES("电影", "Movie"),
    SERIES("剧集", "Series"),
}

internal fun recordSearchHistory(existing: List<String>, keyword: String, maxEntries: Int = 8): List<String> {
    val cleaned = keyword.trim()
    if (cleaned.isEmpty()) return existing
    return (listOf(cleaned) + existing.filterNot { it.equals(cleaned, ignoreCase = true) })
        .take(maxEntries.coerceAtLeast(1))
}

data class SearchBrowseSessionState(
    val serverId: String = "",
    val query: String = "",
    val filter: SearchMediaFilter = SearchMediaFilter.ALL,
    val submittedQuery: String? = null,
    val results: List<MediaCard> = emptyList(),
    val focusedItemId: String? = null,
    val firstVisibleItemIndex: Int = 0,
    val firstVisibleItemScrollOffset: Int = 0,
    val restoreResultFocusOnReturn: Boolean = false,
)

internal fun resolveSearchSessionForServer(
    session: SearchBrowseSessionState,
    activeServerId: String,
): SearchBrowseSessionState {
    if (activeServerId.isBlank() || session.serverId != activeServerId) {
        return SearchBrowseSessionState(serverId = activeServerId)
    }
    return session
}

internal fun resolveSearchReturnFocusIndex(
    results: List<MediaCard>,
    focusedItemId: String?,
): Int? {
    if (results.isEmpty()) return null
    val exact = focusedItemId?.let { id -> results.indexOfFirst { it.id == id } } ?: -1
    return if (exact >= 0) exact else 0
}

internal fun shouldEscapeSearchFieldRight(
    editingQuery: Boolean,
    selectionEnd: Int,
    textLength: Int,
): Boolean = !editingQuery || selectionEnd >= textLength

/**
 * 10-foot TV Search Screen with intentional keyboard activation:
 * - Focusing the search field with D-pad shows a crisp white focus ring WITHOUT auto-popping the IME.
 * - Pressing OK / Enter unlocks editing and opens the soft keyboard; Back or Search dismisses cleanly.
 * - Search query, filter, results, scroll position, and focused card persist in `session` across Detail navigation.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SearchScreen(
    activeServerId: String = "",
    activeServerName: String,
    repository: EmbyRepository,
    history: List<String>,
    quickDiscoverCards: List<MediaCard> = emptyList(),
    session: SearchBrowseSessionState = SearchBrowseSessionState(serverId = activeServerId),
    firstInputFocusRequester: FocusRequester = remember { FocusRequester() },
    onSessionChange: (SearchBrowseSessionState) -> Unit = {},
    onUpdateHistory: (List<String>) -> Unit,
    onRegisterBackHandler: ((() -> Boolean)?) -> Unit = {},
    onOpenItem: (MediaCard) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val verticalGridScrollSpec = remember(density) {
        createVerticalShelfBringIntoViewSpec(with(density) { 42.dp.toPx() })
    }
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val initialSession = remember(activeServerId) {
        resolveSearchSessionForServer(session, activeServerId)
    }
    val gridState = rememberLazyGridState(
        initialFirstVisibleItemIndex = initialSession.firstVisibleItemIndex,
        initialFirstVisibleItemScrollOffset = initialSession.firstVisibleItemScrollOffset,
    )
    var queryField by remember(activeServerId) {
        mutableStateOf(
            TextFieldValue(
                text = initialSession.query,
                selection = TextRange(initialSession.query.length),
            ),
        )
    }
    var editingQuery by remember(activeServerId) { mutableStateOf(false) }
    var filter by remember(activeServerId) { mutableStateOf(initialSession.filter) }
    var submittedQuery by remember(activeServerId) { mutableStateOf(initialSession.submittedQuery) }
    var results by remember(activeServerId) { mutableStateOf(initialSession.results) }
    var focusedItemId by remember(activeServerId) { mutableStateOf(initialSession.focusedItemId) }
    var restorePending by remember(activeServerId) {
        mutableStateOf(initialSession.restoreResultFocusOnReturn && initialSession.results.isNotEmpty())
    }
    var searching by remember(activeServerId) { mutableStateOf(false) }
    var searchGeneration by remember(activeServerId) { mutableStateOf(0) }
    var scrollToTopNonce by remember(activeServerId) { mutableStateOf(0) }
    var errorMsg by remember(activeServerId) { mutableStateOf<String?>(null) }
    var resultsGridHasFocus by remember(activeServerId) { mutableStateOf(false) }
    val restoreTargetIndex = remember(results, focusedItemId) {
        resolveSearchReturnFocusIndex(results, focusedItemId)
    }
    val restoreFocusRequester = remember { FocusRequester() }

    fun publishSession(
        nextQuery: String = queryField.text,
        nextFilter: SearchMediaFilter = filter,
        nextSubmittedQuery: String? = submittedQuery,
        nextResults: List<MediaCard> = results,
        nextFocusedItemId: String? = focusedItemId,
        nextFirstVisibleIndex: Int = gridState.firstVisibleItemIndex,
        nextFirstVisibleOffset: Int = gridState.firstVisibleItemScrollOffset,
        restoreFocus: Boolean = false,
    ) {
        onSessionChange(
            SearchBrowseSessionState(
                serverId = activeServerId,
                query = nextQuery,
                filter = nextFilter,
                submittedQuery = nextSubmittedQuery,
                results = nextResults,
                focusedItemId = nextFocusedItemId,
                firstVisibleItemIndex = nextFirstVisibleIndex,
                firstVisibleItemScrollOffset = nextFirstVisibleOffset,
                restoreResultFocusOnReturn = restoreFocus,
            ),
        )
    }

    LaunchedEffect(restorePending, restoreTargetIndex, results.size) {
        if (!restorePending) return@LaunchedEffect
        val targetIdx = restoreTargetIndex
        if (targetIdx == null) {
            restorePending = false
            publishSession(restoreFocus = false)
            return@LaunchedEffect
        }
        var focused = false
        for (attempt in 0 until 8) {
            withFrameNanos { }
            if (runCatching { restoreFocusRequester.requestFocus() }.isSuccess) {
                focused = true
                break
            }
            if (attempt == 1) {
                runCatching {
                    gridState.scrollToItem(
                        index = targetIdx,
                        scrollOffset = 0,
                    )
                }
            }
            delay(25L)
        }
        if (focused || results.isNotEmpty()) {
            restorePending = false
            publishSession(restoreFocus = false)
        }
    }

    LaunchedEffect(searching, scrollToTopNonce, results.size) {
        if (!searching && scrollToTopNonce > 0 && results.isNotEmpty()) {
            runCatching { gridState.scrollToItem(0, 0) }
        }
    }

    DisposableEffect(Unit) {
        onRegisterBackHandler {
            when {
                editingQuery -> {
                    editingQuery = false
                    keyboardController?.hide()
                    true
                }
                resultsGridHasFocus -> {
                    // Pressing Back from the results grid returns focus to the search input
                    // WITHOUT clearing the query or discarding loaded results.
                    resultsGridHasFocus = false
                    runCatching { firstInputFocusRequester.requestFocus() }
                    true
                }
                else -> false
            }
        }
        onDispose { onRegisterBackHandler(null) }
    }

    LaunchedEffect(editingQuery) {
        if (editingQuery) {
            keyboardController?.show()
        } else {
            keyboardController?.hide()
        }
    }

    fun executeSearch(rawKeyword: String, activeFilter: SearchMediaFilter = filter) {
        val cleaned = rawKeyword.trim()
        if (cleaned.isEmpty()) {
            errorMsg = "请输入片名关键词"
            return
        }
        editingQuery = false
        restorePending = false
        keyboardController?.hide()
        val gen = ++searchGeneration
        scope.launch {
            searching = true
            errorMsg = null
            submittedQuery = cleaned
            focusedItemId = null
            onUpdateHistory(recordSearchHistory(history, cleaned))
            try {
                val found = repository.searchItems(
                    keyword = cleaned,
                    limit = FramaTokens.LibraryPageSize,
                    includeItemTypes = activeFilter.includeTypes,
                )
                if (gen != searchGeneration) return@launch
                results = found
                scrollToTopNonce++
                publishSession(
                    nextQuery = cleaned,
                    nextFilter = activeFilter,
                    nextSubmittedQuery = cleaned,
                    nextResults = found,
                    nextFocusedItemId = null,
                    nextFirstVisibleIndex = 0,
                    nextFirstVisibleOffset = 0,
                    restoreFocus = false,
                )
            } catch (err: Throwable) {
                if (gen != searchGeneration) return@launch
                errorMsg = err.message ?: "搜索失败，请稍后重试"
            } finally {
                if (gen == searchGeneration) {
                    searching = false
                }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(top = FramaTokens.TopBarInset),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = FramaTokens.OverscanHorizontal),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = queryField,
                onValueChange = {
                    queryField = it
                    publishSession(nextQuery = it.text)
                },
                readOnly = !editingQuery,
                placeholder = {
                    Text(
                        text = if (editingQuery) {
                            "输入片名、剧名后按搜索键…"
                        } else {
                            "按确定键搜索 $activeServerName 中的电影、剧集…"
                        },
                        color = FramaTokens.TextMuted,
                    )
                },
                leadingIcon = {
                    FramaVectorIcon(kind = FramaIconKind.SEARCH, tint = FramaTokens.TextSecondary, size = 16.dp)
                },
                singleLine = true,
                shape = RoundedCornerShape(FramaTokens.PillCorner),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = FramaTokens.FocusBorder,
                    unfocusedBorderColor = FramaTokens.Hairline,
                    focusedContainerColor = FramaTokens.SurfaceElevated,
                    unfocusedContainerColor = FramaTokens.Surface,
                    focusedTextColor = FramaTokens.TextPrimary,
                    unfocusedTextColor = FramaTokens.TextPrimary,
                    cursorColor = FramaTokens.FocusFill,
                ),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { executeSearch(queryField.text) }),
                modifier = Modifier
                    .weight(1f)
                    .focusRequester(firstInputFocusRequester)
                    .onFocusChanged { st ->
                        if (!st.isFocused && editingQuery) {
                            editingQuery = false
                        }
                    }
                    .onPreviewKeyEvent { ev ->
                        if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (ev.key) {
                            Key.DirectionCenter -> {
                                if (!editingQuery) {
                                    editingQuery = true
                                }
                                // Always re-show IME even when Android IME already consumed a prior BACK
                                // while editingQuery stayed true.
                                keyboardController?.show()
                                true
                            }
                            Key.Enter, Key.NumPadEnter -> {
                                if (!editingQuery) {
                                    editingQuery = true
                                    keyboardController?.show()
                                    true
                                } else if (queryField.text.isNotBlank()) {
                                    executeSearch(queryField.text)
                                    true
                                } else {
                                    false
                                }
                            }
                            Key.DirectionUp -> {
                                editingQuery = false
                                keyboardController?.hide()
                                focusManager.moveFocus(FocusDirection.Up)
                            }
                            Key.DirectionDown -> {
                                editingQuery = false
                                keyboardController?.hide()
                                focusManager.moveFocus(FocusDirection.Down)
                            }
                            Key.DirectionRight -> if (
                                shouldEscapeSearchFieldRight(
                                    editingQuery = editingQuery,
                                    selectionEnd = queryField.selection.end,
                                    textLength = queryField.text.length,
                                )
                            ) {
                                editingQuery = false
                                keyboardController?.hide()
                                focusManager.moveFocus(FocusDirection.Right)
                            } else {
                                false
                            }
                            Key.DirectionLeft -> if (!editingQuery || queryField.selection.start <= 0) {
                                true
                            } else {
                                false
                            }
                            Key.Back, Key.Escape -> {
                                if (editingQuery) {
                                    editingQuery = false
                                    keyboardController?.hide()
                                    return@onPreviewKeyEvent true
                                }
                                false
                            }
                            else -> false
                        }
                    },
            )
            val hasClearButton = queryField.text.isNotEmpty()
            CinemaActionButton(
                text = if (searching) "搜索中…" else "搜索",
                primary = true,
                enabled = !searching,
                icon = FramaIconKind.SEARCH,
                modifier = if (!hasClearButton) {
                    Modifier.onPreviewKeyEvent { ev ->
                        ev.type == KeyEventType.KeyDown && ev.key == Key.DirectionRight
                    }
                } else {
                    Modifier
                },
                onClick = { executeSearch(queryField.text) },
            )
            if (hasClearButton) {
                CinemaActionButton(
                    text = "清空",
                    primary = false,
                    modifier = Modifier.onPreviewKeyEvent { ev ->
                        ev.type == KeyEventType.KeyDown && ev.key == Key.DirectionRight
                    },
                    onClick = {
                        queryField = TextFieldValue("")
                        editingQuery = false
                        restorePending = false
                        submittedQuery = null
                        results = emptyList()
                        focusedItemId = null
                        errorMsg = null
                        publishSession(
                            nextQuery = "",
                            nextSubmittedQuery = null,
                            nextResults = emptyList(),
                            nextFocusedItemId = null,
                            nextFirstVisibleIndex = 0,
                            nextFirstVisibleOffset = 0,
                            restoreFocus = false,
                        )
                    },
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = FramaTokens.OverscanHorizontal),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SearchMediaFilter.entries.forEachIndexed { idx, item ->
                val lockLeft = idx == 0
                val lockRight = idx == SearchMediaFilter.entries.lastIndex && history.isEmpty()
                CinemaFocusableChip(
                    title = item.label,
                    selected = filter == item,
                    modifier = Modifier.onPreviewKeyEvent { ev ->
                        if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (ev.key) {
                            Key.DirectionLeft -> lockLeft
                            Key.DirectionRight -> lockRight
                            else -> false
                        }
                    },
                    onClick = {
                        if (filter != item) {
                            filter = item
                            publishSession(nextFilter = item)
                            val last = submittedQuery
                            if (!last.isNullOrBlank()) {
                                executeSearch(last, item)
                            }
                        }
                    },
                )
            }
            if (history.isNotEmpty()) {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(start = 12.dp),
                ) {
                    lazyRowItemsIndexed(history, key = { _, word -> word }) { idx, word ->
                        val lockRight = idx == history.lastIndex
                        CinemaFocusableChip(
                            title = word,
                            modifier = if (lockRight) {
                                Modifier.onPreviewKeyEvent { ev ->
                                    ev.type == KeyEventType.KeyDown && ev.key == Key.DirectionRight
                                }
                            } else {
                                Modifier
                            },
                            onClick = {
                                queryField = TextFieldValue(word, TextRange(word.length))
                                executeSearch(word)
                            },
                        )
                    }
                }
            }
        }

        if (errorMsg != null) {
            Text(
                text = errorMsg.orEmpty(),
                color = FramaTokens.Error,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.padding(horizontal = FramaTokens.OverscanHorizontal),
            )
        }

        when {
            searching -> PosterGridSkeleton(
                columns = FramaTokens.SearchGridColumns,
                columnGap = FramaTokens.LibraryGridColumnGap,
            )
            submittedQuery == null -> {
                if (quickDiscoverCards.isNotEmpty()) {
                    val discoverCols = 5
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "热门速览 · 直接点选",
                            style = MaterialTheme.typography.titleMedium,
                            color = FramaTokens.TextSecondary,
                            modifier = Modifier.padding(horizontal = FramaTokens.OverscanHorizontal),
                        )
                        CompositionLocalProvider(LocalBringIntoViewSpec provides verticalGridScrollSpec) {
                            LazyVerticalGrid(
                                columns = GridCells.Fixed(discoverCols),
                                horizontalArrangement = Arrangement.spacedBy(16.dp),
                                verticalArrangement = Arrangement.spacedBy(FramaTokens.LibraryGridRowGap),
                                contentPadding = PaddingValues(
                                    start = FramaTokens.OverscanHorizontal,
                                    top = 6.dp,
                                    end = FramaTokens.OverscanHorizontal,
                                    bottom = 28.dp,
                                ),
                                modifier = Modifier
                                    .fillMaxSize()
                                    .onFocusChanged { resultsGridHasFocus = it.hasFocus },
                            ) {
                                itemsIndexed(quickDiscoverCards.take(10), key = { _, card -> "disc-${card.id}" }) { index, card ->
                                    val isLeftEdge = index % discoverCols == 0
                                    val isRightEdge = index % discoverCols == discoverCols - 1 ||
                                        index == quickDiscoverCards.take(10).lastIndex
                                    CinemaPosterCard(
                                        card = card,
                                        fillWidth = true,
                                        showMetaSubline = false,
                                        modifier = Modifier.onPreviewKeyEvent { ev ->
                                            if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                            when (ev.key) {
                                                Key.DirectionLeft -> isLeftEdge
                                                Key.DirectionRight -> isRightEdge
                                                else -> false
                                            }
                                        },
                                        onClick = { onOpenItem(card) },
                                    )
                                }
                            }
                        }
                    }
                } else {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "按确定键输入片名关键词查找",
                                style = MaterialTheme.typography.titleMedium,
                                color = FramaTokens.TextSecondary,
                            )
                            Text(
                                text = "支持电影、剧集中英文片名模糊检索",
                                style = MaterialTheme.typography.bodyMedium,
                                color = FramaTokens.TextMuted,
                            )
                        }
                    }
                }
            }
            results.isEmpty() -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = "未找到与「$submittedQuery」匹配的影片",
                        style = MaterialTheme.typography.titleMedium,
                        color = FramaTokens.TextSecondary,
                    )
                }
            }
            else -> {
                val cols = FramaTokens.SearchGridColumns
                Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "「$submittedQuery」找到 ${results.size} 部相关影片 · 返回键回到搜索框",
                        style = MaterialTheme.typography.labelMedium,
                        color = FramaTokens.TextSecondary,
                        modifier = Modifier.padding(horizontal = FramaTokens.OverscanHorizontal),
                    )
                    CompositionLocalProvider(LocalBringIntoViewSpec provides verticalGridScrollSpec) {
                        LazyVerticalGrid(
                            state = gridState,
                            columns = GridCells.Fixed(cols),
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
                                .onFocusChanged { resultsGridHasFocus = it.hasFocus },
                        ) {
                            itemsIndexed(results, key = { _, card -> card.id }) { index, card ->
                                val isLeftEdge = index % cols == 0
                                val isRightEdge = index % cols == cols - 1 || index == results.lastIndex
                                val focusMod = if (index == restoreTargetIndex) {
                                    Modifier.focusRequester(restoreFocusRequester)
                                } else {
                                    Modifier
                                }
                                CinemaPosterCard(
                                    card = card,
                                    fillWidth = true,
                                    showMetaSubline = false,
                                    modifier = focusMod.onPreviewKeyEvent { ev ->
                                        if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                        when (ev.key) {
                                            Key.DirectionLeft -> isLeftEdge
                                            Key.DirectionRight -> isRightEdge
                                            else -> false
                                        }
                                    },
                                    onFocused = { focusedItemId = card.id },
                                    onClick = {
                                        focusedItemId = card.id
                                        publishSession(
                                            nextFocusedItemId = card.id,
                                            nextFirstVisibleIndex = gridState.firstVisibleItemIndex,
                                            nextFirstVisibleOffset = gridState.firstVisibleItemScrollOffset,
                                            restoreFocus = true,
                                        )
                                        onOpenItem(card)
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
