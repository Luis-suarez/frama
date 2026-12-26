package io.github.luissuarez.frama.ui

import io.github.luissuarez.frama.domain.MediaCard
import io.github.luissuarez.frama.domain.ServerKind
import io.github.luissuarez.frama.domain.ServerProfile
import io.github.luissuarez.frama.domain.redactSensitiveText
import io.github.luissuarez.frama.ui.theme.FramaTokens
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LibraryAndMultiServerTest {

    @Test
    fun libraryPageSizeDividesSixColumnsCleanlyAndFitsTwoRowsInsideOverscan() {
        assertEquals(6, FramaTokens.LibraryGridColumns)
        assertEquals(6, FramaTokens.PosterGridColumns)
        assertEquals(36, FramaTokens.LibraryPageSize)
        assertEquals(0, FramaTokens.LibraryPageSize % FramaTokens.LibraryGridColumns)

        // Verify 960x540dp safe viewport budget: 2 full 2:3 rows + focus scale stay strictly <= 516dp
        val safeWidthDp = 960f - FramaTokens.OverscanHorizontal.value * 2f
        val gapDp = FramaTokens.LibraryGridColumnGap.value
        val cardWidthDp = (safeWidthDp - gapDp * (FramaTokens.LibraryGridColumns - 1)) / FramaTokens.LibraryGridColumns
        val cardHeightDp = cardWidthDp * 1.5f
        val verticalRowHeightDp = cardHeightDp + FramaTokens.PosterTitleGap.value + 17f
        val twoRowsBottomDp = 58f + 6f + verticalRowHeightDp * 2f + FramaTokens.LibraryGridRowGap.value
        val singleSideExpandDp = cardHeightDp * (FramaTokens.PosterFocusScale - 1f) / 2f
        assertTrue(twoRowsBottomDp <= 516f, "Two rows bottom $twoRowsBottomDp must stay inside 516dp overscan")
        assertTrue(singleSideExpandDp < FramaTokens.PosterTitleGap.value, "Focus expand $singleSideExpandDp must not collide with title")
    }

    @Test
    fun libraryQueryBuildsSortDirectionFiltersAndYearBounds() {
        val q = buildLibraryQuery(
            parentId = "lib-movies",
            startIndex = 36,
            sortOption = LibrarySortOption.RATING,
            sortAscending = false,
            filterOption = LibraryFilterOption.UNWATCHED,
            yearBucket = LibraryYearBucket.ERA_2020S,
        )
        assertEquals("lib-movies", q.parentId)
        assertEquals(36, q.startIndex)
        assertEquals(36, q.limit)
        assertEquals("CommunityRating,SortName", q.sortBy)
        assertEquals("Descending", q.sortOrder)
        assertEquals("IsUnplayed", q.filters)
        assertEquals(2020, q.minYear)
        assertEquals(2023, q.maxYear)

        val qAsc = buildLibraryQuery(
            parentId = "lib-movies",
            startIndex = 0,
            sortOption = LibrarySortOption.TITLE,
            sortAscending = true,
            filterOption = LibraryFilterOption.ALL,
            yearBucket = LibraryYearBucket.ALL,
        )
        assertEquals("Ascending", qAsc.sortOrder)
        assertNull(qAsc.minYear)
        assertNull(qAsc.maxYear)
    }

    @Test
    fun availableFiltersAdaptToMovieAndSeriesLibrariesWithoutClutter() {
        val movieFilters = availableFiltersForLibrary("movies")
        assertFalse(LibraryFilterOption.SERIES in movieFilters)
        assertTrue(LibraryFilterOption.UNWATCHED in movieFilters)
        assertTrue(LibraryFilterOption.FAVORITE in movieFilters)

        val tvFilters = availableFiltersForLibrary("tvshows")
        assertFalse(LibraryFilterOption.MOVIES in tvFilters)
        assertFalse(LibraryFilterOption.BOXSET in tvFilters)
        assertTrue(LibraryFilterOption.UNWATCHED in tvFilters)

        val plexFilters = availableFiltersForLibrary("movies", ServerKind.PLEX)
        assertFalse(LibraryFilterOption.FAVORITE in plexFilters)
        assertFalse(LibraryFilterOption.BOXSET in plexFilters)
        assertTrue(LibraryFilterOption.UNWATCHED in plexFilters)

        val fnosFilters = availableFiltersForLibrary("movies", ServerKind.FNOS)
        assertTrue(LibraryFilterOption.FAVORITE in fnosFilters)
        assertFalse(LibraryFilterOption.BOXSET in fnosFilters)
        assertTrue(LibraryFilterOption.UNWATCHED in fnosFilters)
    }

    @Test
    fun detailActionVisibilityHonorsFourBackendCapabilities() {
        val emby = resolveDetailActionVisibility(ServerKind.EMBY.defaultCapabilities())
        assertTrue(emby.showFavorite)
        assertTrue(emby.showPlayed)

        val jellyfin = resolveDetailActionVisibility(ServerKind.JELLYFIN.defaultCapabilities())
        assertTrue(jellyfin.showFavorite)
        assertTrue(jellyfin.showPlayed)

        val plex = resolveDetailActionVisibility(ServerKind.PLEX.defaultCapabilities())
        assertFalse(plex.showFavorite)
        assertTrue(plex.showPlayed)

        val fnos = resolveDetailActionVisibility(ServerKind.FNOS.defaultCapabilities())
        assertTrue(fnos.showFavorite)
        assertTrue(fnos.showPlayed)
    }

    @Test
    fun nearBottomAutoPrefetchTriggersAtSecondToLastRow() {
        assertFalse(shouldPrefetchNextLibraryPage(focusedIndex = 17, loadedCount = 36, totalCount = 120, loadingMore = false))
        assertTrue(shouldPrefetchNextLibraryPage(focusedIndex = 24, loadedCount = 36, totalCount = 120, loadingMore = false))
        assertFalse(shouldPrefetchNextLibraryPage(focusedIndex = 24, loadedCount = 36, totalCount = 120, loadingMore = false, exhausted = true))
        assertFalse(shouldPrefetchNextLibraryPage(focusedIndex = 30, loadedCount = 36, totalCount = 36, loadingMore = false))
        assertFalse(shouldPrefetchNextLibraryPage(focusedIndex = 30, loadedCount = 36, totalCount = 120, loadingMore = true))
    }

    @Test
    fun gridVerticalMoveLocksExactColumnAndHandlesShortTailRow() {
        // 6 columns, 16 items -> row 0: 0..5, row 1: 6..11, row 2: 12..15
        assertEquals(8, resolveGridVerticalMoveIndex(currentIndex = 2, totalItems = 16, deltaRow = 1))
        assertEquals(2, resolveGridVerticalMoveIndex(currentIndex = 8, totalItems = 16, deltaRow = -1))
        // Pressing Down from col 5 on row 1 (index 11) falls gracefully to last item (15) instead of getting stuck
        assertEquals(15, resolveGridVerticalMoveIndex(currentIndex = 11, totalItems = 16, deltaRow = 1))
        // Pressing Up on row 0 returns null so focus flows up into filter bar
        assertNull(resolveGridVerticalMoveIndex(currentIndex = 3, totalItems = 16, deltaRow = -1))
    }

    @Test
    fun homeCrossRowNavigationEliminatesHorizontalDriftBetweenWideAndPosterRows() {
        // Moving from Wide Continue Watching row (index 0) to unvisited Poster row lands on leftmost visible (0)
        assertEquals(
            0,
            resolveVerticalRowTargetIndex(
                targetRowSize = 12,
                rememberedTargetIndex = null,
                targetFirstVisibleIndex = 0,
                sourceIsSameCardWidth = false,
                sourceVisualColumnOffset = 0,
            ),
        )
        // Moving between two Poster rows preserves column alignment cleanly
        assertEquals(
            4,
            resolveVerticalRowTargetIndex(
                targetRowSize = 12,
                rememberedTargetIndex = null,
                targetFirstVisibleIndex = 2,
                sourceIsSameCardWidth = true,
                sourceVisualColumnOffset = 2,
            ),
        )
        // Returning to a previously visited row restores exact remembered card index
        assertEquals(
            5,
            resolveVerticalRowTargetIndex(
                targetRowSize = 12,
                rememberedTargetIndex = 5,
                targetFirstVisibleIndex = 0,
                sourceIsSameCardWidth = false,
                sourceVisualColumnOffset = 0,
            ),
        )
    }

    @Test
    fun multiServerKindsAndCredentialRedactionCoverAllFourBackends() {
        assertEquals(ServerKind.EMBY, ServerKind.fromStorageKey("emby"))
        assertEquals(ServerKind.JELLYFIN, ServerKind.fromStorageKey("Jellyfin"))
        assertEquals(ServerKind.PLEX, ServerKind.fromStorageKey("plex"))
        assertEquals(ServerKind.FNOS, ServerKind.fromStorageKey("fnos"))
        assertEquals(ServerKind.FNOS, ServerKind.fromStorageKey("feiniu"))

        val redacted = redactSensitiveText(
            "http://nas:32400/file.mkv?X-Plex-Token=PLEX_SECRET_99&X-Emby-Token=EMBY_TOK_66&authx=FNOS_HASH_88&api_key=EMBY_77",
        )
        assertFalse(redacted.contains("PLEX_SECRET_99"))
        assertFalse(redacted.contains("EMBY_TOK_66"))
        assertFalse(redacted.contains("FNOS_HASH_88"))
        assertFalse(redacted.contains("EMBY_77"))
        assertTrue(redacted.contains("X-Plex-Token=REDACTED"))
        assertTrue(redacted.contains("X-Emby-Token=REDACTED"))
        assertTrue(redacted.contains("authx=REDACTED"))
        assertTrue(redacted.contains("api_key=REDACTED"))
    }

    @Test
    fun formatTrackLanguageTagFiltersUndefinedValues() {
        assertEquals(null, formatTrackLanguageTag(null))
        assertEquals(null, formatTrackLanguageTag("   "))
        assertEquals(null, formatTrackLanguageTag("und"))
        assertEquals(null, formatTrackLanguageTag("UND"))
        assertEquals(null, formatTrackLanguageTag("unknown"))
        assertEquals(null, formatTrackLanguageTag("none"))
        assertEquals("ZH", formatTrackLanguageTag(" zh "))
        assertEquals("EN", formatTrackLanguageTag("en"))
    }

    @Test
    fun libraryQueryAppliesCollectionTypeDefaultsAndServerDropdownSelectsAllServersCleanly() {
        val movieQuery = buildLibraryQuery(
            parentId = "lib-cn",
            startIndex = 0,
            sortOption = LibrarySortOption.LAST_PLAYED,
            sortAscending = false,
            filterOption = LibraryFilterOption.FAVORITE,
            yearBucket = LibraryYearBucket.RECENT_2024,
            collectionType = "movies",
        )
        assertEquals("Movie", movieQuery.includeItemTypes)
        assertEquals("IsFavorite", movieQuery.filters)
        assertEquals("DatePlayed,SortName", movieQuery.sortBy)

        val boxsetQuery = buildLibraryQuery(
            parentId = "lib-cn",
            startIndex = 0,
            sortOption = LibrarySortOption.RECENT,
            sortAscending = false,
            filterOption = LibraryFilterOption.BOXSET,
            yearBucket = LibraryYearBucket.ALL,
            collectionType = "movies",
        )
        assertEquals("BoxSet", boxsetQuery.includeItemTypes)

        val tvQuery = buildLibraryQuery(
            parentId = "lib-tv",
            startIndex = 0,
            sortOption = LibrarySortOption.RECENT,
            sortAscending = false,
            filterOption = LibraryFilterOption.ALL,
            yearBucket = LibraryYearBucket.ALL,
            collectionType = "tvshows",
        )
        assertEquals("Series", tvQuery.includeItemTypes)

        val servers = listOf(
            ServerProfile(id = "s1", serverKind = ServerKind.EMBY, name = "alpha", baseUrl = "https://emby-alpha.example.com/", userId = "u1", username = "a", isActive = false),
            ServerProfile(id = "s2", serverKind = ServerKind.EMBY, name = "beta", baseUrl = "https://emby-beta.example.com/", userId = "u2", username = "b", isActive = false),
            ServerProfile(id = "s3", serverKind = ServerKind.FNOS, name = "fnos", baseUrl = "http://192.168.1.10:8005/", userId = "u3", username = "c", isActive = true),
        )
        assertEquals(2, resolveServerDropdownInitialIndex(servers, "s3"))
        assertEquals(0, resolveServerDropdownInitialIndex(servers, "missing"))
        assertEquals("192.168.1.10:8005", formatServerDropdownHost("http://user:pass@192.168.1.10:8005/?api_key=SECRET"))
    }

    @Test
    fun searchFieldAllowsRightEscapeAtEndOfTextEvenAfterImeConsumedBack() {
        // Not editing -> always escapes right to Search button
        assertTrue(shouldEscapeSearchFieldRight(editingQuery = false, selectionEnd = 0, textLength = 3))
        // Editing after Sony IME consumed BACK to hide itself -> cursor at end ("007|") must escape right!
        assertTrue(shouldEscapeSearchFieldRight(editingQuery = true, selectionEnd = 3, textLength = 3))
        // Empty field in editing state also escapes right cleanly
        assertTrue(shouldEscapeSearchFieldRight(editingQuery = true, selectionEnd = 0, textLength = 0))
        // Mid-word caret (e.g. hardware keyboard editing "0|07") stays inside field to move right
        assertFalse(shouldEscapeSearchFieldRight(editingQuery = true, selectionEnd = 1, textLength = 3))
    }

    @Test
    fun searchBrowseSessionPersistsAcrossDetailAndResetsOnServerSwitch() {
        val cards = listOf(
            MediaCard(
                id = "bond-1",
                title = "007：你死我活",
                subtitle = null,
                itemType = "Movie",
                year = 1973,
                rating = 6.7f,
                posterUrl = null,
                backdropUrl = null,
                playedPercentage = null,
            ),
            MediaCard(
                id = "bond-2",
                title = "007：大战皇家赌场",
                subtitle = null,
                itemType = "Movie",
                year = 2006,
                rating = 8.0f,
                posterUrl = null,
                backdropUrl = null,
                playedPercentage = null,
            ),
        )
        val saved = SearchBrowseSessionState(
            serverId = "uhd",
            query = "007",
            filter = SearchMediaFilter.MOVIES,
            submittedQuery = "007",
            results = cards,
            focusedItemId = "bond-2",
            firstVisibleItemIndex = 0,
            firstVisibleItemScrollOffset = 0,
            restoreResultFocusOnReturn = true,
        )

        // Same server preserves query, filter, results, and focus restoration target
        val sameServer = resolveSearchSessionForServer(saved, "uhd")
        assertEquals("007", sameServer.query)
        assertEquals(SearchMediaFilter.MOVIES, sameServer.filter)
        assertEquals(2, sameServer.results.size)
        assertTrue(sameServer.restoreResultFocusOnReturn)
        assertEquals(1, resolveSearchReturnFocusIndex(sameServer.results, sameServer.focusedItemId))
        assertEquals(0, resolveSearchReturnFocusIndex(sameServer.results, "missing-id"))
        assertEquals(null, resolveSearchReturnFocusIndex(emptyList(), "bond-2"))

        // Switching to another server MUST clear previous server's results to prevent cross-server bleed
        val switchedServer = resolveSearchSessionForServer(saved, "fnos")
        assertEquals("fnos", switchedServer.serverId)
        assertEquals("", switchedServer.query)
        assertEquals(SearchMediaFilter.ALL, switchedServer.filter)
        assertEquals(null, switchedServer.submittedQuery)
        assertTrue(switchedServer.results.isEmpty())
        assertFalse(switchedServer.restoreResultFocusOnReturn)
    }
}
