package io.github.luissuarez.frama.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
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
import io.github.luissuarez.frama.domain.BackendCapabilities
import io.github.luissuarez.frama.domain.EmbyRepository
import io.github.luissuarez.frama.domain.EpisodeItem
import io.github.luissuarez.frama.domain.EpisodePlaybackContext
import io.github.luissuarez.frama.domain.ItemDetail
import io.github.luissuarez.frama.domain.MediaSourceSummary
import io.github.luissuarez.frama.domain.PersonCredit
import io.github.luissuarez.frama.domain.PlaybackSelectionMemoryInput
import io.github.luissuarez.frama.domain.SeasonInfo
import io.github.luissuarez.frama.domain.ServerKind
import io.github.luissuarez.frama.platform.formatByteSize
import io.github.luissuarez.frama.ui.theme.FramaTokens
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val DetailRowPadding = PaddingValues(
    start = FramaTokens.OverscanHorizontal,
    top = 10.dp,
    end = FramaTokens.OverscanHorizontal + 28.dp,
    bottom = 10.dp,
)

internal data class DetailActionVisibility(
    val showFavorite: Boolean,
    val showPlayed: Boolean,
)

internal fun resolveDetailActionVisibility(
    capabilities: BackendCapabilities,
): DetailActionVisibility = DetailActionVisibility(
    showFavorite = capabilities.supportsFavoriteToggle,
    showPlayed = capabilities.supportsPlayedToggle,
)

internal fun resolveDetailBackdropUrl(
    detail: ItemDetail,
    parentSeriesDetail: ItemDetail?,
): String? {
    detail.backdropUrl?.takeIf { it.isNotBlank() }?.let { return it }
    parentSeriesDetail?.backdropUrl?.takeIf { it.isNotBlank() }?.let { return it }
    // Episodes store a 16:9 widescreen still in posterUrl across Emby/Jellyfin/Plex/fnOS;
    // render it full-bleed instead of cropping a landscape still inside a 2:3 vertical poster box.
    if (detail.itemType.equals("Episode", ignoreCase = true)) {
        detail.posterUrl?.takeIf { it.isNotBlank() }?.let { return it }
    }
    return null
}

internal fun buildInitialEpisodeContextForPlay(
    targetItemId: String,
    seriesId: String?,
    seasonId: String?,
    seasonEpisodes: List<EpisodeItem>,
): EpisodePlaybackContext {
    if (seasonEpisodes.isEmpty()) return EpisodePlaybackContext()
    val currentIdx = seasonEpisodes.indexOfFirst { it.id == targetItemId }
    if (currentIdx < 0) return EpisodePlaybackContext()
    return EpisodePlaybackContext(
        seriesId = seriesId,
        seasonId = seasonId,
        seasonEpisodes = seasonEpisodes,
        nextEpisode = seasonEpisodes.getOrNull(currentIdx + 1),
    )
}

