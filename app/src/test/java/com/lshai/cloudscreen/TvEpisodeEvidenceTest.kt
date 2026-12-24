package com.lshai.cloudscreen

import org.junit.Assert.*
import org.junit.Test

class TvEpisodeEvidenceTest {
    @Test fun missingLegacyRecordIsNotUnwatched() {
        assertEquals(TvEpisodeState.NO_RECORD, tvEpisodeState(null, 0, null))
        assertEquals(TvEpisodeState.UNKNOWN_PROGRESS, tvEpisodeState(null, 5000, null))
        assertEquals(TvEpisodeState.PARTIAL, tvEpisodeSnapshot(8, 10))
        assertEquals(TvEpisodeState.UNKNOWN_PROGRESS, tvEpisodeSnapshot(10, 10))
        assertEquals(TvEpisodeState.UNKNOWN_PROGRESS, tvEpisodeSnapshot(10, 0))
        assertEquals(TvEpisodeState.UNWATCHED, tvEpisodeSnapshot(0, 10))
    }

    @Test fun completedEvidenceIsDurableAcrossReplayAndExactUrlScoped() {
        assertEquals(TvEpisodeState.FINISHED, mergeTvEpisodeEvidence(TvEpisodeState.FINISHED, TvEpisodeState.PARTIAL))
        assertEquals(TvEpisodeState.PARTIAL, mergeTvEpisodeEvidence(TvEpisodeState.PARTIAL, TvEpisodeState.UNWATCHED))
        assertNotEquals(tvEpisodeEvidenceKey("a", "A", "s", "1"), tvEpisodeEvidenceKey("b", "A", "s", "1"))
        assertNotEquals(tvEpisodeEvidenceKey("a", "A", "s", "1"), tvEpisodeEvidenceKey("a", "B", "s", "1"))
        assertNotEquals(tvEpisodeEvidenceKey("a", "A", "s", "1"), tvEpisodeEvidenceKey("a", "A", "other", "1"))
    }

    @Test fun jumpUsesExplicitUnwatchedBeforeUnknownWithoutChoosingCurrent() {
        val states = listOf(TvEpisodeState.NO_RECORD, TvEpisodeState.PARTIAL, TvEpisodeState.UNWATCHED)
        assertEquals(TvEpisodeJump(2, "首个未看"), tvEpisodeJump(states))
        assertEquals(TvEpisodeJump(0, "首个无记录"), tvEpisodeJump(states, 2))
        assertNull(tvEpisodeJump(listOf(TvEpisodeState.FINISHED, TvEpisodeState.PARTIAL)))
    }
}
