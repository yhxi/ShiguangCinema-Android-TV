package com.lshai.cloudscreen

internal fun quotaPlaybackActive(child: Boolean, isPlaying: Boolean): Boolean = child && isPlaying

/** A single elapsed interval is charged once, regardless of how many entry points are active. */
internal fun quotaUsage(sameDay: Boolean, used: Long, elapsed: Long, active: Boolean, sinceMidnight: Long): Long {
    val charge = if (active) elapsed.coerceAtLeast(0) else 0L
    return if (sameDay) used.coerceAtLeast(0) + charge else minOf(charge, sinceMidnight.coerceAtLeast(0))
}

/** Keep per-title detail independent of the pre-existing daily total. */
internal fun addQuotaDetail(details: MutableMap<String, Long>, title: String, charged: Long, newDay: Boolean) {
    if (newDay) details.clear()
    if (charged > 0L && title.isNotBlank()) details[title] = (details[title] ?: 0L) + charged
}

/** Exhaustion blocks play requests even if the decoder has not started rendering. */
internal fun quotaBlocksPlay(child: Boolean, remaining: Long): Boolean = child && remaining <= 0L

internal fun quotaRemainingLabel(remaining: Long, tv: Boolean): String = when {
    remaining <= 0L -> "今日已用完"
    tv && remaining <= 60_000L -> "今日剩余 ${(remaining + 999) / 1000} 秒"
    else -> "今日剩余 ${(remaining + 59_999) / 60_000} 分钟"
}
