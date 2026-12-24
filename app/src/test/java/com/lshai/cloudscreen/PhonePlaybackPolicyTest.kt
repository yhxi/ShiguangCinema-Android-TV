package com.lshai.cloudscreen

import org.junit.Assert.*
import org.junit.Test

class PhonePlaybackPolicyTest {
    @Test fun countdownOnlyInInteractiveForeground() {
        for (foreground in listOf(false, true)) for (locked in listOf(false, true)) for (pip in listOf(false, true)) {
            assertEquals(foreground && !locked && !pip, phonePlaybackShowsCountdown(foreground, locked, pip))
        }
    }

    @Test fun mobileSheetAndCancellationCannotSkipDuplicateUrlEpisode() {
        val timer = TvNextCountdown()
        val first = TvNextItem("sample", 0)
        val second = TvNextItem("sample", 1)
        assertTrue(timer.request(first))
        assertEquals(6, timer.secondsRemaining(1000L))
        timer.defer()
        assertEquals(6, timer.secondsRemaining(12000L))
        timer.clear()
        assertFalse(timer.take(first))
        assertTrue(timer.request(second))
        assertFalse(timer.take(first))
        assertTrue(timer.take(second))
        assertFalse(timer.take(second))
    }
}
