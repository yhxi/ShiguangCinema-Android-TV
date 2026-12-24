package com.lshai.cloudscreen

/** Identity includes index: duplicate URLs in a playlist must not share a countdown. */
internal data class TvNextItem(val url: String, val index: Int)

/** Foreground-only elapsed clock, with consume-once semantics. A dialog defers visible time. */
internal class TvNextCountdown(private val durationMs: Long = 6_000L) {
    var item: TvNextItem? = null
        private set
    private var deadlineMs: Long? = null

    fun request(candidate: TvNextItem): Boolean {
        if (item == candidate) return false
        item = candidate
        deadlineMs = null
        return true
    }

    fun secondsRemaining(nowMs: Long): Int {
        if (item == null) return 0
        val deadline = deadlineMs ?: (nowMs + durationMs).also { deadlineMs = it }
        return ((deadline - nowMs).coerceAtLeast(0L) + 999L).div(1000L).toInt()
    }

    fun defer() { deadlineMs = null }

    fun take(expected: TvNextItem): Boolean {
        if (item != expected) return false
        clear()
        return true
    }

    fun clear() {
        item = null
        deadlineMs = null
    }
}
