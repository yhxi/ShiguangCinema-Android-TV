package com.lshai.cloudscreen

import android.view.KeyEvent
import org.junit.Assert.*
import org.junit.Test

class TvSeekBurstTest {
    @Test fun rapidReversalsAccumulateAgainstPreviewNotStalePosition() {
        val burst = TvSeekBurst()
        assertEquals(140L, burst.queue(0L, "a", 100000L, 10000L, 300000L))
        burst.queue(40L, "a", 100000L, 15000L, 300000L)
        burst.queue(80L, "a", 100000L, -10000L, 300000L)
        assertEquals(115000L, burst.targetMs)
        assertEquals(115000L, burst.take("a"))
        assertFalse(burst.isPending)
    }
    @Test fun heldRemoteCommitsByDeadlineAndClampsAtEnds() {
        val burst = TvSeekBurst()
        burst.queue(10L, "a", 90000L, 30000L, 100000L)
        assertEquals(100000L, burst.targetMs)
        assertEquals(0L, burst.queue(490L, "a", 90000L, -200000L, 100000L))
        assertEquals(0L, burst.take("a"))
    }
    @Test fun staleSeekCannotAffectDifferentEpisode() {
        val burst = TvSeekBurst()
        burst.queue(0L, "episode1", 10L, 10000L, 200000L)
        assertNull(burst.take("episode2"))
        burst.queue(200L, "episode2", 5000L, 10000L, 200000L)
        assertEquals(15000L, burst.take("episode2"))
    }
    @Test fun onlyActionKeysSuppressRepeats() {
        assertTrue(TvRemoteKeys.isOneShot(KeyEvent.KEYCODE_DPAD_CENTER))
        assertTrue(TvRemoteKeys.isOneShot(KeyEvent.KEYCODE_DPAD_DOWN))
        assertFalse(TvRemoteKeys.isOneShot(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertFalse(TvRemoteKeys.isOneShot(KeyEvent.KEYCODE_MEDIA_REWIND))
    }
}
