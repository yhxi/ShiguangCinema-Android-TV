package com.lshai.cloudscreen

import org.junit.Assert.*
import org.junit.Test

class TvNextCountdownTest {
    @Test fun duplicateEndDoesNotResetAndChoiceConsumesOnce() {
        val timer = TvNextCountdown()
        val current = TvNextItem("episode-a", 0)
        assertTrue(timer.request(current))
        assertEquals(6, timer.secondsRemaining(1000L))
        assertFalse(timer.request(current))
        assertEquals(3, timer.secondsRemaining(4000L))
        assertEquals(0, timer.secondsRemaining(7000L))
        assertTrue(timer.take(current))
        assertFalse(timer.take(current))
    }

    @Test fun itemIdentityAndCancellationPreventStaleNext() {
        val timer = TvNextCountdown()
        val first = TvNextItem("shared", 0)
        val second = TvNextItem("shared", 1)
        timer.request(first)
        assertFalse(timer.take(second))
        timer.clear()
        assertFalse(timer.take(first))
        assertTrue(timer.request(second))
        assertFalse(timer.take(first))
        assertTrue(timer.take(second))
    }

    @Test fun dialogDefersUntilCountdownVisible() {
        val timer = TvNextCountdown()
        timer.request(TvNextItem("episode-a", 0))
        assertEquals(6, timer.secondsRemaining(1000L))
        timer.defer()
        assertEquals(6, timer.secondsRemaining(20000L))
        assertEquals(1, timer.secondsRemaining(25999L))
        assertEquals(0, timer.secondsRemaining(26000L))
    }
}
