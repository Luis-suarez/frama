package io.github.luissuarez.frama.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import io.github.luissuarez.frama.domain.EmbyRepository
import io.github.luissuarez.frama.domain.MediaCard
import io.github.luissuarez.frama.domain.PersonCredit
import io.github.luissuarez.frama.ui.theme.FramaTokens
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Persistent browse session memory for [PersonItemsScreen] so pressing Back from a movie's Detail
 * restores the exact scroll position and focused filmography poster card.
 */
data class PersonBrowseSessionState(
    val personId: String = "",
    val items: List<MediaCard> = emptyList(),
    val firstVisibleItemIndex: Int = 0,
    val firstVisibleItemScrollOffset: Int = 0,
    val focusedItemId: String? = null,
    val focusedIndex: Int = 0,
)

/**
 * Cinema 3.0 Dual-Pane Person Filmography Screen:
 * - Left 230dp profile dossier (portrait + name + authentic `personType` + work count).
 * - Right 4-column strict 2:3 poster gallery with safe 8dp padding preventing focus-frame clipping.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PersonItemsScreen(
    person: PersonCredit,
    repository: EmbyRepository,
    savedSession: PersonBrowseSessionState? = null,
    onSessionChanged: (PersonBrowseSessionState) -> Unit = {},
    onBack: () -> Unit,
    onOpenItem: (MediaCard) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val verticalGridScrollSpec = remember(density) {
        createVerticalShelfBringIntoViewSpec(with(density) { 42.dp.toPx() })
    }
    val hasWarmCache = savedSession != null &&
        savedSession.personId == person.id &&
        savedSession.items.isNotEmpty()

    var items by remember(person.id) {
        mutableStateOf(if (hasWarmCache) savedSession!!.items else emptyList())
    }
    var loading by remember(person.id) { mutableStateOf(!hasWarmCache) }
    var errorMsg by remember(person.id) { mutableStateOf<String?>(null) }
    var focusedIndex by remember(person.id) { mutableStateOf(if (hasWarmCache) savedSession!!.focusedIndex else 0) }
    var focusedItemId by remember(person.id) { mutableStateOf(if (hasWarmCache) savedSession!!.focusedItemId else null) }
    val gridState = rememberLazyGridState(
        initialFirstVisibleItemIndex = if (hasWarmCache) savedSession!!.firstVisibleItemIndex else 0,
        initialFirstVisibleItemScrollOffset = if (hasWarmCache) savedSession!!.firstVisibleItemScrollOffset else 0,
    )
    val itemFocusRequesters = remember(person.id) { mutableStateMapOf<Int, FocusRequester>() }
    val emptyBackFocus = remember(person.id) { FocusRequester() }

    fun snapshotSession(): PersonBrowseSessionState = PersonBrowseSessionState(
        personId = person.id,
        items = items,
        firstVisibleItemIndex = gridState.firstVisibleItemIndex,
        firstVisibleItemScrollOffset = gridState.firstVisibleItemScrollOffset,
        focusedItemId = focusedItemId,
        focusedIndex = focusedIndex,
    )

    DisposableEffect(person.id) {
        onDispose { onSessionChanged(snapshotSession()) }
    }

    LaunchedEffect(person.id) {
        if (hasWarmCache) return@LaunchedEffect
        loading = true
        errorMsg = null
        runCatching { repository.getPersonItems(person.id, personName = person.name, limit = FramaTokens.LibraryPageSize) }
            .onSuccess { loaded ->
                items = loaded
                focusedIndex = 0
                focusedItemId = loaded.firstOrNull()?.id
                onSessionChanged(snapshotSession())
            }
            .onFailure { err -> errorMsg = err.message ?: "无法加载相关作品" }
        loading = false
    }

    LaunchedEffect(person.id, loading, items.size) {
        if (loading) return@LaunchedEffect
        if (items.isEmpty()) {
            for (attempt in 0 until 5) {
                withFrameNanos { }
                if (runCatching { emptyBackFocus.requestFocus() }.isSuccess) break
                delay(25L)
            }
            return@LaunchedEffect
        }
        val targetIdx = focusedItemId
            ?.let { id -> items.indexOfFirst { it.id == id }.takeIf { it >= 0 } }
            ?: focusedIndex.coerceIn(0, items.lastIndex)
        if (targetIdx !in gridState.layoutInfo.visibleItemsInfo.map { it.index }) {
            runCatching { gridState.scrollToItem(targetIdx) }
        }
        for (attempt in 0 until 8) {
            withFrameNanos { }
            val req = itemFocusRequesters[targetIdx] ?: itemFocusRequesters[0]
            if (req != null && runCatching { req.requestFocus() }.isSuccess) break
            delay(25L)
        }
    }

    Row(
        modifier = Modifier
            .fillMaxSize()
            .background(FramaTokens.Background)
            .padding(
                start = FramaTokens.OverscanHorizontal,
                top = FramaTokens.OverscanVertical + 8.dp,
                end = FramaTokens.OverscanHorizontal,
                bottom = FramaTokens.OverscanVertical,
            ),
        horizontalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        // Left 230dp Person Profile Dossier
        Column(
            modifier = Modifier
                .width(230.dp)
                .fillMaxHeight()
                .clip(RoundedCornerShape(FramaTokens.PanelCorner))
                .background(FramaTokens.Surface)
                .border(1.dp, FramaTokens.HairlineSubtle, RoundedCornerShape(FramaTokens.PanelCorner))
                .padding(horizontal = 20.dp, vertical = 22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(116.dp)
                    .clip(CircleShape)
                    .background(FramaTokens.SurfaceElevated)
                    .border(1.dp, FramaTokens.Hairline, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                if (!person.imageUrl.isNullOrBlank()) {
                    AsyncImage(
                        model = person.imageUrl,
                        contentDescription = person.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Text(
                        text = person.name.take(1),
                        style = MaterialTheme.typography.displaySmall,
                        color = FramaTokens.TextSecondary,
                    )
                }
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    text = person.name,
                    style = MaterialTheme.typography.headlineMedium,
                    color = FramaTokens.TextPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                person.personType?.takeIf { it.isNotBlank() }?.let { roleType ->
                    CinemaBadge(text = roleType, accent = true)
                }
                if (!loading) {
                    Text(
                        text = "片库收录 ${items.size} 部作品",
                        style = MaterialTheme.typography.bodyMedium,
                        color = FramaTokens.TextSecondary,
                    )
                }
            }

            if (errorMsg != null) {
                Text(
                    text = errorMsg.orEmpty(),
                    color = FramaTokens.Error,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }

        // Right 4-Column Strict 2:3 Filmography Gallery
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "相关作品",
                style = MaterialTheme.typography.headlineSmall,
                color = FramaTokens.TextPrimary,
                modifier = Modifier.padding(start = 8.dp),
            )

            when {
                loading -> PosterGridSkeleton(
                    columns = FramaTokens.PersonGridColumns,
                    columnGap = 16.dp,
                )
                items.isEmpty() -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            Text(
                                text = "未找到 ${person.name} 的其他影片",
                                style = MaterialTheme.typography.titleMedium,
                                color = FramaTokens.TextSecondary,
                            )
                            CinemaActionButton(
                                text = "返回",
                                primary = false,
                                modifier = Modifier.focusRequester(emptyBackFocus),
                                onClick = onBack,
                            )
                        }
                    }
                }
                else -> {
                    val cols = FramaTokens.PersonGridColumns
                    CompositionLocalProvider(LocalBringIntoViewSpec provides verticalGridScrollSpec) {
                        LazyVerticalGrid(
                            state = gridState,
                            columns = GridCells.Fixed(cols),
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                            contentPadding = PaddingValues(
                                start = 8.dp,
                                top = 8.dp,
                                end = 8.dp,
                                bottom = 32.dp,
                            ),
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            itemsIndexed(items, key = { _, it -> it.id }) { idx, card ->
                                val req = remember(person.id, idx) { FocusRequester() }
                                DisposableEffect(idx, req) {
                                    itemFocusRequesters[idx] = req
                                    onDispose {
                                        if (itemFocusRequesters[idx] === req) {
                                            itemFocusRequesters.remove(idx)
                                        }
                                    }
                                }
                                CinemaPosterCard(
                                    card = card,
                                    fillWidth = true,
                                    showMetaSubline = false,
                                    focusRequester = req,
                                    modifier = Modifier.onPreviewKeyEvent { ev ->
                                        if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                        when (ev.key) {
                                            Key.DirectionLeft -> idx % cols == 0
                                            Key.DirectionRight -> idx % cols == cols - 1 || idx == items.lastIndex
                                            Key.DirectionDown -> {
                                                val nextIdx = resolveGridVerticalMoveIndex(
                                                    currentIndex = idx,
                                                    totalItems = items.size,
                                                    deltaRow = 1,
                                                    columns = cols,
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
                                                    true
                                                } else {
                                                    false
                                                }
                                            }
                                            Key.DirectionUp -> {
                                                val prevIdx = resolveGridVerticalMoveIndex(
                                                    currentIndex = idx,
                                                    totalItems = items.size,
                                                    deltaRow = -1,
                                                    columns = cols,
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
                                                    true
                                                } else {
                                                    true
                                                }
                                            }
                                            else -> false
                                        }
                                    },
                                    onFocused = {
                                        focusedIndex = idx
                                        focusedItemId = card.id
                                    },
                                    onClick = {
                                        focusedIndex = idx
                                        focusedItemId = card.id
                                        onSessionChanged(snapshotSession())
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
