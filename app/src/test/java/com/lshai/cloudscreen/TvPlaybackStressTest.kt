package com.lshai.cloudscreen

import org.junit.Assert.*
import org.junit.Test

class TvPlaybackStressTest {
    @Test fun repeatedSameUrlEpisodesDoNotShareSeekOrCountdown() {
        val seek = TvSeekBurst()
        val next = TvNextCountdown()
        repeat(500) { index ->
            val sameUrl = "fixture"
            val now = index * 10000L
            seek.queue(now, sameUrl, 30000L, 10000L, 120000L, index)
            assertNull(seek.take(sameUrl, index + 1))
            assertFalse(seek.isPending)
            seek.queue(now + 100, sameUrl, 5000L, 10000L, 120000L, index + 1)
            assertEquals(15000L, seek.take(sameUrl, index + 1))
            val old = TvNextItem(sameUrl, index)
            val current = TvNextItem(sameUrl, index + 1)
            assertTrue(next.request(old))
            assertEquals(6, next.secondsRemaining(now))
            next.clear()
            assertTrue(next.request(current))
            assertFalse(next.take(old))
            assertEquals(6, next.secondsRemaining(now + 9000))
            assertTrue(next.take(current))
            assertFalse(next.take(current))
        }
    }

    @Test fun repeatedNetworkLossPreservesOnlyMatchingEpisodeAndRealPosition() {
        repeat(250) { index ->
            val now = index * 200000L
            val policy = AutoBufferPolicy(false, 20000)
            val fallback = VodRecoveryPoint("fixture", index, 60000L + index, true)
            policy.stalled(now)
            policy.bandwidth(1000000)
            assertEquals(6000, policy.targetMillis(now + 20, true))
            assertTrue(fallback.matches("fixture", index))
            assertFalse(fallback.matches("fixture", index + 1))
            assertEquals(fallback.positionMs, recoveryPosition(0L, fallback.positionMs, 50000L, false))
            policy.bandwidth(30000000)
            assertEquals(6000, policy.targetMillis(now + 89999, true))
            assertEquals(1500, policy.targetMillis(now + 90001, true))
            assertEquals(0L, recoveryPosition(0L, fallback.positionMs, 50000L, true))
        }
    }

    @Test fun repeatedDialogAndBackDoNotConsumeOldCountdown() {
        val next = TvNextCountdown()
        repeat(100) { index ->
            val item = TvNextItem("fixture", index)
            val now = index * 30000L
            assertTrue(next.request(item))
            assertEquals(6, next.secondsRemaining(now))
            next.defer()
            assertEquals(6, next.secondsRemaining(now + 20000))
            next.clear()
            assertFalse(next.take(item))
            assertEquals(0, next.secondsRemaining(now + 29999))
        }
    }
}