/**
 * Full-bleed Apple TV+ / Infuse style Detail screen:
 * - Zero top-left Back button clutter (TV remote hardware Back returns directly).
 * - Full-bleed high-resolution cinema backdrop melts cleanly into deep void black.
 * - Solid white primary Play/Resume pill CTA + clean translucent icon actions.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun DetailScreen(
    itemId: String,
    repository: EmbyRepository,
    capabilities: BackendCapabilities = ServerKind.EMBY.defaultCapabilities(),
    refreshKey: Int = 0,
    beforeReload: suspend () -> Unit = {},
    onBack: () -> Unit,
    onRegisterBackHandler: ((() -> Boolean)?) -> Unit = {},
    onPlayItem: (
        targetItemId: String,
        mediaSourceId: String?,
        startPositionMs: Long,
        initialEpisodeContext: EpisodePlaybackContext,
        cardMeta: PlaybackCardMeta,
    ) -> Unit,
    onOpenPerson: (PersonCredit) -> Unit = {},
    onFavoriteChanged: (ItemDetail, Boolean) -> Unit = { _, _ -> },
    onPlayedChanged: (ItemDetail, Boolean) -> Unit = { _, _ -> },
    onMetadataMutated: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val detailListState = rememberLazyListState()
    val verticalDetailScrollSpec = remember(density) {
        createVerticalShelfBringIntoViewSpec(with(density) { 48.dp.toPx() })
    }
    val horizontalScrollSpec = remember(density) {
        createHorizontalShelfBringIntoViewSpec(
            startSafeMarginPx = with(density) { 48.dp.toPx() },
            endSafeMarginPx = with(density) { 64.dp.toPx() },
        )
    }
    var detail by remember(itemId) { mutableStateOf<ItemDetail?>(null) }
    var parentSeriesDetail by remember(itemId) { mutableStateOf<ItemDetail?>(null) }
    var selectedSourceId by remember(itemId) { mutableStateOf<String?>(null) }
    var seasons by remember(itemId) { mutableStateOf<List<SeasonInfo>>(emptyList()) }
    var selectedSeasonId by remember(itemId) { mutableStateOf<String?>(null) }
    var episodes by remember(itemId) { mutableStateOf<List<EpisodeItem>>(emptyList()) }
    var lastPlayedEpisodeId by remember(itemId) { mutableStateOf<String?>(null) }
    var loading by remember(itemId) { mutableStateOf(true) }
    var loadingEpisodes by remember(itemId) { mutableStateOf(false) }
    var mutatingFlags by remember(itemId) { mutableStateOf(false) }
    var sourcePickerOpen by remember(itemId) { mutableStateOf(false) }
    var errorMsg by remember(itemId) { mutableStateOf<String?>(null) }
    val sourceButtonFocus = remember(itemId) { FocusRequester() }
    val sourceDialogFirstFocus = remember(itemId) { FocusRequester() }

    fun closeSourcePicker() {
        sourcePickerOpen = false
        scope.launch {
            withFrameNanos { }
            runCatching { sourceButtonFocus.requestFocus() }
        }
    }

    DisposableEffect(itemId) {
        onRegisterBackHandler {
            if (sourcePickerOpen) {
                closeSourcePicker()
                true
            } else {
                false
            }
        }
        onDispose { onRegisterBackHandler(null) }
    }

    LaunchedEffect(sourcePickerOpen) {
        if (sourcePickerOpen) {
            for (attempt in 0 until 6) {
                withFrameNanos { }
                if (runCatching { sourceDialogFirstFocus.requestFocus() }.isSuccess) break
                delay(25L)
            }
        }
    }

    LaunchedEffect(itemId, refreshKey) {
        if (detail == null) loading = true
        errorMsg = null
        beforeReload()
        runCatching {
            val loaded = repository.getItemDetail(itemId)
            detail = loaded
            val rememberedSource = loaded.preferredMediaSourceId?.takeIf { prefId ->
                loaded.mediaSources.any { it.id == prefId }
            }
            val existingSourceStillValid = loaded.mediaSources.any { it.id == selectedSourceId }
            selectedSourceId = when {
                rememberedSource != null -> rememberedSource
                existingSourceStillValid -> selectedSourceId
                else -> loaded.mediaSources
                    .firstOrNull { it.supportsDirectPlay || it.supportsDirectStream }
                    ?.id
                    ?: loaded.mediaSources.firstOrNull()?.id
            }

            val isSeriesItem = loaded.itemType.equals("Series", ignoreCase = true)
            val isSeasonItem = loaded.itemType.equals("Season", ignoreCase = true)
            val isEpisodeItem = loaded.itemType.equals("Episode", ignoreCase = true)
            val seriesId = when {
                isSeriesItem -> loaded.id
                (isSeasonItem || isEpisodeItem) && !loaded.seriesId.isNullOrBlank() -> loaded.seriesId
                else -> null
            }
            if ((isEpisodeItem || isSeasonItem) && !seriesId.isNullOrBlank()) {
                parentSeriesDetail = runCatching { repository.getItemDetail(seriesId) }.getOrNull()
            } else {
                parentSeriesDetail = null
            }
            val directSeasonId = when {
                isSeasonItem -> loaded.id
                isEpisodeItem -> loaded.seasonId?.takeIf { it.isNotBlank() }
                else -> null
            }
            if (seriesId != null || directSeasonId != null) {
                var loadedSeasons = if (seriesId != null) {
                    runCatching { repository.getSeasons(seriesId) }.getOrDefault(emptyList())
                } else {
                    emptyList()
                }
                if (loadedSeasons.isEmpty() && directSeasonId != null) {
                    loadedSeasons = listOf(
                        SeasonInfo(
                            id = directSeasonId,
                            title = if (isSeasonItem) loaded.title else "当前季",
                            seasonNumber = null,
                            posterUrl = loaded.posterUrl,
                        ),
                    )
                }
                seasons = loadedSeasons
                val targetSeason = loadedSeasons.firstOrNull { it.id == selectedSeasonId }
                    ?: loadedSeasons.firstOrNull { it.id == directSeasonId }
                    ?: loadedSeasons.firstOrNull()
                selectedSeasonId = targetSeason?.id
                episodes = when {
                    targetSeason != null -> runCatching {
                        repository.getEpisodes(seriesId.orEmpty(), targetSeason.id)
                    }.getOrDefault(emptyList())
                    seriesId != null -> runCatching {
                        repository.getEpisodes(seriesId, "")
                    }.getOrDefault(emptyList())
                    else -> emptyList()
                }
            }
        }.onFailure { err ->
            errorMsg = err.message ?: "无法加载影片详情"
        }
        loading = false
    }

    if (loading) {
        DetailCinemaSkeleton()
        return
    }

    val currentDetail = detail
    if (currentDetail == null) {
        val errorBackFocus = remember(itemId) { FocusRequester() }
        LaunchedEffect(itemId, errorMsg) {
            runCatching { errorBackFocus.requestFocus() }
        }
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    text = errorMsg ?: "未能获取影片信息",
                    color = FramaTokens.Error,
                    style = MaterialTheme.typography.titleLarge,
                )
                CinemaActionButton(
                    text = "返回",
                    primary = false,
                    modifier = Modifier.focusRequester(errorBackFocus),
                    onClick = onBack,
                )
            }
        }
        return
    }

    val isSeries = currentDetail.itemType.equals("Series", ignoreCase = true) ||
        currentDetail.itemType.equals("Season", ignoreCase = true)
    val effectiveSeriesId = when {
        currentDetail.itemType.equals("Series", ignoreCase = true) -> currentDetail.id
        else -> currentDetail.seriesId
    }
    val effectiveBackdropUrl = resolveDetailBackdropUrl(currentDetail, parentSeriesDetail)
    val hasWideBackdrop = effectiveBackdropUrl != null
    val hasMultiSources = currentDetail.mediaSources.size > 1 && !isSeries && capabilities.supportsMultiVersionSources

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(FramaTokens.Background)
            .onPreviewKeyEvent { ev ->
                if (sourcePickerOpen && ev.type == KeyEventType.KeyDown && (ev.key == Key.Back || ev.key == Key.Escape)) {
                    closeSourcePicker()
                    return@onPreviewKeyEvent true
                }
                false
            },
    ) {
        // Full-bleed widescreen cinema backdrop when available (including parent-series & 16:9 episode stills).
        // When genuinely absent (e.g. poster-only Movie), stay on pure obsidian to avoid 8-bit radial banding on 85" 4K TVs.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.78f),
        ) {
            if (hasWideBackdrop) {
                AsyncImage(
                    model = effectiveBackdropUrl,
                    contentDescription = currentDetail.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.horizontalGradient(
                                0.0f to Color(0xF5070709),
                                0.46f to Color(0xBC070709),
                                0.80f to Color(0x40070709),
                                1.0f to Color(0x20070709),
                            ),
                        ),
                )
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                0.0f to Color(0x38070709),
                                0.42f to Color.Transparent,
                                0.78f to Color(0xD6070709),
                                1.0f to FramaTokens.Background,
                            ),
                        ),
                )
            }
        }

        CompositionLocalProvider(LocalBringIntoViewSpec provides verticalDetailScrollSpec) {
            LazyColumn(
                state = detailListState,
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(20.dp),
                contentPadding = PaddingValues(top = 32.dp, bottom = 44.dp),
            ) {
                item(key = "hero-detail") {
                    val primaryEpisode = episodes.firstOrNull { it.id == lastPlayedEpisodeId && it.resumePositionMs > 0L }
                        ?: episodes.lastOrNull { it.resumePositionMs > 0L }
                        ?: episodes.firstOrNull { it.id == lastPlayedEpisodeId }
                        ?: episodes.firstOrNull()
                    DetailCinemaStage(
                        detail = currentDetail,
                        parentSeriesDetail = parentSeriesDetail,
                        selectedSourceId = selectedSourceId,
                        hasWideBackdrop = hasWideBackdrop,
                        hasMultiSources = hasMultiSources,
                        sourceButtonFocus = sourceButtonFocus,
                        isSeries = isSeries,
                        firstEpisode = primaryEpisode,
                        capabilities = capabilities,
                        mutatingFlags = mutatingFlags,
                        onOpenSourcePicker = { sourcePickerOpen = true },
                        onPrimaryFocused = {
                            scope.launch {
                                runCatching { detailListState.scrollToItem(0, 0) }
                                withFrameNanos { }
                                runCatching { detailListState.scrollToItem(0, 0) }
                            }
                        },
                    onToggleFavorite = {
                        // On Episode/Season detail pages, favorite the parent Series so it immediately
                        // appears with authentic vertical poster art in Home "我的收藏" & Library "已收藏".
                        val favTargetDetail = parentSeriesDetail ?: currentDetail
                        val target = !favTargetDetail.isFavorite
                        scope.launch {
                            mutatingFlags = true
                            runCatching { repository.setItemFavorite(favTargetDetail.id, target) }
                                .onSuccess {
                                    val updatedFavTarget = favTargetDetail.copy(isFavorite = target)
                                    if (parentSeriesDetail != null) {
                                        parentSeriesDetail = updatedFavTarget
                                    } else {
                                        detail = updatedFavTarget
                                    }
                                    onFavoriteChanged(updatedFavTarget, target)
                                    onMetadataMutated()
                                }
                                .onFailure { err -> errorMsg = err.message ?: "更新收藏状态失败" }
                            mutatingFlags = false
                        }
                    },
                    onTogglePlayed = {
                        val target = !currentDetail.isPlayed
                        scope.launch {
                            mutatingFlags = true
                            runCatching { repository.setItemPlayed(currentDetail.id, target) }
                                .onSuccess {
                                    val updated = currentDetail.copy(
                                        isPlayed = target,
                                        resumePositionMs = if (target) 0L else currentDetail.resumePositionMs,
                                        playedPercentage = if (target) null else currentDetail.playedPercentage,
                                    )
                                    detail = updated
                                    onPlayedChanged(updated, target)
                                    onMetadataMutated()
                                }
                                .onFailure { err -> errorMsg = err.message ?: "更新已看状态失败" }
                            mutatingFlags = false
                        }
                    },
                    onPlayPrimary = { startFromZero ->
                        if (isSeries) {
                            val ep = primaryEpisode
                            if (ep != null) {
                                lastPlayedEpisodeId = ep.id
                                onPlayItem(
                                    ep.id,
                                    null,
                                    if (startFromZero) 0L else ep.resumePositionMs,
                                    buildInitialEpisodeContextForPlay(
                                        targetItemId = ep.id,
                                        seriesId = effectiveSeriesId,
                                        seasonId = selectedSeasonId,
                                        seasonEpisodes = episodes,
                                    ),
                                    PlaybackCardMeta(
                                        title = ep.title,
                                        subtitle = currentDetail.title,
                                        itemType = "Episode",
                                        year = currentDetail.year,
                                        rating = currentDetail.rating,
                                        posterUrl = ep.posterUrl ?: currentDetail.posterUrl,
                                        backdropUrl = ep.posterUrl ?: currentDetail.backdropUrl ?: currentDetail.posterUrl,
                                        seriesId = effectiveSeriesId,
                                    ),
                                )
                            }
                        } else {
                            onPlayItem(
                                currentDetail.id,
                                selectedSourceId,
                                if (startFromZero) 0L else currentDetail.resumePositionMs,
                                buildInitialEpisodeContextForPlay(
                                    targetItemId = currentDetail.id,
                                    seriesId = effectiveSeriesId,
                                    seasonId = selectedSeasonId,
                                    seasonEpisodes = episodes,
                                ),
                                PlaybackCardMeta(
                                    title = currentDetail.title,
                                    subtitle = parentSeriesDetail?.title,
                                    itemType = currentDetail.itemType,
                                    year = currentDetail.year ?: parentSeriesDetail?.year,
                                    rating = currentDetail.rating ?: parentSeriesDetail?.rating,
                                    posterUrl = currentDetail.posterUrl ?: parentSeriesDetail?.posterUrl,
                                    backdropUrl = currentDetail.backdropUrl ?: parentSeriesDetail?.backdropUrl ?: currentDetail.posterUrl,
                                    seriesId = effectiveSeriesId,
                                ),
                            )
                        }
                    },
                )
            }

            if (errorMsg != null) {
                item(key = "error") {
                    Text(
                        text = errorMsg.orEmpty(),
                        color = FramaTokens.Error,
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.padding(horizontal = FramaTokens.OverscanHorizontal),
                    )
                }
            }

            if (seasons.isNotEmpty() || episodes.isNotEmpty()) {
                item(key = "seasons") {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = FramaTokens.OverscanHorizontal),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            Text("剧集", style = MaterialTheme.typography.headlineSmall)
                            LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                contentPadding = PaddingValues(vertical = 4.dp),
                            ) {
                                items(seasons, key = { it.id }) { season ->
                                    CinemaFocusableChip(
                                        title = season.title,
                                        selected = selectedSeasonId == season.id,
                                        onClick = {
                                            if (selectedSeasonId != season.id) {
                                                selectedSeasonId = season.id
                                                scope.launch {
                                                    loadingEpisodes = true
                                                    errorMsg = null
                                                    runCatching {
                                                        repository.getEpisodes(effectiveSeriesId.orEmpty(), season.id)
                                                    }.onSuccess {
                                                        episodes = it
                                                    }.onFailure { err ->
                                                        errorMsg = err.message ?: "加载剧集失败"
                                                    }
                                                    loadingEpisodes = false
                                                }
                                            }
                                        },
                                    )
                                }
                            }
                        }

                        if (loadingEpisodes) {
                            Box(modifier = Modifier.padding(horizontal = FramaTokens.OverscanHorizontal, vertical = 16.dp)) {
                                CircularProgressIndicator(color = FramaTokens.FocusFill)
                            }
                        } else if (episodes.isEmpty()) {
                            Text(
                                text = "该季暂无剧集",
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.padding(horizontal = FramaTokens.OverscanHorizontal),
                            )
                        } else {
                            val episodesRowState = rememberLazyListState()
                            LaunchedEffect(selectedSeasonId, episodes.size, currentDetail.id, lastPlayedEpisodeId) {
                                val targetEpIdx = episodes.indexOfFirst {
                                    it.id == currentDetail.id || it.id == lastPlayedEpisodeId
                                }.takeIf { it >= 0 }
                                    ?: episodes.indexOfLast { it.resumePositionMs > 0L }.takeIf { it >= 0 }
                                    ?: 0
                                if (targetEpIdx > 0) {
                                    runCatching { episodesRowState.scrollToItem(targetEpIdx) }
                                }
                            }
                            CompositionLocalProvider(LocalBringIntoViewSpec provides horizontalScrollSpec) {
                                LazyRow(
                                    state = episodesRowState,
                                    contentPadding = DetailRowPadding,
                                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                                ) {
                                    items(episodes, key = { it.id }) { ep ->
                                        EpisodeCard(
                                            episode = ep,
                                            isCurrentItem = ep.id == currentDetail.id || ep.id == lastPlayedEpisodeId,
                                            onClick = {
                                                lastPlayedEpisodeId = ep.id
                                                onPlayItem(
                                                    ep.id,
                                                    null,
                                                    ep.resumePositionMs,
                                                    buildInitialEpisodeContextForPlay(
                                                        targetItemId = ep.id,
                                                        seriesId = effectiveSeriesId,
                                                        seasonId = selectedSeasonId,
                                                        seasonEpisodes = episodes,
                                                    ),
                                                    PlaybackCardMeta(
                                                        title = ep.title,
                                                        subtitle = if (isSeries) currentDetail.title else null,
                                                        itemType = "Episode",
                                                        year = currentDetail.year,
                                                        rating = currentDetail.rating,
                                                        posterUrl = ep.posterUrl ?: currentDetail.posterUrl,
                                                        backdropUrl = ep.posterUrl ?: currentDetail.backdropUrl ?: currentDetail.posterUrl,
                                                        seriesId = effectiveSeriesId,
                                                    ),
                                                )
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (currentDetail.people.isNotEmpty()) {
                item(key = "cast-and-crew") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "演职员",
                            style = MaterialTheme.typography.headlineSmall,
                            modifier = Modifier.padding(horizontal = FramaTokens.OverscanHorizontal),
                        )
                        CompositionLocalProvider(LocalBringIntoViewSpec provides horizontalScrollSpec) {
                            LazyRow(
                                contentPadding = DetailRowPadding,
                                horizontalArrangement = Arrangement.spacedBy(14.dp),
                            ) {
                                items(currentDetail.people, key = { "${it.id}-${it.role.orEmpty()}" }) { person ->
                                    PersonCreditCard(
                                        person = person,
                                        onClick = { onOpenPerson(person) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        }

        // Modal Media Source Picker (freezes background focus, back key dismisses cleanly)
        if (sourcePickerOpen && hasMultiSources) {
            DetailSourcePickerOverlay(
                sources = currentDetail.mediaSources,
                selectedSourceId = selectedSourceId,
                firstFocusRequester = sourceDialogFirstFocus,
                onSelect = { src ->
                    selectedSourceId = src.id
                    scope.launch {
                        runCatching {
                            repository.savePlaybackSelection(
                                PlaybackSelectionMemoryInput(
                                    itemId = currentDetail.id,
                                    seriesId = currentDetail.seriesId,
                                    updateMediaSource = true,
                                    mediaSourceId = src.id,
                                    mediaSourceName = src.name,
                                    mediaSourceBadge = src.videoBadge,
                                ),
                            )
                        }
                    }
                    closeSourcePicker()
                },
            )
        }
    }
}

@Composable
private fun DetailSourcePickerOverlay(
    sources: List<MediaSourceSummary>,
    selectedSourceId: String?,
    firstFocusRequester: FocusRequester,
    onSelect: (MediaSourceSummary) -> Unit,
) {
    val shape = RoundedCornerShape(FramaTokens.PanelCorner)
    val initialIdx = remember(sources, selectedSourceId) {
        sources.indexOfFirst { it.id == selectedSourceId }.coerceAtLeast(0)
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0x88070709))
            .onPreviewKeyEvent { ev ->
                ev.type == KeyEventType.KeyDown &&
                    (ev.key == Key.DirectionLeft || ev.key == Key.DirectionRight)
            },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .width(460.dp)
                .heightIn(max = 390.dp)
                .clip(shape)
                .background(FramaTokens.SurfaceOverlay)
                .border(1.dp, FramaTokens.Hairline, shape)
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "选择版本源（${sources.size}）",
                    style = MaterialTheme.typography.headlineSmall,
                    color = FramaTokens.TextPrimary,
                )
                Text(
                    text = "返回关闭",
                    style = MaterialTheme.typography.labelMedium,
                    color = FramaTokens.TextSecondary,
                )
            }
            Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(FramaTokens.HairlineSubtle))
            LazyColumn(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                itemsIndexed(sources, key = { _, src -> src.id }) { idx, src ->
                    val isSelected = src.id == selectedSourceId
                    val meta = buildList {
                        src.videoBadge?.takeIf { it.isNotBlank() }?.let(::add)
                        src.container?.uppercase()?.takeIf { it.isNotBlank() }?.let(::add)
                        src.sizeBytes?.takeIf { it > 0L }?.let { add(formatByteSize(it)) }
                        src.bitrate?.takeIf { it > 0L }?.let { bps ->
                            val mbps = ((bps / 100_000L).toFloat() / 10f)
                            add("${mbps} Mbps")
                        }
                        if (!src.supportsDirectPlay && !src.supportsDirectStream) add("不支持直连")
                    }.joinToString(" · ").ifBlank { null }
                    CinemaFocusableChip(
                        title = src.name,
                        subtitle = meta,
                        icon = if (isSelected) FramaIconKind.CHECK else FramaIconKind.SOURCE,
                        selected = isSelected,
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(if (idx == initialIdx) Modifier.focusRequester(firstFocusRequester) else Modifier),
                        onClick = { onSelect(src) },
                    )
                }
            }
        }
    }
}

@Composable
private fun DetailCinemaStage(
    detail: ItemDetail,
    parentSeriesDetail: ItemDetail?,
    selectedSourceId: String?,
    hasWideBackdrop: Boolean,
    hasMultiSources: Boolean,
    sourceButtonFocus: FocusRequester,
    isSeries: Boolean,
    firstEpisode: EpisodeItem?,
    capabilities: BackendCapabilities,
    mutatingFlags: Boolean,
    onOpenSourcePicker: () -> Unit,
    onPrimaryFocused: () -> Unit,
    onToggleFavorite: () -> Unit,
    onTogglePlayed: () -> Unit,
    onPlayPrimary: (startFromZero: Boolean) -> Unit,
) {
    val actionVisibility = remember(capabilities) { resolveDetailActionVisibility(capabilities) }
    val selectedSource = detail.mediaSources.firstOrNull { it.id == selectedSourceId }
        ?: detail.mediaSources.firstOrNull()
    val playFocusRequester = remember(detail.id) { FocusRequester() }

    LaunchedEffect(detail.id, firstEpisode?.id) {
        runCatching { playFocusRequester.requestFocus() }
        onPrimaryFocused()
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = FramaTokens.OverscanHorizontal),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Bottom,
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = if (!hasWideBackdrop && !detail.posterUrl.isNullOrBlank()) 28.dp else 0.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val parentTitle = parentSeriesDetail?.title?.takeIf { it.isNotBlank() && it != detail.title }
            if (parentTitle != null) {
                Text(
                    text = parentTitle,
                    style = MaterialTheme.typography.titleMedium,
                    color = FramaTokens.AccentGold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = detail.title,
                style = MaterialTheme.typography.displaySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(if (hasWideBackdrop) 0.72f else 1f),
            )

            Row(
                horizontalArrangement = Arrangement.spacedBy(11.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                detail.rating?.takeIf { it > 0f }?.let { r ->
                    Text(
                        text = "★ ${formatRating(r)}",
                        style = MaterialTheme.typography.titleMedium,
                        color = FramaTokens.AccentGold,
                    )
                }
                detail.year?.takeIf { it > 0 }?.let { y ->
                    Text(
                        text = y.toString(),
                        style = MaterialTheme.typography.bodyLarge,
                        color = FramaTokens.TextPrimary.copy(alpha = 0.88f),
                    )
                }
                detail.durationMs?.takeIf { it > 0L }?.let { dur ->
                    Text(
                        text = formatDurationMs(dur),
                        style = MaterialTheme.typography.bodyLarge,
                        color = FramaTokens.TextSecondary,
                    )
                }
                if (detail.genres.isNotEmpty()) {
                    Text(
                        text = detail.genres.take(3).joinToString(" · "),
                        style = MaterialTheme.typography.bodyLarge,
                        color = FramaTokens.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                selectedSource?.videoBadge?.let { CinemaBadge(text = it, accent = true) }
                selectedSource?.container?.uppercase()?.let { CinemaBadge(text = it) }
            }

            val overviewText = detail.overview?.takeIf { it.isNotBlank() }
            if (overviewText != null) {
                Text(
                    text = overviewText,
                    style = MaterialTheme.typography.bodyLarge,
                    color = FramaTokens.TextPrimary.copy(alpha = 0.78f),
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth(if (hasWideBackdrop) 0.66f else 0.96f),
                )
            }

            Spacer(Modifier.height(4.dp))

            // Single-row calibrated CTA bar (concise labels ensure 0 wrapping even with all 5 buttons)
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val resumeMs = if (isSeries) firstEpisode?.resumePositionMs ?: 0L else detail.resumePositionMs
                val canPlay = !isSeries || firstEpisode != null
                val primaryText = when {
                    isSeries && firstEpisode != null && resumeMs > 0L ->
                        "续播 E${firstEpisode.episodeNumber ?: 1} · ${formatDurationMs(resumeMs)}"
                    isSeries && firstEpisode != null ->
                        "播放第 ${firstEpisode.episodeNumber ?: 1} 集"
                    resumeMs > 0L ->
                        "续播 · ${formatDurationMs(resumeMs)}"
                    else -> "立即播放"
                }
                CinemaActionButton(
                    text = primaryText,
                    primary = true,
                    enabled = canPlay,
                    icon = FramaIconKind.PLAY,
                    onClick = { onPlayPrimary(false) },
                    modifier = Modifier.focusRequester(playFocusRequester),
                )
                if (resumeMs > 0L && canPlay) {
                    CinemaActionButton(
                        text = "从头播放",
                        primary = false,
                        icon = FramaIconKind.RESTART,
                        onClick = { onPlayPrimary(true) },
                    )
                }
                if (hasMultiSources) {
                    CinemaActionButton(
                        text = "版本(${detail.mediaSources.size})",
                        primary = false,
                        icon = FramaIconKind.SOURCE,
                        modifier = Modifier.focusRequester(sourceButtonFocus),
                        onClick = onOpenSourcePicker,
                    )
                }
                if (actionVisibility.showFavorite) {
                    val effectiveIsFavorite = parentSeriesDetail?.isFavorite ?: detail.isFavorite
                    val favLabel = if (effectiveIsFavorite) "已收藏" else "收藏"
                    CinemaActionButton(
                        text = favLabel,
                        primary = false,
                        enabled = !mutatingFlags,
                        icon = if (effectiveIsFavorite) FramaIconKind.STAR_FILLED else FramaIconKind.STAR_OUTLINE,
                        onClick = onToggleFavorite,
                    )
                }
                if (actionVisibility.showPlayed) {
                    CinemaActionButton(
                        text = if (detail.isPlayed) "已看" else "标为已看",
                        primary = false,
                        enabled = !mutatingFlags,
                        icon = FramaIconKind.CHECK,
                        onClick = onTogglePlayed,
                    )
                }
            }
        }

        // Dedicated crisp 168x252dp 2:3 right-side poster ONLY when widescreen backdrop is absent
        if (!hasWideBackdrop && !detail.posterUrl.isNullOrBlank()) {
            AsyncImage(
                model = detail.posterUrl,
                contentDescription = detail.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .width(168.dp)
                    .height(252.dp)
                    .clip(RoundedCornerShape(FramaTokens.CardCorner))
                    .background(FramaTokens.SurfaceElevated)
                    .border(1.dp, FramaTokens.HairlineSubtle, RoundedCornerShape(FramaTokens.CardCorner)),
            )
        }
    }
}

@Composable
private fun EpisodeCard(
    episode: EpisodeItem,
    isCurrentItem: Boolean,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val scaleState = animateFloatAsState(
        targetValue = if (focused) FramaTokens.PosterFocusScale else 1.0f,
        animationSpec = tween(durationMillis = 100),
        label = "epScale",
    )
    val shape = RoundedCornerShape(FramaTokens.CardCorner)
    val progress = computeProgressFraction(episode.playedPercentage, episode.resumePositionMs, episode.durationMs)
    val epLabel = buildString {
        if (episode.episodeNumber != null) append("E${episode.episodeNumber} · ")
        append(episode.title)
    }

    Column(
        modifier = Modifier.width(228.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(128.dp)
                .graphicsLayer {
                    val s = scaleState.value
                    scaleX = s
                    scaleY = s
                }
                .cinemaDualRingFocusFrame(
                    focused = focused,
                    unfocusedBorderColor = if (isCurrentItem) FramaTokens.AccentGold else Color(0x16FFFFFF),
                )
                .clip(shape)
                .background(FramaTokens.SurfaceElevated)
                .onFocusChanged { focused = it.isFocused || it.hasFocus }
                .clickable(onClick = onClick),
        ) {
            if (!episode.posterUrl.isNullOrBlank()) {
                AsyncImage(
                    model = episode.posterUrl,
                    contentDescription = epLabel,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color.Transparent, Color(0xBC070709)),
                        ),
                    ),
            )
            val epDurationMs = episode.durationMs
            if (epDurationMs != null) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color(0xC2070709))
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = formatDurationMs(epDurationMs),
                        style = MaterialTheme.typography.labelMedium,
                        color = FramaTokens.TextPrimary,
                    )
                }
            }
            if (progress > 0f) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(10.dp),
                ) {
                    ProgressBarTrack(progress = progress)
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = epLabel,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Medium),
                color = if (focused) FramaTokens.TextPrimary else FramaTokens.TextPrimary.copy(alpha = 0.86f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val epOverview = episode.overview?.takeIf { it.isNotBlank() }
            if (epOverview != null) {
                Text(
                    text = epOverview,
                    style = MaterialTheme.typography.labelMedium,
                    color = FramaTokens.TextMuted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun PersonCreditCard(
    person: PersonCredit,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val scaleState = animateFloatAsState(
        targetValue = if (focused) FramaTokens.PosterFocusScale else 1.0f,
        animationSpec = tween(durationMillis = 100),
        label = "personScale",
    )
    val shape = RoundedCornerShape(FramaTokens.CardCorner)

    Column(
        modifier = Modifier.width(102.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .width(102.dp)
                .height(126.dp)
                .graphicsLayer {
                    val s = scaleState.value
                    scaleX = s
                    scaleY = s
                }
                .cinemaDualRingFocusFrame(focused = focused)
                .clip(shape)
                .background(FramaTokens.SurfaceElevated)
                .onFocusChanged { focused = it.isFocused || it.hasFocus }
                .clickable(onClick = onClick),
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
                    style = MaterialTheme.typography.headlineLarge,
                    color = FramaTokens.TextSecondary,
                )
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = person.name,
                style = MaterialTheme.typography.bodyLarge,
                color = if (focused) FramaTokens.TextPrimary else FramaTokens.TextPrimary.copy(alpha = 0.86f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val sub = person.role?.takeIf { it.isNotBlank() } ?: person.personType
            if (!sub.isNullOrBlank()) {
                Text(
                    text = sub,
                    style = MaterialTheme.typography.labelMedium,
                    color = FramaTokens.TextMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
