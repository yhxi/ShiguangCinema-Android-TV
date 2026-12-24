package com.lshai.cloudscreen

import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

class TvHomePresentationTest {
    @Test fun sameTitleHasDistinctIdentity() {
        val a = DoubanItem("same", "poster1", "8", "123")
        val b = DoubanItem("same", "poster2", "7", "456")
        assertNotEquals(tvHomeWorkKey("tv", a), tvHomeWorkKey("tv", b))
        assertEquals(tvHomeWorkKey("tv", a), tvHomeWorkKey("tv", a.copy(cover = "new", rating = "9")))
        assertEquals(1, tvHomeFocusIndex("tv", listOf(b, a), tvHomeWorkKey("tv", a), "same"))
        assertEquals(-1, tvHomeFocusIndex("tv", listOf(b), tvHomeWorkKey("tv", a), "same"))
        assertEquals(-1, tvHomeFocusIndex("movie", listOf(a), tvHomeWorkKey("tv", a), "same"))
        assertEquals(-1, tvHomeFocusIndex("tv", listOf(a, b), null, "same"))
        assertEquals(0, tvHomeFocusIndex("tv", listOf(a), tvHomeWorkKey("tv", a.copy(subjectId = "")), "same"))
    }

    @Test fun legacyCacheAdoptsOnlyUniqueExactIdentity() {
        val a = DoubanItem("A", "cover", "8")
        val b = a.copy(subjectId = "123")
        val another = a.copy(cover = "other", subjectId = "234")
        assertEquals(tvHomeWorkKey("tv", b), tvHomeLegacyUpgrade("tv", a, listOf(a), listOf(b, another)))
        assertEquals(listOf(b, another), mergeTvHomePartial("tv", listOf(b, another), listOf(a)))
        assertNull(tvHomeLegacyUpgrade("tv", a, listOf(a), listOf(b, b.copy(subjectId = "999"))))
    }

    @Test fun sourceSubjectIdIsParsedAndLegacyCompatible() {
        val items = parseDouban(JSONObject("""{"items":[{"id":123,"title":"A"},{"name":"B"},{"id":null,"title":"C"}]}"""))
        assertEquals(listOf("123", "", ""), items.map { it.subjectId })
    }

    @Test fun widthsRespectLogicalDisplaySize() {
        for ((width, cols) in listOf(640 to 4, 960 to 5, 1280 to 6, 1920 to 7)) {
            val layout = TvHomeLayout.forWidth(width)
            assertEquals(cols, layout.columns)
            val poster = layout.posterWidthPx(width * 2, layout.sideDp * 2, 4)
            assertTrue(poster >= 150)
            assertTrue((poster + 8) * cols + layout.sideDp * 4 <= width * 2)
        }
    }

    @Test fun fourChildrenRecentCardsFitTvWidths() {
        assertEquals(4, TV_CHILDREN_RECENT_LIMIT)
        for (width in listOf(640, 960, 1280, 1920)) {
            val card = tvChildrenRecentCardWidthPx(width, 40, 8, 240)
            assertTrue(card > 0 && card <= 240)
            assertTrue(TV_CHILDREN_RECENT_LIMIT * (card + 8) + 80 <= width)
        }
        assertEquals(212, tvChildrenRecentCardWidthPx(960, 40, 8, 240))
    }

    @Test fun tvGuttersAdaptToCompactDisplays() {
        assertEquals(32, tvSafePagePaddingDp(640, 56))
        assertEquals(24, tvSafePagePaddingDp(640, 24))
        assertEquals(56, tvSafePagePaddingDp(960, 56))
        assertEquals(56, tvSafePagePaddingDp(1920, 56))
    }

    @Test fun prefetchStartsAfterVisibleLastAndIsBounded() {
        assertEquals(listOf(6, 7, 8, 9, 10), tvHomePrefetchIndices(6, 11, 5, 2).toList())
        assertEquals((10..19).toList(), tvHomePrefetchIndices(10, 100, 5, 2).toList())
        assertTrue(tvHomePrefetchIndices(-1, 20, 6, 2).isEmpty())
        assertTrue(tvHomePrefetchIndices(12, 12, 6, 2).isEmpty())
    }
}
