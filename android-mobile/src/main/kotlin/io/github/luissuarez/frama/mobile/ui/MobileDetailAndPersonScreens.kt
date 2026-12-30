package io.github.luissuarez.frama.mobile.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import io.github.luissuarez.frama.domain.EpisodeItem
import io.github.luissuarez.frama.domain.ItemDetail
import io.github.luissuarez.frama.domain.MediaSourceSummary
import io.github.luissuarez.frama.domain.OfflineDownloadRecord
import io.github.luissuarez.frama.domain.OfflineDownloadStatus
import io.github.luissuarez.frama.domain.PersonCredit
import io.github.luissuarez.frama.domain.SeasonInfo
import io.github.luissuarez.frama.domain.offlineIsolationKey
import io.github.luissuarez.frama.platform.formatByteSize
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MobileDetailScreen(
    uiState: MobileUiState,
    isolationProfileId: String,
    offlineRecords: Map<String, OfflineDownloadRecord>,
    isTablet: Boolean,
    onBack: () -> Unit,
    onPlay: (
        itemId: String,
        mediaSourceId: String?,
        startFromBeginning: Boolean,
        preferredSourceName: String?,
        preferredSourceBadge: String?,
        offlinePreferredSourceId: String?,
    ) -> Unit,
    onToggleFavorite: () -> Unit,
    onTogglePlayed: () -> Unit,
    onDownloadItem: (EpisodeItem?, String?, String?, String?) -> Unit,
    onDownloadSeason: (primaryEpisodeId: String?, selectedMediaSourceId: String?, preferredSourceName: String?, preferredSourceBadge: String?) -> Unit,
    onRememberSource: (itemId: String, seriesId: String?, source: MediaSourceSummary) -> Unit = { _, _, _ -> },
    onOpenOfflineManager: () -> Unit,
    onSelectSeason: (seriesId: String, seasonId: String) -> Unit,
    onRetryDetail: () -> Unit,
    onOpenPerson: (personId: String, personName: String) -> Unit,
) {
    val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBottom = WindowInsets.navigationBarsIgnoringVisibility.asPaddingValues().calculateBottomPadding()
    val layoutDir = LocalLayoutDirection.current
    val cutoutPad = WindowInsets.displayCutout.asPaddingValues()
    val cutoutHorizontal = maxOf(cutoutPad.calculateStartPadding(layoutDir), cutoutPad.calculateEndPadding(layoutDir))
    val detail = uiState.detail

    if (uiState.detailLoading && detail == null) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MobileTokens.Bg)
                .padding(top = statusTop + 16.dp, start = 16.dp, end = 16.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                MobileCircleIconButton(MobileIcon.BACK, "返回", onBack)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(220.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(MobileTokens.SurfaceElevated),
                )
                MobileStaticPosterSkeletonRow(count = if (isTablet) 5 else 3)
            }
        }
        return
    }

    if (detail == null) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MobileTokens.Bg)
                .padding(top = statusTop + 16.dp, start = 16.dp, end = 16.dp),
        ) {
            MobileCircleIconButton(
                icon = MobileIcon.BACK,
                contentDescription = "返回",
                onClick = onBack,
                modifier = Modifier.align(Alignment.TopStart),
            )
            MobileEmptyState(
                icon = MobileIcon.WARNING,
                title = "无法加载影片详情",
                description = uiState.detailError ?: "未找到该影片信息",
                actionText = "重试",
                onAction = onRetryDetail,
                secondaryActionText = "离线缓存",
                onSecondaryAction = onOpenOfflineManager,
            )
        }
        return
    }

    val effectiveSources = remember(detail.id, uiState.selectedSeasonId, detail.mediaSources, uiState.detailPrimaryEpisodeSources) {
        detail.mediaSources.ifEmpty { uiState.detailPrimaryEpisodeSources }
    }
    val rememberedSourceId = detail.preferredMediaSourceId ?: uiState.detailPrimaryEpisodePreferredSourceId
    var selectedSourceId by remember(detail.id, uiState.selectedSeasonId, rememberedSourceId, effectiveSources) {
        mutableStateOf(
            rememberedSourceId?.takeIf { pref -> effectiveSources.any { it.id == pref } }
                ?: effectiveSources.firstOrNull()?.id,
        )
    }
    var showSourcePicker by remember(detail.id, uiState.selectedSeasonId) { mutableStateOf(false) }
    var userExplicitlySelectedSource by remember(detail.id, uiState.selectedSeasonId) { mutableStateOf(false) }

    val activeSource: MediaSourceSummary? = effectiveSources.firstOrNull { it.id == selectedSourceId }
        ?: effectiveSources.firstOrNull()

    val isSeriesObject = detail.itemType.equals("Series", ignoreCase = true)
    val isSeries = isSeriesObject || uiState.detailSeasons.isNotEmpty()
    val seriesId = if (isSeriesObject) detail.id else detail.seriesId
    val profileId = isolationProfileId
    val serverId = uiState.activeServer?.id.orEmpty()
    val seriesOfflineResumeByEpisodeId = remember(offlineRecords, profileId, serverId, seriesId, uiState.detailEpisodes) {
        if (seriesId.isNullOrBlank() || uiState.detailEpisodes.isEmpty()) {
            emptyMap()
        } else {
            uiState.detailEpisodes.associate { ep ->
                val rec = offlineRecords[offlineIsolationKey(profileId, serverId, seriesId, ep.id)]
                ep.id to MobileAppStateHolder.resolveEffectiveEpisodeResumeMs(0L, rec)
            }
        }
    }
    val primaryEpisode: EpisodeItem? = if (isSeriesObject) {
        MobileAppStateHolder.pickBestEpisodeFromList(
            episodes = uiState.detailEpisodes,
            offlineResumeByEpisodeId = seriesOfflineResumeByEpisodeId,
        )
    } else {
        null
    }
    val primaryPlayTargetId = primaryEpisode?.id ?: detail.id

    // Exact offline isolation key matching: normalize Episode details to (seriesId, episodeId)
    // and never mark an entire series "已缓存" when only another episode is cached.
    val isEpisodeDetail = detail.itemType.equals("Episode", ignoreCase = true) && !detail.seriesId.isNullOrBlank()
    val exactOfflineKey = offlineIsolationKey(
        profileId = profileId,
        serverId = serverId,
        itemId = if (isEpisodeDetail) detail.seriesId!! else detail.id,
        episodeId = when {
            isEpisodeDetail -> detail.id
            detail.itemType.equals("Series", ignoreCase = true) -> primaryEpisode?.id
            else -> null
        },
    )
    val itemOfflineRec = offlineRecords[exactOfflineKey]
    val hasMultiSources = effectiveSources.size > 1
    // Only bind selectedSourceId directly when effectiveSources actually belong to primaryEpisode
    // (or non-series detail). If local offline progress shifted primaryEpisode away from the episode
    // whose specs were loaded (`detailPrimaryEpisodeId`), fall back to name/badge matching so we
    // never leak one episode's MediaSourceId into a sibling episode.
    val sourceBelongsToPrimary = !isSeriesObject ||
        (primaryEpisode != null && primaryEpisode.id == uiState.detailPrimaryEpisodeId)
    val primarySelectedSourceId = if (sourceBelongsToPrimary) selectedSourceId else null
    // When multi-version selection (explicit or remembered) differs from the cached edition,
    // don't mislabel the Download button as "已缓存" — let users replace/cache the selected version.
    val effectiveOfflineRecForAction = itemOfflineRec?.takeIf { rec ->
        !hasMultiSources ||
            !io.github.luissuarez.frama.mobile.platform.MobileOfflineDownloadManager
                .isSwitchingOfflinePreferredVersion(
                    existing = rec,
                    requestedSourceId = primarySelectedSourceId,
                    preferredSourceName = activeSource?.name,
                    preferredSourceBadge = activeSource?.videoBadge,
                )
    }

    // Unified play / download / source-selection lambdas shared by Tablet & Phone layouts
    // so dual-layout action semantics can NEVER drift (eliminates mobile source selection bug).
    //
    // Critical distinction between online explicit `mediaSourceId` and offline-cache preference:
    // - Pass explicit `mediaSourceId` ONLY when the user manually switched sources in this Detail
    //   session (`userExplicitlySelectedSource == true`), so un-picked multi-edition titles NEVER
    //   short-circuit Rust Core's 5G bitrate-cap auto-downscaling or pollute SQLite edition memory.
    // - Pass `offlinePreferredSourceId` / `preferredSourceName` / `preferredSourceBadge` whenever
    //   the user either explicitly switched OR has a persisted `rememberedSourceId`, so re-entering
    //   a Detail page remembered as 4K still avoids silent hijacking by an older 720p offline cache.
    val hasActiveEditionPreference = userExplicitlySelectedSource ||
        (hasMultiSources && !rememberedSourceId.isNullOrBlank())
    val hasActiveOfflineRewatchBookmark = effectiveOfflineRecForAction?.status == OfflineDownloadStatus.COMPLETED &&
        effectiveOfflineRecForAction.cloudCompletedBaseline &&
        effectiveOfflineRecForAction.lastPositionMs > 5_000L
    val handlePrimaryPlay: () -> Unit = {
        // Only force restart from 00:00 on watched standalone movies when there is NO active
        // offline rewatch bookmark (`cloudCompletedBaseline == true && lastPositionMs > 5s`).
        val restartWatchedStandalone = !isSeries && detail.isPlayed && !hasActiveOfflineRewatchBookmark
        onPlay(
            primaryPlayTargetId,
            if (userExplicitlySelectedSource) primarySelectedSourceId else null,
            restartWatchedStandalone,
            if (hasActiveEditionPreference) activeSource?.name else null,
            if (hasActiveEditionPreference) activeSource?.videoBadge else null,
            if (hasActiveEditionPreference) primarySelectedSourceId else null,
        )
    }
    val handlePrimaryDownload: () -> Unit = {
        val status = effectiveOfflineRecForAction?.status
        if (status == OfflineDownloadStatus.COMPLETED ||
            status == OfflineDownloadStatus.DOWNLOADING ||
            status == OfflineDownloadStatus.QUEUED
        ) {
            onOpenOfflineManager()
        } else {
            val useSelectedSource = userExplicitlySelectedSource || hasMultiSources
            onDownloadItem(
                primaryEpisode,
                if (useSelectedSource) primarySelectedSourceId else null,
                if (useSelectedSource) activeSource?.name else null,
                if (useSelectedSource) activeSource?.videoBadge else null,
            )
        }
    }
    val handleSelectSource: (MediaSourceSummary) -> Unit = { src ->
        selectedSourceId = src.id
        userExplicitlySelectedSource = true
        showSourcePicker = false
        val rememberTargetId = if (isSeriesObject) {
            uiState.detailPrimaryEpisodeId ?: primaryPlayTargetId
        } else {
            primaryPlayTargetId
        }
        onRememberSource(rememberTargetId, if (isSeries) seriesId else null, src)
    }
    val handlePlayEpisode: (EpisodeItem) -> Unit = { ep ->
        val epMatchesSpecOwner = ep.id == uiState.detailPrimaryEpisodeId
        onPlay(
            ep.id,
            if (userExplicitlySelectedSource && epMatchesSpecOwner) selectedSourceId else null,
            false,
            if (hasActiveEditionPreference) activeSource?.name else null,
            if (hasActiveEditionPreference) activeSource?.videoBadge else null,
            if (hasActiveEditionPreference && epMatchesSpecOwner) selectedSourceId else null,
        )
    }
    val handleDownloadEpisode: (EpisodeItem) -> Unit = { ep ->
        val epKey = offlineIsolationKey(profileId, serverId, seriesId.orEmpty(), ep.id)
        val useSelectedSource = userExplicitlySelectedSource || hasMultiSources
        val epSourceId = if (useSelectedSource && ep.id == uiState.detailPrimaryEpisodeId) selectedSourceId else null
        val prefName = if (useSelectedSource) activeSource?.name else null
        val prefBadge = if (useSelectedSource) activeSource?.videoBadge else null
        val epRec = offlineRecords[epKey]
        val epSwitchingSource = io.github.luissuarez.frama.mobile.platform.MobileOfflineDownloadManager
            .isSwitchingOfflinePreferredVersion(
                existing = epRec,
                requestedSourceId = epSourceId,
                preferredSourceName = prefName,
                preferredSourceBadge = prefBadge,
            )
        val epManageable = !epSwitchingSource && (
            epRec?.status == OfflineDownloadStatus.COMPLETED ||
                epRec?.status == OfflineDownloadStatus.DOWNLOADING ||
                epRec?.status == OfflineDownloadStatus.QUEUED
            )
        if (epManageable) {
            onOpenOfflineManager()
        } else {
            onDownloadItem(
                ep,
                epSourceId,
                prefName,
                prefBadge,
            )
        }
    }
    val handleDownloadSeason: () -> Unit = {
        val useSelectedSource = userExplicitlySelectedSource || hasMultiSources
        val specOwnerEpId = uiState.detailPrimaryEpisodeId
        onDownloadSeason(
            specOwnerEpId,
            if (useSelectedSource && !specOwnerEpId.isNullOrBlank()) selectedSourceId else null,
            if (useSelectedSource) activeSource?.name else null,
            if (useSelectedSource) activeSource?.videoBadge else null,
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MobileTokens.Bg)
            .testTag("screen_detail"),
    ) {
        if (isTablet) {
            // Tablet 2-column detail layout aligned with `android-mobile.html`:
            // Left 384dp obsidian info rail (`#0A0A0E` + 1dp divider) so all 3 action pills render untruncated.
            Row(modifier = Modifier.fillMaxSize()) {
                Column(
                    modifier = Modifier
                        .width(384.dp)
                        .fillMaxHeight()
                        .background(Color(0xFF0A0A0E))
                        .verticalScroll(rememberScrollState())
                        .padding(
                            top = statusTop + 14.dp,
                            start = 20.dp,
                            end = 20.dp,
                            bottom = navBottom + 28.dp,
                        ),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    MobileTonalButton(text = "返回", icon = MobileIcon.BACK, onClick = onBack)

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        Box(
                            modifier = Modifier
                                .width(114.dp)
                                .aspectRatio(2f / 3f)
                                .clip(RoundedCornerShape(12.dp))
                                .background(MobileTokens.SurfaceElevated)
                                .border(1.dp, MobileTokens.HairlineSubtle, RoundedCornerShape(12.dp)),
                        ) {
                            if (!detail.posterUrl.isNullOrBlank()) {
                                AsyncImage(
                                    model = detail.posterUrl,
                                    contentDescription = detail.title,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = detail.title,
                                fontSize = 21.sp,
                                lineHeight = 26.sp,
                                fontWeight = FontWeight.Bold,
                                color = MobileTokens.TextPrimary,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                            DetailMetaLine(
                                detail = detail,
                                activeSource = activeSource,
                                seasonCount = uiState.detailSeasons.size,
                                episodeCount = uiState.detailEpisodes.size,
                            )
                            if (detail.genres.isNotEmpty()) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                    verticalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    detail.genres.take(3).forEach { genre ->
                                        MobileSpecPill(
                                            text = genre,
                                            textColor = MobileTokens.TextSecondary,
                                            borderColor = MobileTokens.HairlineSubtle,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    DetailCoreActions(
                        detail = detail,
                        primaryEpisode = primaryEpisode,
                        canFavorite = !uiState.kidsBorrowingPersonalServer && uiState.capabilities.supportsFavoriteToggle,
                        canMarkPlayed = !uiState.kidsBorrowingPersonalServer && uiState.capabilities.supportsPlayedToggle,
                        offlineRecord = effectiveOfflineRecForAction,
                        progressOfflineRecord = itemOfflineRec,
                        onPlay = handlePrimaryPlay,
                        onToggleFavorite = onToggleFavorite,
                        onTogglePlayed = onTogglePlayed,
                        onDownload = handlePrimaryDownload,
                    )

                    if (activeSource != null) {
                        SourceSummaryCard(
                            source = activeSource,
                            totalSources = effectiveSources.size,
                            expanded = showSourcePicker,
                            allSources = effectiveSources,
                            onToggleExpand = { showSourcePicker = !showSourcePicker },
                            onSelectSource = handleSelectSource,
                        )
                    }
                }

                // 1dp full-height hairline divider separating left metadata rail and right detail stage
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .fillMaxHeight()
                        .background(MobileTokens.HairlineSubtle),
                )

                LazyColumn(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                    contentPadding = PaddingValues(
                        top = statusTop + 14.dp,
                        start = 26.dp,
                        end = 28.dp,
                        bottom = navBottom + 32.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(22.dp),
                ) {
                    item(key = "tablet_backdrop") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(168.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .background(MobileTokens.SurfaceElevated)
                                .border(1.dp, MobileTokens.HairlineSubtle, RoundedCornerShape(16.dp)),
                        ) {
                            val banner = detail.backdropUrl ?: detail.posterUrl
                            if (!banner.isNullOrBlank()) {
                                AsyncImage(
                                    model = banner,
                                    contentDescription = null,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(
                                        Brush.verticalGradient(
                                            0f to Color.Transparent,
                                            0.55f to Color(0x1F070709),
                                            1f to Color(0x99070709),
                                        ),
                                    ),
                            )
                        }
                    }

                    item(key = "overview") {
                        DetailOverviewSection(detail, showGenres = false)
                    }

                    if (isSeries && !seriesId.isNullOrBlank()) {
                        item(key = "seasons") {
                            DetailSeasonsSection(
                                seriesId = seriesId,
                                profileId = profileId,
                                serverId = serverId,
                                primaryEpisodeId = primaryEpisode?.id,
                                specOwnerEpisodeId = uiState.detailPrimaryEpisodeId,
                                selectedPrimarySourceId = if (userExplicitlySelectedSource || hasMultiSources) selectedSourceId else null,
                                preferredSourceName = if (userExplicitlySelectedSource || hasMultiSources) activeSource?.name else null,
                                preferredSourceBadge = if (userExplicitlySelectedSource || hasMultiSources) activeSource?.videoBadge else null,
                                offlineRecords = offlineRecords,
                                seasons = uiState.detailSeasons,
                                selectedSeasonId = uiState.selectedSeasonId,
                                episodes = uiState.detailEpisodes,
                                loading = uiState.detailEpisodesLoading,
                                errorMessage = uiState.detailEpisodesError,
                                onSelectSeason = onSelectSeason,
                                onPlayEpisode = handlePlayEpisode,
                                onDownloadEpisode = handleDownloadEpisode,
                                onDownloadSeason = handleDownloadSeason,
                            )
                        }
                    }

                    if (detail.people.isNotEmpty() && uiState.capabilities.supportsPersonCredits && !uiState.kidsBorrowingPersonalServer) {
                        item(key = "cast") {
                            DetailCastSection(detail.people, onOpenPerson)
                        }
                    }
                }
            }
        } else {
            // Phone full-bleed single-column detail layout with smooth negative overlap,
            // sticky scrolled obsidian top bar + status-bar guard, and navBar clearance.
            val phoneListState = rememberLazyListState()
            val showStickyHeader by remember {
                derivedStateOf {
                    phoneListState.firstVisibleItemIndex > 0 || phoneListState.firstVisibleItemScrollOffset > 220
                }
            }
            LazyColumn(
                state = phoneListState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = navBottom + 8.dp),
            ) {
                item(key = "phone_hero") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(220.dp)
                            .background(MobileTokens.Surface),
                    ) {
                        val heroArt = detail.backdropUrl ?: detail.posterUrl
                        if (!heroArt.isNullOrBlank()) {
                            AsyncImage(
                                model = heroArt,
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(
                                    Brush.verticalGradient(
                                        0.0f to Color(0xA6070709),
                                        0.32f to Color.Transparent,
                                        0.58f to Color(0x40070709),
                                        0.82f to Color(0xCC070709),
                                        1.0f to MobileTokens.Bg,
                                    ),
                                ),
                        )
                    }
                }

                item(key = "phone_main") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp + cutoutHorizontal),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Text(
                            text = detail.title,
                            fontSize = 24.sp,
                            lineHeight = 30.sp,
                            fontWeight = FontWeight.Bold,
                            color = MobileTokens.TextPrimary,
                        )
                        DetailMetaLine(
                            detail = detail,
                            activeSource = activeSource,
                            seasonCount = uiState.detailSeasons.size,
                            episodeCount = uiState.detailEpisodes.size,
                        )
                        DetailCoreActions(
                            detail = detail,
                            primaryEpisode = primaryEpisode,
                            canFavorite = !uiState.kidsBorrowingPersonalServer && uiState.capabilities.supportsFavoriteToggle,
                            canMarkPlayed = !uiState.kidsBorrowingPersonalServer && uiState.capabilities.supportsPlayedToggle,
                            offlineRecord = effectiveOfflineRecForAction,
                            progressOfflineRecord = itemOfflineRec,
                            onPlay = handlePrimaryPlay,
                            onToggleFavorite = onToggleFavorite,
                            onTogglePlayed = onTogglePlayed,
                            onDownload = handlePrimaryDownload,
                        )

                        if (activeSource != null) {
                            SourceSummaryCard(
                                source = activeSource,
                                totalSources = effectiveSources.size,
                                expanded = showSourcePicker,
                                allSources = effectiveSources,
                                onToggleExpand = { showSourcePicker = !showSourcePicker },
                                onSelectSource = handleSelectSource,
                            )
                        }

                        DetailOverviewSection(detail)

                        if (isSeries && !seriesId.isNullOrBlank()) {
                            DetailSeasonsSection(
                                seriesId = seriesId,
                                profileId = profileId,
                                serverId = serverId,
                                primaryEpisodeId = primaryEpisode?.id,
                                specOwnerEpisodeId = uiState.detailPrimaryEpisodeId,
                                selectedPrimarySourceId = if (userExplicitlySelectedSource || hasMultiSources) selectedSourceId else null,
                                preferredSourceName = if (userExplicitlySelectedSource || hasMultiSources) activeSource?.name else null,
                                preferredSourceBadge = if (userExplicitlySelectedSource || hasMultiSources) activeSource?.videoBadge else null,
                                offlineRecords = offlineRecords,
                                seasons = uiState.detailSeasons,
                                selectedSeasonId = uiState.selectedSeasonId,
                                episodes = uiState.detailEpisodes,
                                loading = uiState.detailEpisodesLoading,
                                errorMessage = uiState.detailEpisodesError,
                                onSelectSeason = onSelectSeason,
                                onPlayEpisode = handlePlayEpisode,
                                onDownloadEpisode = handleDownloadEpisode,
                                onDownloadSeason = handleDownloadSeason,
                            )
                        }

                        if (detail.people.isNotEmpty() && uiState.capabilities.supportsPersonCredits && !uiState.kidsBorrowingPersonalServer) {
                            DetailCastSection(detail.people, onOpenPerson)
                        }
                    }
                }
            }

            // Sticky top bar aligned with android-mobile.html: transparent over Hero, solid obsidian + title when scrolled
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .background(if (showStickyHeader) Color(0xF20A0A0E) else Color.Transparent),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            top = statusTop + 8.dp,
                            bottom = 8.dp,
                            start = 16.dp + cutoutHorizontal,
                            end = 16.dp + cutoutHorizontal,
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    MobileCircleIconButton(
                        icon = MobileIcon.BACK,
                        contentDescription = "返回上一页",
                        onClick = onBack,
                        containerColor = if (showStickyHeader) Color.Transparent else Color(0xCC0E0E14),
                        borderColor = if (showStickyHeader) Color.Transparent else MobileTokens.Hairline,
                    )
                    if (showStickyHeader) {
                        Text(
                            text = detail.title,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            color = MobileTokens.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                if (showStickyHeader) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(MobileTokens.HairlineSubtle),
                    )
                }
            }

            // Bottom gesture-bar protection gradient so scrolled text cleanly fades before white pill bar
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(navBottom + 24.dp)
                    .background(
                        Brush.verticalGradient(
                            0.0f to Color.Transparent,
                            0.55f to Color(0xCC070709),
                            1.0f to MobileTokens.Bg,
                        ),
                    ),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DetailMetaLine(
    detail: ItemDetail,
    activeSource: MediaSourceSummary?,
    seasonCount: Int = 0,
    episodeCount: Int = 0,
) {
    val isSeriesContainer = detail.itemType.equals("Series", ignoreCase = true)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            detail.rating?.takeIf { it > 0f }?.let { r ->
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
            detail.year?.let { Text(it.toString(), fontSize = 13.sp, color = MobileTokens.TextSecondary) }
            if (isSeriesContainer) {
                val seriesSummary = buildList {
                    if (seasonCount > 0) add("共 $seasonCount 季")
                    if (episodeCount > 0) add("本季 $episodeCount 集")
                }.joinToString(" · ")
                if (seriesSummary.isNotEmpty()) {
                    Text(seriesSummary, fontSize = 13.sp, color = MobileTokens.TextSecondary)
                }
            } else {
                val dur = formatDurationBadge(detail.durationMs)
                if (dur.isNotEmpty()) {
                    Text(dur, fontSize = 13.sp, color = MobileTokens.TextSecondary)
                }
            }
        }
        if (activeSource != null) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                activeSource.videoBadge?.takeIf { it.isNotBlank() }?.let { badge ->
                    MobileSpecPill(
                        text = badge,
                        textColor = MobileTokens.AccentGold,
                        borderColor = Color(0x78F5C542),
                    )
                }
                activeSource.container?.takeIf { it.isNotBlank() }?.let { c ->
                    val playbackModeLabel = if (activeSource.supportsDirectPlay && !c.equals("iso", ignoreCase = true)) {
                        "原画直出"
                    } else {
                        "兼容播放"
                    }
                    MobileSpecPill(text = "${c.uppercase(Locale.ROOT)} · $playbackModeLabel")
                }
            }
        }
    }
}

