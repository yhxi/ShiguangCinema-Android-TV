package com.lshai.cloudscreen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TvPerfTest {
    @Test fun fixed_schema_has_only_metric_and_elapsed() {
        assertEquals("metric=PLAY_FIRST_FRAME elapsedMs=123",
            TvPerf.format(TvPerf.Metric.PLAY_FIRST_FRAME, 100L, 223L))
        assertEquals("metric=NETWORK_RECOVERY elapsedMs=0",
            TvPerf.format(TvPerf.Metric.NETWORK_RECOVERY, 223L, 223L))
    }

    @Test fun invalid_or_abandoned_timing_is_not_logged() {
        assertNull(TvPerf.format(TvPerf.Metric.HOME_READY, -1L, 223L))
        assertNull(TvPerf.format(TvPerf.Metric.SEARCH_FIRST_RESULTS, 223L, 200L))
        assertNull(TvPerf.format(TvPerf.Metric.EPISODE_FIRST_FRAME, 0L,
            TvPerf.MAX_ELAPSED_MS + 1))
    }
}
