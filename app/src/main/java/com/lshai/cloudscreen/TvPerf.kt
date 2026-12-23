package com.lshai.cloudscreen

import android.os.SystemClock
import android.util.Log

/** TV performance sample, deliberately excluding titles, sources, credentials and URLs. */
internal object TvPerf {
    const val TAG = "ShiguangTvPerf"
    const val MAX_ELAPSED_MS = 86_400_000L

    enum class Metric {
        HOME_READY,
        SEARCH_FIRST_RESULTS,
        PLAY_FIRST_FRAME,
        EPISODE_FIRST_FRAME,
        NETWORK_RECOVERY,
        LIVE_FIRST_FRAME,
        LIVE_NETWORK_RECOVERY,
    }

    /** The caller must bind this token to its current operation generation and consume once. */
    @Suppress("UNUSED_PARAMETER")
    fun begin(metric: Metric): Long = SystemClock.elapsedRealtime()

    fun end(metric: Metric, startedAt: Long) {
        val line = format(metric, startedAt, SystemClock.elapsedRealtime()) ?: return
        Log.i(TAG, line)
    }

    /** Pure formatting for local regression tests; never include arbitrary caller text. */
    fun format(metric: Metric, startedAt: Long, finishedAt: Long): String? {
        if (startedAt < 0 || finishedAt < startedAt) return null
        val elapsed = finishedAt - startedAt
        if (elapsed > MAX_ELAPSED_MS) return null
        return "metric=${metric.name} elapsedMs=$elapsed"
    }
}