@Composable
private fun DetailCoreActions(
    detail: ItemDetail,
    primaryEpisode: EpisodeItem?,
    canFavorite: Boolean,
    canMarkPlayed: Boolean,
    offlineRecord: OfflineDownloadRecord?,
    progressOfflineRecord: OfflineDownloadRecord? = offlineRecord,
    onPlay: () -> Unit,
    onToggleFavorite: () -> Unit,
    onTogglePlayed: () -> Unit,
    onDownload: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val isSeriesContext = primaryEpisode != null
        val offlineCompletedRec = progressOfflineRecord
            ?.takeIf { it.status == OfflineDownloadStatus.COMPLETED }
        val offlineResumeMs = offlineCompletedRec?.lastPositionMs ?: 0L
        val hasOfflineRewatch = offlineCompletedRec?.cloudCompletedBaseline == true && offlineResumeMs > 5_000L
        val playLabel = if (primaryEpisode != null) {
            val epTag = MobileAppStateHolder.formatSeasonEpisodeCode(
                primaryEpisode.seasonNumber,
                primaryEpisode.episodeNumber,
            )
            val epNotWatched = (primaryEpisode.playedPercentage ?: 0.0) < 95.0
            val mergedResumeMs = when {
                epNotWatched -> maxOf(primaryEpisode.resumePositionMs, offlineResumeMs)
                hasOfflineRewatch -> offlineResumeMs
                else -> 0L
            }
            when {
                mergedResumeMs > 5_000L && !epNotWatched -> "继续重播 $epTag · ${formatMobileTimeMs(mergedResumeMs)}"
                mergedResumeMs > 5_000L -> "继续播放 $epTag · ${formatMobileTimeMs(mergedResumeMs)}"
                else -> "播放 $epTag"
            }
        } else {
            val mergedMovieResumeMs = when {
                !detail.isPlayed -> maxOf(detail.resumePositionMs, offlineResumeMs)
                hasOfflineRewatch -> offlineResumeMs
                else -> 0L
            }
            when {
                mergedMovieResumeMs > 5_000L && detail.isPlayed -> "继续重播 · ${formatMobileTimeMs(mergedMovieResumeMs)}"
                mergedMovieResumeMs > 5_000L -> "继续播放 · ${formatMobileTimeMs(mergedMovieResumeMs)}"
                else -> "播放正片"
            }
        }
        MobilePrimaryCtaButton(
            text = playLabel,
            icon = MobileIcon.PLAY,
            onClick = onPlay,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("btn_detail_play"),
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (canFavorite) {
                MobileTonalButton(
                    text = if (detail.isFavorite) "已收藏" else "收藏",
                    icon = if (detail.isFavorite) MobileIcon.HEART_FILLED else MobileIcon.HEART,
                    activeColor = if (detail.isFavorite) MobileTokens.FavoriteRose else null,
                    activeBg = if (detail.isFavorite) MobileTokens.FavoriteRoseBg else null,
                    activeBorder = if (detail.isFavorite) MobileTokens.FavoriteRoseBorder else null,
                    onClick = onToggleFavorite,
                    horizontalPadding = 8.dp,
                    iconSpacing = 5.dp,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("btn_detail_favorite"),
                )
            }
            if (canMarkPlayed) {
                val playedText = when {
                    isSeriesContext && detail.isPlayed -> "全剧已看"
                    detail.isPlayed -> "已观看"
                    else -> "标已看"
                }
                val playedA11y = when {
                    isSeriesContext && detail.isPlayed -> "取消全剧已观看标记"
                    isSeriesContext -> "全剧标记为已观看"
                    detail.isPlayed -> "取消已观看标记"
                    else -> "标记为已观看"
                }
                MobileTonalButton(
                    text = playedText,
                    icon = MobileIcon.CHECK,
                    activeColor = if (detail.isPlayed) MobileTokens.Success else null,
                    activeBg = if (detail.isPlayed) Color(0x244ADE80) else null,
                    activeBorder = if (detail.isPlayed) Color(0x6B4ADE80) else null,
                    onClick = onTogglePlayed,
                    horizontalPadding = 8.dp,
                    iconSpacing = 4.dp,
                    modifier = Modifier
                        .weight(1f)
                        .semantics(mergeDescendants = true) {
                            stateDescription = playedA11y
                        }
                        .testTag("btn_detail_played"),
                )
            }
            val dlStatus = offlineRecord?.status
            val dlText = when (dlStatus) {
                OfflineDownloadStatus.COMPLETED -> "已缓存"
                OfflineDownloadStatus.DOWNLOADING -> "${(offlineRecord.progressFraction * 100).toInt()}%"
                OfflineDownloadStatus.QUEUED -> "排队中"
                OfflineDownloadStatus.PAUSED -> "继续缓存"
                OfflineDownloadStatus.FAILED -> "重试缓存"
                null -> if (isSeriesContext) "缓存本集" else "离线缓存"
            }
            val dlA11y = when (dlStatus) {
                OfflineDownloadStatus.COMPLETED -> if (isSeriesContext) "本集已完成离线缓存，点击管理" else "影片已完成离线缓存，点击管理"
                OfflineDownloadStatus.DOWNLOADING -> "正在离线缓存 ${(offlineRecord.progressFraction * 100).toInt()}%，点击管理"
                OfflineDownloadStatus.QUEUED -> "正在排队等待离线缓存，点击管理"
                OfflineDownloadStatus.PAUSED -> "离线缓存已暂停，点击继续下载"
                OfflineDownloadStatus.FAILED -> "离线缓存失败，点击重试下载"
                null -> if (isSeriesContext) "离线缓存本集" else "离线缓存影片"
            }
            val dlIcon = when (dlStatus) {
                OfflineDownloadStatus.COMPLETED -> MobileIcon.CHECK
                else -> MobileIcon.DOWNLOAD
            }
            val dlActiveColor = when (dlStatus) {
                OfflineDownloadStatus.COMPLETED -> MobileTokens.Success
                OfflineDownloadStatus.DOWNLOADING,
                OfflineDownloadStatus.QUEUED,
                OfflineDownloadStatus.PAUSED,
                -> MobileTokens.AccentGold
                OfflineDownloadStatus.FAILED -> MobileTokens.Error
                null -> null
            }
            val dlActiveBg = when (dlStatus) {
                OfflineDownloadStatus.COMPLETED -> Color(0x244ADE80)
                OfflineDownloadStatus.DOWNLOADING,
                OfflineDownloadStatus.QUEUED,
                OfflineDownloadStatus.PAUSED,
                -> Color(0x1FF5C542)
                OfflineDownloadStatus.FAILED -> Color(0x1FFF6B6B)
                null -> null
            }
            val dlActiveBorder = when (dlStatus) {
                OfflineDownloadStatus.COMPLETED -> Color(0x6B4ADE80)
                OfflineDownloadStatus.DOWNLOADING,
                OfflineDownloadStatus.QUEUED,
                OfflineDownloadStatus.PAUSED,
                -> Color(0x55F5C542)
                OfflineDownloadStatus.FAILED -> Color(0x66FF6B6B)
                null -> null
            }
            MobileTonalButton(
                text = dlText,
                icon = dlIcon,
                activeColor = dlActiveColor,
                activeBg = dlActiveBg,
                activeBorder = dlActiveBorder,
                onClick = onDownload,
                horizontalPadding = 8.dp,
                iconSpacing = 4.dp,
                modifier = Modifier
                    .weight(1f)
                    .semantics(mergeDescendants = true) {
                        stateDescription = dlA11y
                    }
                    .testTag("btn_detail_offline"),
            )
        }
    }
}

