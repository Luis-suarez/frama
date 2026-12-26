package io.github.luissuarez.frama.ui

import io.github.luissuarez.frama.domain.HomeData
import io.github.luissuarez.frama.domain.HomeSection
import io.github.luissuarez.frama.domain.ItemDetail
import io.github.luissuarez.frama.domain.MediaCard
import io.github.luissuarez.frama.domain.ServerProfile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HomeProgressSyncTest {

    private fun sampleHome(): HomeData = HomeData(
        activeServer = ServerProfile(
            id = "srv-1",
            name = "Test Emby",
            baseUrl = "https://emby.test/",
            userId = "u-1",
            username = "viewer",
            isActive = true,
        ),
        libraries = emptyList(),
        resumeItems = listOf(
            MediaCard(
                id = "ep-1",
                title = "天帝宝库",
                subtitle = "诛仙",
                itemType = "Episode",
                year = 2024,
                rating = 8.4f,
                posterUrl = null,
                backdropUrl = null,
                playedPercentage = 20.0,
                resumePositionMs = 120_000L,
                durationMs = 600_000L,
            ),
            MediaCard(
                id = "ep-2",
                title = "最终警告",
                subtitle = "偿还",
                itemType = "Episode",
                year = 2023,
                rating = 7.9f,
                posterUrl = null,
                backdropUrl = null,
                playedPercentage = 10.0,
                resumePositionMs = 60_000L,
                durationMs = 600_000L,
            ),
        ),
        latestSections = listOf(
            HomeSection(
                id = "sec-1",
                title = "热门电影",
                items = listOf(
                    MediaCard(
                        id = "mov-1",
                        title = "星际穿越",
                        subtitle = null,
                        itemType = "Movie",
                        year = 2014,
                        rating = 9.4f,
                        posterUrl = null,
                        backdropUrl = null,
                        playedPercentage = null,
                        resumePositionMs = 0L,
                        durationMs = 1_000_000L,
                    ),
                ),
            ),
        ),
    )

    @Test
    fun formatsRatingsWithoutFloatingPointTruncationError() {
        assertEquals("8.4", formatRating(8.4f))
        assertEquals("9.0", formatRating(8.96f))
        assertEquals("7.0", formatRating(7.0f))
    }

    @Test
    fun updatesResumeCardTimestampAndPromotesItemToFront() {
        val updated = applyOptimisticPlaybackProgress(
            home = sampleHome(),
            exit = PlaybackExitSnapshot(
                itemId = "ep-2",
                positionMs = 360_000L,
                durationMs = 600_000L,
            ),
        )

        assertEquals("ep-2", updated.resumeItems.first().id)
        assertEquals(360_000L, updated.resumeItems.first().resumePositionMs)
        assertEquals(60.0, updated.resumeItems.first().playedPercentage)
        assertEquals("ep-1", updated.resumeItems[1].id)
    }

    @Test
    fun promotesNewlyStartedLatestMovieIntoResumeRow() {
        val updated = applyOptimisticPlaybackProgress(
            home = sampleHome(),
            exit = PlaybackExitSnapshot(
                itemId = "mov-1",
                positionMs = 250_000L,
                durationMs = 1_000_000L,
            ),
        )

        assertEquals("mov-1", updated.resumeItems.first().id)
        assertEquals(250_000L, updated.resumeItems.first().resumePositionMs)
        assertEquals(250_000L, updated.latestSections.first().items.first().resumePositionMs)
    }

    @Test
    fun removesItemFromResumeRowWhenFinishedPastCompletionThreshold() {
        val updated = applyOptimisticPlaybackProgress(
            home = sampleHome(),
            exit = PlaybackExitSnapshot(
                itemId = "ep-1",
                positionMs = 582_000L,
                durationMs = 600_000L,
            ),
        )

        assertTrue(updated.resumeItems.none { it.id == "ep-1" })
        assertEquals(listOf("ep-2"), updated.resumeItems.map { it.id })
    }

    @Test
    fun clearsLatestCardResumeWhenMovieFinishes() {
        val updated = applyOptimisticPlaybackProgress(
            home = sampleHome(),
            exit = PlaybackExitSnapshot(
                itemId = "mov-1",
                positionMs = 970_000L,
                durationMs = 1_000_000L,
            ),
        )

        val movie = updated.latestSections.first().items.first()
        assertEquals(0L, movie.resumePositionMs)
        assertNull(movie.playedPercentage)
        assertTrue(updated.resumeItems.none { it.id == "mov-1" })
    }

    @Test
    fun promotesLibraryMovieAndReplacesStaleSeriesEpisodeInResumeRow() {
        // 1) Movie launched from Library/Search (absent from Home) appears immediately at resume index 0.
        val afterLibraryMovie = applyOptimisticPlaybackProgress(
            home = sampleHome(),
            exit = PlaybackExitSnapshot(
                itemId = "mov-lib-99",
                positionMs = 420_000L,
                durationMs = 7_200_000L,
                title = "教父",
                itemType = "Movie",
                year = 1972,
                rating = 9.3f,
                posterUrl = "https://emby.test/poster/99",
                backdropUrl = "https://emby.test/backdrop/99",
            ),
        )
        assertEquals("mov-lib-99", afterLibraryMovie.resumeItems.first().id)
        assertEquals("教父", afterLibraryMovie.resumeItems.first().title)
        assertEquals(420_000L, afterLibraryMovie.resumeItems.first().resumePositionMs)

        // 2) Playing a newer episode of "诛仙" replaces stale "ep-1" instead of duplicating the series.
        val afterNextEpisode = applyOptimisticPlaybackProgress(
            home = afterLibraryMovie,
            exit = PlaybackExitSnapshot(
                itemId = "ep-1-next",
                positionMs = 180_000L,
                durationMs = 2_400_000L,
                title = "第 2 集",
                subtitle = "诛仙",
                itemType = "Episode",
                seriesId = "series-zhuxian",
            ),
        )
        assertEquals("ep-1-next", afterNextEpisode.resumeItems.first().id)
        assertTrue(afterNextEpisode.resumeItems.none { it.id == "ep-1" })
        assertTrue(afterNextEpisode.resumeItems.any { it.id == "ep-2" })
    }

    @Test
    fun optimisticFavoriteAndPlayedImmediatelyUpdateHomeShelves() {
        val detail = ItemDetail(
            id = "mov-fav-1",
            title = "盗梦空间",
            itemType = "Movie",
            overview = null,
            year = 2010,
            rating = 9.2f,
            genres = emptyList(),
            posterUrl = "https://emby.test/poster/inception",
            backdropUrl = null,
            durationMs = 8_880_000L,
            resumePositionMs = 0L,
            playedPercentage = null,
            isPlayed = false,
            isFavorite = true,
            seriesId = null,
            seasonId = null,
            mediaSources = emptyList(),
        )

        val favorited = applyOptimisticFavorite(sampleHome(), detail, isFavorite = true)
        assertEquals(listOf("mov-fav-1"), favorited.favoriteItems.map { it.id })
        assertEquals("盗梦空间", favorited.favoriteItems.first().title)

        // Unfavoriting removes immediately from Home favorites shelf.
        val unfavorited = applyOptimisticFavorite(favorited, detail.copy(isFavorite = false), isFavorite = false)
        assertTrue(unfavorited.favoriteItems.isEmpty())

        // Marking an in-progress item as played immediately clears it from Continue Watching.
        val playedHome = applyOptimisticPlayed(
            home = sampleHome(),
            detail = detail.copy(id = "ep-1", isPlayed = true),
            isPlayed = true,
        )
        assertFalse(playedHome.resumeItems.any { it.id == "ep-1" })
        assertEquals(listOf("ep-2"), playedHome.resumeItems.map { it.id })

        // Short-window optimistic favorite override protects against stale reverse-proxy cache on silent refresh.
        val staleServerHome = sampleHome() // server cache hasn't included mov-fav-1 yet
        val protectedHome = reconcileHomeWithRecentFavoriteOverrides(
            home = staleServerHome,
            overrides = listOf(
                OptimisticFavoriteOverride(
                    serverId = staleServerHome.activeServer.id,
                    detail = detail,
                    isFavorite = true,
                ),
            ),
        )
        assertEquals(listOf("mov-fav-1"), protectedHome.favoriteItems.map { it.id })
    }
}
