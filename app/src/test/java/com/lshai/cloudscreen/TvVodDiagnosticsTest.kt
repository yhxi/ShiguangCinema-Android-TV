package com.lshai.cloudscreen

import org.junit.Assert.*
import org.junit.Test

class TvVodDiagnosticsTest {
    @Test fun initialBufferExcludedAndRepeatedStatesDoNotDoubleCount() {
        val store = TvVodDiagnosticStore()
        val token = store.begin("自定义片源")
        store.buffering(token, true)
        assertNull(store.snapshot()?.rebufferCount)
        store.frame(token, TvVodFrameKind.START, 100, 1520)
        store.buffering(token, true)
        assertEquals(0, store.snapshot()?.rebufferCount)
        store.buffering(token, false)
        store.buffering(token, true)
        store.buffering(token, true)
        assertEquals(1, store.snapshot()?.rebufferCount)
        assertEquals(1420L, store.snapshot()?.firstFrameMs)
    }

    @Test fun invalidTimingClearingAndStaleSessionCallbacksCannotInventData() {
        val store = TvVodDiagnosticStore()
        val first = store.begin("未知来源")
        store.frame(first, TvVodFrameKind.START, 100, 90)
        assertNull(store.snapshot()?.firstFrameMs)
        store.clear()
        store.rendered(first)
        assertNull(store.snapshot())
        val second = store.begin("自定义片源")
        store.frame(first, TvVodFrameKind.START, 100, 200)
        assertNull(store.snapshot()?.firstFrameMs)
        store.rendered(second)
        assertEquals(0, store.snapshot()?.rebufferCount)
        store.frame(second, TvVodFrameKind.EPISODE, 200, 500)
        assertEquals(TvVodFrameKind.EPISODE, store.snapshot()?.firstFrameKind)
        assertEquals(300L, store.snapshot()?.firstFrameMs)
    }

    @Test fun sourceNamesNeverEchoCredentialsOrRawUrls() {
        val sensitive = SourceConfig("Bearer my-secret-password", "https://private.invalid/?token=secret")
        val label = vodDiagnosticSourceLabel(sensitive.name, sensitive.url, listOf(sensitive))
        assertEquals("自定义片源（配置第 1 项）", label)
        assertEquals("自定义片源", vodDiagnosticSourceLabel(sensitive.name, sensitive.url, emptyList()))
        assertEquals("未知来源", vodDiagnosticSourceLabel("", "", emptyList()))
        val builtIn = BuiltInSources.ALL.first()
        assertEquals(builtIn.name, vodDiagnosticSourceLabel("not a safe label", builtIn.url, emptyList()))
    }
}