@Composable
private fun SourceSummaryCard(
    source: MediaSourceSummary,
    totalSources: Int,
    expanded: Boolean,
    allSources: List<MediaSourceSummary>,
    onToggleExpand: () -> Unit,
    onSelectSource: (MediaSourceSummary) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(MobileTokens.Surface)
            .border(1.dp, MobileTokens.HairlineSubtle, RoundedCornerShape(14.dp)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 56.dp)
                .clickable(enabled = totalSources > 1, role = Role.Button, onClick = onToggleExpand)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "当前片源（共 $totalSources 个版本）",
                    fontSize = 11.5.sp,
                    color = MobileTokens.TextMuted,
                )
                Text(
                    text = source.name,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MobileTokens.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val spec = listOfNotNull(
                    source.bitrate?.takeIf { it > 0L }?.let { String.format(Locale.US, "%.1f Mbps", it / 1_000_000.0) },
                    source.sizeBytes?.takeIf { it > 0L }?.let(::formatByteSize),
                    source.container?.uppercase(Locale.ROOT)?.let { c ->
                        val mode = if (source.supportsDirectPlay && !c.equals("ISO", ignoreCase = true)) {
                            "原画直出"
                        } else {
                            "兼容播放"
                        }
                        "$c · $mode"
                    },
                ).joinToString(" · ")
                if (spec.isNotEmpty()) {
                    Text(text = spec, fontSize = 11.5.sp, color = MobileTokens.TextSecondary)
                }
            }
            if (totalSources > 1) {
                MobileVectorIcon(
                    icon = if (expanded) MobileIcon.CHEVRON_DOWN else MobileIcon.CHEVRON_RIGHT,
                    tint = MobileTokens.TextSecondary,
                    size = 18.dp,
                )
            }
        }

        if (expanded && allSources.size > 1) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 10.dp, end = 10.dp, bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                allSources.forEach { candidate ->
                    val selected = candidate.id == source.id
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = MobileTokens.MinTouchTarget)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (selected) Color(0x1CF5C542) else MobileTokens.SurfaceElevated)
                            .border(
                                1.dp,
                                if (selected) Color(0x88F5C542) else MobileTokens.HairlineSubtle,
                                RoundedCornerShape(10.dp),
                            )
                            .clickable { onSelectSource(candidate) }
                            .semantics {
                                role = Role.RadioButton
                                this.selected = selected
                            }
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = candidate.name,
                            fontSize = 13.sp,
                            color = MobileTokens.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (selected) {
                            MobileVectorIcon(MobileIcon.CHECK, MobileTokens.AccentGold, size = 16.dp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DetailOverviewSection(
    detail: ItemDetail,
    showGenres: Boolean = true,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("剧情简介", style = MaterialTheme.typography.titleMedium, color = MobileTokens.TextPrimary)
        Text(
            text = detail.overview?.takeIf { it.isNotBlank() } ?: "媒体服务器暂无该影片的剧情简介。",
            style = MaterialTheme.typography.bodyLarge,
            color = MobileTokens.TextSecondary,
        )
        if (showGenres && detail.genres.isNotEmpty()) {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                detail.genres.forEach { g -> MobileSpecPill(text = g) }
            }
        }
    }
}

