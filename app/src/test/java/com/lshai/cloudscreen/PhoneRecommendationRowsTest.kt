package com.lshai.cloudscreen

import org.junit.Assert.*
import org.junit.Test

class PhoneRecommendationRowsTest {
    private val a = DoubanItem("A", "old-a", "6")
    private val b = DoubanItem("B", "b", "8")
    private val freshA = a.copy(cover = "new-a", rating = "9")
    private val c = DoubanItem("C", "c", "7")

    @Test fun fullRefreshMayRemoveOldRowsAndDeduplicates() {
        assertEquals(listOf(freshA, c), mergePhoneRecommendationRows(listOf(a, b), listOf(freshA, c, freshA), false, false))
    }

    @Test fun partialFirstPageRetainsMissingCachedRowsWithFreshMetadata() {
        assertEquals(listOf(freshA, c, b), mergePhoneRecommendationRows(listOf(a, b), listOf(freshA, c), false, true))
    }

    @Test fun appendAndRetryDoNotMoveOrDuplicateExistingRows() {
        val first = mergePhoneRecommendationRows(listOf(a, b), listOf(c, freshA), true, true)
        assertEquals(listOf(freshA, b, c), first)
        assertEquals(first, mergePhoneRecommendationRows(first, listOf(c, freshA), true, false))
    }

    @Test fun stableIdentityScopesCategoryButNotImageMetadata() {
        assertEquals(phoneRecommendationIdentity("tv", a), phoneRecommendationIdentity("tv", freshA))
        assertNotEquals(phoneRecommendationIdentity("tv", a), phoneRecommendationIdentity("movie", a))
        assertEquals(phoneRecommendationIdentity("tv", a), phoneRecommendationIdentity("tv", a.copy(title = " A ")))
    }
}
