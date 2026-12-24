package com.lshai.cloudscreen

import org.junit.Assert.*
import org.junit.Test

class TvLibraryFilterTest {
    private val f = Favorite("A", "", "s", "1", "https://s", 3)
    private fun h(position: Long, duration: Long, episode: Int, title: String = "A") =
        HistoryEntry(title, "url", position, duration, 0, seriesTitle = title,
            sourceName = "s", vodId = "1", sourceUrl = "https://s", episodeIndex = episode)

    @Test fun unknownAndPartialHistoryNeverFinished() {
        assertTrue(tvHistoryFinished(h(100, 100, 1)))
        assertFalse(tvHistoryFinished(h(99, 100, 1)))
        assertFalse(tvHistoryFinished(h(10, 0, 1)))
        assertEquals(listOf(h(10, 0, 1)), tvFilteredHistory(listOf(h(100, 100, 1), h(10, 0, 1)), TvLibraryFilter.CONTINUE))
    }

    @Test fun favoriteOnlyCompletedAtKnownLastEpisode() {
        assertFalse(tvFavoriteFinished(f, h(100, 100, 1)))
        assertTrue(tvFavoriteFinished(f, h(100, 100, 2)))
        assertFalse(tvFavoriteFinished(f, h(100, 100, -1)))
        assertFalse(tvFavoriteFinished(f.copy(episodeCount = 4, newEpisodes = 1), h(100, 100, 2)))
        assertFalse(tvFavoriteFinished(f, h(100, 100, 2, "Recycled ID")))
        assertFalse(tvFavoriteFinished(f.copy(episodeCount = 0), h(100, 100, 2)))
    }

    @Test fun filtersPreserveOrderAndUpdatesCanMoveFinishedToUnfinished() {
        val second = f.copy(title = "B", vodId = "2")
        assertEquals(listOf(f), tvFilteredFavorites(listOf(second, f), listOf(h(100, 100, 2)), TvLibraryFilter.FINISHED))
        val updated = updatedFavorite(f, 4, 1)
        assertEquals(listOf(updated), tvFilteredFavorites(listOf(second, updated), listOf(h(100, 100, 2)), TvLibraryFilter.UPDATED))
        assertEquals(listOf(second, updated), tvFilteredFavorites(listOf(second, updated), listOf(h(100, 100, 2)), TvLibraryFilter.UNFINISHED))
    }

    @Test fun selectionAndStableRowsRestoreByKey() {
        assertEquals(listOf("a2", "c2", "d2"), tvLibraryStableRefresh(listOf("a1", "b1", "c1"), listOf("d2", "c2", "a2")) { it.substring(0,1) })
        assertEquals(1, tvLibrarySelection(listOf("a","b","c"), listOf("b","c"), 2))
        assertEquals(1, tvLibrarySelection(listOf("a","b","c"), listOf("a","c"), 1))
        assertEquals(-1, tvLibrarySelection(listOf("a"), emptyList(), 0))
    }
}
