package com.lshai.cloudscreen

import org.junit.Assert.*
import org.junit.Test
import java.net.SocketTimeoutException

class TvSourceSwitchProgressTest {
    @Test fun lookupEvidenceDoesNotTurnFailedRequestsIntoMissingEpisodes() {
        val e = TvSourceLookupEvidence()
        e.noEpisode()
        assertEquals(TvSourceLookupResult.NO_EPISODE, e.result(false))
        e.requestFailed(IllegalStateException("https://private.invalid/?token=secret", SocketTimeoutException()))
        assertEquals(TvSourceLookupResult.NETWORK_TIMEOUT, e.result(false))
        assertEquals(TvSourceLookupResult.FOUND, e.result(true))
    }

    @Test fun ordinalIsActualTrialCountNotParallelLookupCount() {
        val p = TvSourceSwitchProgress(5)
        p.discoveryFinished(TvSourceLookupResult.FOUND)
        p.discoveryFinished(TvSourceLookupResult.FOUND)
        p.beginTrial()
        p.trialPhase(TvSourceTrialPhase.WAIT_FIRST_FRAME)
        assertTrue(p.message("01:23", "自定义片源").contains("第 1 条线路"))
        p.trialFailed(TvSourceTrialResult.NO_FIRST_FRAME)
        p.beginTrial()
        assertTrue(p.message("01:23", "自定义片源").contains("第 2 条线路"))
    }

    @Test fun deadlineAndOfflineAreReportedWithoutClaimingUnfinishedSourcesWereChecked() {
        val p = TvSourceSwitchProgress(10)
        p.discoveryFinished(TvSourceLookupResult.NO_EPISODE)
        p.discoveryFinished(TvSourceLookupResult.NETWORK_TIMEOUT)
        p.deadlineReached()
        val msg = p.failureMessage(true, "01:23")
        assertTrue(msg.contains("2/10"))
        assertTrue(msg.contains("期限已到"))
        assertTrue(msg.contains("未匹配集数 1"))
        assertTrue(msg.contains("请求超时 1"))
        assertTrue(p.failureMessage(false, "01:23").contains("网络未连接"))
        p.awaitConfirmation()
        p.confirmationDeclined()
        assertTrue(p.failureMessage(true, "01:23").contains("未获确认"))
    }
}
