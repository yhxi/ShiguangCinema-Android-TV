package com.lshai.cloudscreen
import org.junit.Assert.*
import org.junit.Test

class HomeLibraryPolicyTest {
    @Test fun recommendScopeIncludesServerTypeAndTag() {
        val key = recommendationCacheIdentity("https://one", "movie", "top")
        assertEquals(key, recommendationCacheIdentity("https://one/", "movie", "top"))
        assertNotEquals(key, recommendationCacheIdentity("https://two", "movie", "top"))
        assertNotEquals(key, recommendationCacheIdentity("https://one", "tv", "top"))
        assertNotEquals(key, recommendationCacheIdentity("https://one", "movie", ""))
    }
    @Test fun rankRewardsSuccessAndDecaysToNeutral() {
        val now = 500_000L
        var good = SearchRankSample()
        var bad = SearchRankSample()
        repeat(8) { good = good.updated(true, 500, now); bad = bad.updated(false, 15_000, now) }
        assertTrue(good.rank(now) > 0.0)
        assertTrue(bad.rank(now) < 0.0)
        assertEquals(0.0, bad.rank(now + 8 * 86_400_000L), 0.001)
    }
    private val old = Favorite("same", "", "s", "1", "https://s", 10)
    @Test fun legacySourceIdentityMatchesEnrichedRecordButNotOtherWork() {
        val enriched = old.copy(year = "2024", typeName = "series")
        assertTrue(sameFavorite(old, enriched))
        assertFalse(sameFavorite(enriched, enriched.copy(vodId = "2", year = "2023")))
        assertFalse(sameFavorite(old, old.copy(vodId = "2")))
        assertFalse(sameFavorite(old, old.copy(title = "recycled")))
        assertNotEquals(favoriteIdentity(old), favoriteIdentity(old.copy(title = "recycled")))
        assertFalse(favoriteDetailMatches(old, "recycled", ""))
        assertTrue(favoriteDetailMatches(enriched, "same", "2024"))
        assertFalse(favoriteDetailMatches(enriched, "same", "2023"))
        assertEquals(1, mergeFavoriteRows(listOf(old), listOf(enriched)).size)
        val legacy = old.copy(vodId = "", sourceUrl = "")
        assertEquals(1, mergeFavoriteRows(listOf(legacy), listOf(legacy)).size)
    }
    @Test fun unseenUpdatesAccumulateAndDoNotDisappearOnRecheck() {
        val updated = updatedFavorite(old, 12, 1)
        assertEquals(2, updated.newEpisodes)
        assertEquals(2, updatedFavorite(updated, 12, 2).newEpisodes)
        assertEquals(12, updatedFavorite(updated, 8, 3).episodeCount)
        assertEquals(3, updatedFavorite(updated, 13, 4).newEpisodes)
    }
}
