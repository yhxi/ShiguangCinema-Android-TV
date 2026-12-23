package com.lshai.cloudscreen
import org.junit.Assert.*
import org.junit.Test
class VodPlaybackPolicyTest {
    @Test fun adaptiveBufferTracksBandwidthAndRecentStalls() {
        val p = AutoBufferPolicy(false, 20_000)
        assertEquals(500, p.targetMillis(1, false))
        p.stalled(100)
        assertEquals(6_000, p.targetMillis(110, true))
        assertEquals(1_500, p.targetMillis(100_000, true))
        p.bandwidth(1_500_000)
        assertEquals(6_000, p.targetMillis(100_000, true))
        assertEquals(3_000, AutoBufferPolicy(true, 1000).targetMillis(100_000, true))
    }
    @Test fun failedZeroDoesNotEraseHistoryButDeliberateReadyZeroIsValid() {
        assertEquals(82000L, recoveryPosition(0L, 82000L, 80000L, false))
        assertEquals(0L, recoveryPosition(0L, 82000L, 80000L, true))
        assertFalse(VodRecoveryPoint("old", 1, 10L, true).matches("new", 1))
    }
    @Test fun metadataWarmupWaitsForPlaybackHeadroom() {
        assertTrue(canWarmEpisodeMetadata(true,true,4000,false,true))
        assertFalse(canWarmEpisodeMetadata(true,true,500,false,true))
        assertFalse(canWarmEpisodeMetadata(true,true,4000,true,true))
        assertFalse(canWarmEpisodeMetadata(true,false,4000,false,true))
    }
}