@Composable
private fun DetailSeasonsSection(
    seriesId: String,
    profileId: String,
    serverId: String,
    primaryEpisodeId: String? = null,
    specOwnerEpisodeId: String? = primaryEpisodeId,
    selectedPrimarySourceId: String? = null,
    preferredSourceName: String? = null,
    preferredSourceBadge: String? = null,
    offlineRecords: Map<String, OfflineDownloadRecord>,
    seasons: List<SeasonInfo>,
    selectedSeasonId: String?,
    episodes: List<EpisodeItem>,
    loading: Boolean,
    errorMessage: String?,
    onSelectSeason: (seriesId: String, seasonId: String) -> Unit,
    onPlayEpisode: (EpisodeItem) -> Unit,
    onDownloadEpisode: (EpisodeItem) -> Unit,
    onDownloadSeason: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("剧集选集", style = MaterialTheme.typography.titleMedium, color = MobileTokens.TextPrimary)
            if (episodes.size > 1) {
                Box(
                    modifier = Modifier
                        .defaultMinSize(minHeight = MobileTokens.MinTouchTarget)
                        .clickable(onClick = onDownloadSeason)
                        .clearAndSetSemantics {
                            role = Role.Button
                            contentDescription = "一键离线缓存当前季全部分集"
                        },
                    contentAlignment = Alignment.CenterEnd,
                ) {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(MobileTokens.Surface)
                            .border(1.dp, MobileTokens.HairlineSubtle, RoundedCornerShape(999.dp))
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        MobileVectorIcon(MobileIcon.DOWNLOAD, MobileTokens.AccentGold, size = 13.dp)
                        Text("缓存本季", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = MobileTokens.TextPrimary)
                    }
                }
            }
        }
        if (seasons.size > 1) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                seasons.forEach { s ->
                    val selected = s.id == selectedSeasonId
                    Box(
                        modifier = Modifier
                            .defaultMinSize(
                                minWidth = MobileTokens.MinTouchTarget,
                                minHeight = MobileTokens.MinTouchTarget,
                            )
                            .clickable { onSelectSeason(seriesId, s.id) }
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
                                .background(if (selected) Color(0x26F5C542) else MobileTokens.Surface)
                                .border(
                                    1.dp,
                                    if (selected) Color(0x73F5C542) else MobileTokens.HairlineSubtle,
                                    RoundedCornerShape(999.dp),
                                )
                                .padding(horizontal = 14.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = s.title,
                                fontSize = 12.5.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                color = if (selected) MobileTokens.AccentGold else MobileTokens.TextSecondary,
                            )
                        }
                    }
                }
            }
        }

        if (loading) {
            Text("正在加载分集列表…", fontSize = 13.sp, color = MobileTokens.TextMuted)
        } else if (errorMessage != null && episodes.isEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(MobileTokens.Surface)
                    .border(1.dp, MobileTokens.HairlineSubtle, RoundedCornerShape(12.dp))
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = errorMessage,
                    fontSize = 12.5.sp,
                    color = MobileTokens.TextSecondary,
                    modifier = Modifier.weight(1f),
                )
                if (!selectedSeasonId.isNullOrBlank()) {
                    MobileTonalButton(
                        text = "重试",
                        onClick = { onSelectSeason(seriesId, selectedSeasonId) },
                    )
                }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                episodes.forEach { ep ->
                    val rawEpOffline = offlineRecords[offlineIsolationKey(profileId, serverId, seriesId, ep.id)]
                    val epSourceId = if (ep.id == specOwnerEpisodeId) selectedPrimarySourceId else null
                    val epOfflineForAction = rawEpOffline?.takeUnless { rec ->
                        io.github.luissuarez.frama.mobile.platform.MobileOfflineDownloadManager
                            .isSwitchingOfflinePreferredVersion(
                                existing = rec,
                                requestedSourceId = epSourceId,
                                preferredSourceName = preferredSourceName,
                                preferredSourceBadge = preferredSourceBadge,
                            )
                    }
                    EpisodeRowCard(
                        episode = ep,
                        isPrimaryNext = ep.id == primaryEpisodeId,
                        offlineRecord = epOfflineForAction,
                        progressOfflineRecord = rawEpOffline,
                        onPlay = { onPlayEpisode(ep) },
                        onDownload = { onDownloadEpisode(ep) },
                    )
                }
            }
        }
    }
}

