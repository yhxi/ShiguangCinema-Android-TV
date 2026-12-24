package com.lshai.cloudscreen

import org.junit.Assert.*
import org.junit.Test

class MobileHomePresentationTest {
    @Test fun phoneRecentCardsAreTwoAndShorterThanRegularPosters() {
        assertEquals(2, MOBILE_RECENT_LIMIT)
        for (width in listOf(130, 154, 200, 320, 600)) {
            val height = mobileRecentPosterHeightPx(width, 190)
            assertTrue(height in 1..190)
            assertTrue(height < (width * 1.43f).toInt())
        }
        assertEquals(140, mobileRecentPosterHeightPx(375, 140))
        assertEquals(1, mobileRecentPosterHeightPx(0, 0))
    }
    @Test fun compactButtonsRespectTapTargetAndLargeFonts() {
        assertEquals(48, mobileHomeButtonHeightDp(1f))
        assertTrue(mobileHomeButtonHeightDp(2f) >= 64)
        assertTrue(mobileHomeTileHeightDp(2f) > mobileHomeTileHeightDp(1f))
        assertTrue(mobileHomeTileHeightDp(1f) >= 48)
    }
    @Test fun twoChildCardsFitAndWidthIsBoundedOnLandscape() {
        for (width in listOf(280, 320, 360, 412, 800, 1024)) {
            val card = mobileChildCardWidthPx(width, 16, 8, 240)
            assertTrue(card in 1..240)
            assertTrue(2 * card + 32 + 8 <= width)
        }
    }
    @Test fun distinguishAgeGroupsWithTintedSurfaces() {
        val colors = (0..2).map(::mobileChildSectionSurface)
        assertEquals(3, colors.distinct().size)
        assertFalse(colors.contains(0xFFFFFFFF.toInt()))
    }
}
