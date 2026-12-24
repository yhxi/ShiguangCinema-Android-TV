package com.lshai.cloudscreen

import org.junit.Assert.*
import org.junit.Test

class TvLoadedSearchFilterTest {
    private fun item(title: String, source: String = "甲", id: String = title, year: String = "2026") =
        SearchItem(source, id, title, "", "国产剧", year, "", "https://${if (source == "甲") "a" else "b"}.example")

    @Test fun matchesLiteralTitleAndPinyinLocally() {
        val cache = mutableMapOf<String, String>()
        assertTrue(tvLoadedTitleMatches("仙逆", "XN", cache))
        assertTrue(tvLoadedTitleMatches("仙逆", "x n", cache))
        assertTrue(tvLoadedTitleMatches("超级汽车", "jq", cache))
        assertTrue(tvLoadedTitleMatches("超级汽车", "汽车", cache))
        assertTrue(tvLoadedTitleMatches("Star Wars", "star", cache))
        assertFalse(tvLoadedTitleMatches("超级汽车", "q", cache)) // single-letter initials only at start
        assertFalse(tvLoadedTitleMatches("仙逆", "!", cache))
        assertFalse(tvLoadedTitleMatches("仙逆", "zz", cache))
    }

    @Test fun filtersOnlyLoadedWorksAndKeepsSelectedSourceBoundary() {
        val a = item("仙逆")
        val b = item("仙逆", "乙", "other")
        val other = item("神奇校车", "乙")
        val input = listOf(a, b, other)
        assertEquals(listOf(a, b), filterLoadedTvSearchResults(input, "", "xn"))
        assertEquals(listOf(b), filterLoadedTvSearchResults(input, "乙", "xn"))
        assertTrue(filterLoadedTvSearchResults(input, "甲", "sqxc").isEmpty())
        assertEquals(listOf(b, other), filterLoadedTvSearchResults(input, "乙", " "))
        assertEquals(listOf(a, b, other), input)
    }

    @Test fun lateResultsAndRetriesUseSameFilterWithoutMutatingRawResultSet() {
        val first = item("仙逆")
        val late = item("仙逆第二季")
        val excluded = item("其他影片")
        val raw = listOf(first, excluded, late)
        val initial = filterLoadedTvSearchResults(listOf(first), "", "xn")
        val merged = filterLoadedTvSearchResults(raw, "", "xn")
        assertEquals(listOf(first, late), merged)
        assertEquals(initial.first(), merged.first())
        assertEquals(raw, filterLoadedTvSearchResults(raw, "", ""))
        assertEquals(0, searchSelectionToRestore(first.workKey(), merged.map { it.workKey() }, false))
        assertNull(searchSelectionToRestore(excluded.workKey(), merged.map { it.workKey() }, false))
    }

    @Test fun localInitialsDoNotMergeDifferentWorkIdentities() {
        val older = item("仙逆", year = "2020")
        val newer = item("仙逆", "乙", "2", "2026")
        val visible = filterLoadedTvSearchResults(listOf(older, newer), "", "xn")
        assertEquals(2, visible.map { it.workKey() }.distinct().size)
    }
}