@Composable
private fun EpisodeRowCard(
    episode: EpisodeItem,
    isPrimaryNext: Boolean = false,
    offlineRecord: OfflineDownloadRecord?,
    progressOfflineRecord: OfflineDownloadRecord? = offlineRecord,
    onPlay: () -> Unit,
    onDownload: () -> Unit,
) {
    val effectiveResumeMs = MobileAppStateHolder.resolveEffectiveEpisodeResumeMs(
        cloudResumeMs = episode.resumePositionMs,
        offlineRecord = progressOfflineRecord,
    )
    val effectiveDurationMs = episode.durationMs?.takeIf { it > 0L } ?: progressOfflineRecord?.durationMs?.takeIf { it > 0L }
    val resumePct = if (effectiveDurationMs != null && effectiveDurationMs > 0L && effectiveResumeMs > 0L) {
        (effectiveResumeMs.toDouble() / effectiveDurationMs.toDouble() * 100.0).coerceIn(0.0, 100.0)
    } else {
        null
    }
    val cloudPct = episode.playedPercentage?.coerceIn(0.0, 100.0)
    val computedPct = when {
        cloudPct != null && resumePct != null -> maxOf(cloudPct, resumePct)
        else -> cloudPct ?: resumePct
    }
    val watched = computedPct != null && computedPct >= 95.0
    val offlineRewatchMs = progressOfflineRecord
        ?.takeIf { it.status == OfflineDownloadStatus.COMPLETED && it.cloudCompletedBaseline && it.lastPositionMs > 5_000L }
        ?.lastPositionMs
        ?: 0L
    val offlineRewatchPct = if (offlineRewatchMs > 5_000L && effectiveDurationMs != null && effectiveDurationMs > 0L) {
        (offlineRewatchMs.toDouble() / effectiveDurationMs.toDouble() * 100.0).coerceIn(1.0, 98.0)
    } else {
        null
    }
    val inProgress = (!watched && ((computedPct != null && computedPct > 1.0) || effectiveResumeMs > 5_000L)) ||
        (watched && offlineRewatchMs > 5_000L)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(if (isPrimaryNext) Color(0x16F5C542) else MobileTokens.Surface)
            .border(
                1.dp,
                if (isPrimaryNext) Color(0x66F5C542) else MobileTokens.HairlineSubtle,
                RoundedCornerShape(14.dp),
            )
            .clickable(role = Role.Button, onClick = onPlay)
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .width(104.dp)
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(9.dp))
                .background(MobileTokens.SurfaceElevated),
        ) {
            if (!episode.posterUrl.isNullOrBlank()) {
                AsyncImage(
                    model = episode.posterUrl,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            if (watched) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(5.dp)
                        .size(18.dp)
                        .clip(CircleShape)
                        .background(Color(0xCC0A0A0E)),
                    contentAlignment = Alignment.Center,
                ) {
                    MobileVectorIcon(MobileIcon.CHECK, MobileTokens.Success, size = 11.dp)
                }
            }
            if (inProgress) {
                val barPct = if (watched && offlineRewatchPct != null) offlineRewatchPct else (computedPct ?: 4.0)
                val frac = (barPct / 100.0).toFloat().coerceIn(0.04f, 0.98f)
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(3.dp)
                        .background(Color(0x55000000)),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(frac)
                            .background(MobileTokens.AccentGold),
                    )
                }
            }
        }

        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            val numPrefix = episode.episodeNumber?.let { "$it. " }.orEmpty()
            Text(
                text = "$numPrefix${episode.title}",
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = MobileTokens.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val meta = buildString {
                val s = episode.seasonNumber
                val e = episode.episodeNumber
                if (s != null && e != null) append(MobileAppStateHolder.formatSeasonEpisodeCode(s, e))
                val dur = formatDurationBadge(episode.durationMs)
                if (dur.isNotEmpty()) {
                    if (isNotEmpty()) append(" · ")
                    append(dur)
                }
                if (watched && offlineRewatchMs > 5_000L) {
                    append(" · 离线重看 ${formatMobileTimeMs(offlineRewatchMs)}")
                } else if (watched) {
                    append(" · 已看完")
                } else if (effectiveResumeMs > 5_000L) {
                    append(" · 续播 ${formatMobileTimeMs(effectiveResumeMs)}")
                }
            }
            Text(text = meta, fontSize = 11.5.sp, color = MobileTokens.TextMuted, maxLines = 1)
            if (!episode.overview.isNullOrBlank()) {
                Text(
                    text = episode.overview!!,
                    fontSize = 11.5.sp,
                    color = MobileTokens.TextSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        val epStatus = offlineRecord?.status
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .clickable(role = Role.Button, onClick = onDownload)
                .semantics {
                    contentDescription = when (epStatus) {
                        OfflineDownloadStatus.COMPLETED -> "${episode.title} 已离线缓存，点击管理"
                        OfflineDownloadStatus.DOWNLOADING -> "${episode.title} 正在缓存 ${(offlineRecord.progressFraction * 100).toInt()}%，点击管理"
                        OfflineDownloadStatus.QUEUED -> "${episode.title} 排队等待缓存，点击管理"
                        OfflineDownloadStatus.PAUSED -> "${episode.title} 缓存已暂停，点击继续下载"
                        OfflineDownloadStatus.FAILED -> "${episode.title} 缓存失败，点击重试"
                        null -> "离线缓存 ${episode.title}"
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            when (epStatus) {
                OfflineDownloadStatus.COMPLETED -> Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(Color(0x244ADE80))
                        .border(1.dp, Color(0x6B4ADE80), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    MobileVectorIcon(MobileIcon.CHECK, MobileTokens.Success, size = 14.dp)
                }
                OfflineDownloadStatus.DOWNLOADING -> Text(
                    text = "${(offlineRecord.progressFraction * 100).toInt()}%",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MobileTokens.AccentGold,
                )
                OfflineDownloadStatus.QUEUED -> Text(
                    text = "排队",
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MobileTokens.AccentGold,
                )
                OfflineDownloadStatus.PAUSED -> Text(
                    text = "续传",
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MobileTokens.AccentGold,
                )
                OfflineDownloadStatus.FAILED -> Text(
                    text = "重试",
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MobileTokens.Error,
                )
                null -> MobileVectorIcon(MobileIcon.DOWNLOAD, MobileTokens.TextSecondary, size = 18.dp)
            }
        }
    }
}

@Composable
private fun DetailCastSection(
    people: List<PersonCredit>,
    onOpenPerson: (personId: String, personName: String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("演职员", style = MaterialTheme.typography.titleMedium, color = MobileTokens.TextPrimary)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(people.take(16), key = { "${it.id}_${it.name}" }) { person ->
                Column(
                    modifier = Modifier
                        .width(84.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(role = Role.Button) { onOpenPerson(person.id, person.name) }
                        .padding(vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(64.dp)
                            .clip(CircleShape)
                            .background(MobileTokens.SurfaceElevated)
                            .border(1.dp, MobileTokens.HairlineSubtle, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (!person.imageUrl.isNullOrBlank()) {
                            AsyncImage(
                                model = person.imageUrl,
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else {
                            Text(
                                text = person.name.take(1),
                                fontSize = 18.sp,
                                fontWeight = FontWeight.Bold,
                                color = MobileTokens.TextSecondary,
                                modifier = Modifier.clearAndSetSemantics {},
                            )
                        }
                    }
                    Text(
                        text = person.name,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = MobileTokens.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!person.role.isNullOrBlank()) {
                        Text(
                            text = person.role!!,
                            fontSize = 11.sp,
                            color = MobileTokens.TextMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

// ======================== Person Credits Screen ========================

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MobilePersonScreen(
    uiState: MobileUiState,
    isTablet: Boolean,
    onBack: () -> Unit,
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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MobileTokens.Bg)
            .padding(top = statusTop + if (isTablet) 14.dp else 10.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = horizontalPad, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            MobileCircleIconButton(MobileIcon.BACK, "返回", onBack)
            Column {
                Text(
                    text = uiState.personName.ifBlank { "演职员作品" },
                    style = MaterialTheme.typography.titleLarge,
                    color = MobileTokens.TextPrimary,
                )
                Text(
                    text = "共 ${uiState.personItems.size} 部关联作品",
                    fontSize = 12.sp,
                    color = MobileTokens.TextMuted,
                )
            }
        }

        Spacer(Modifier.height(10.dp))

        if (uiState.personLoading) {
            Box(modifier = Modifier.padding(horizontal = horizontalPad)) {
                MobileStaticPosterSkeletonRow(count = columns)
            }
        } else if (uiState.personItems.isEmpty()) {
            MobileEmptyState(
                icon = MobileIcon.PERSON,
                title = "暂无其他关联作品",
                description = "当前服务器片库中未检索到该演职员的其他影片。",
            )
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(columns),
                contentPadding = PaddingValues(
                    start = horizontalPad,
                    end = horizontalPad,
                    top = 10.dp,
                    bottom = navBottom + 32.dp,
                ),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(uiState.personItems, key = { it.id }) { card ->
                    MobilePosterCard(item = card, onClick = { onOpenDetail(card.id) })
                }
            }
        }
    }
}
