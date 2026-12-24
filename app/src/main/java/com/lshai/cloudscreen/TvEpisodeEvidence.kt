package com.lshai.cloudscreen

/** Evidence is local and exact-episode scoped; absence of a legacy resume key never proves unwatched. */
internal enum class TvEpisodeState(val label: String) {
    NO_RECORD("无记录"),
    UNWATCHED("未看"),
    UNKNOWN_PROGRESS("进度未知"),
    PARTIAL("未看完"),
    FINISHED("已看")
}

internal fun tvEpisodeEvidenceKey(url: String, series: String, source: String, vodId: String): String {
    if (url.isBlank() || series.isBlank()) return ""
    return "tv-ep-view:" + stableDigest(listOf(url, normalizeSeries(series), source.trimEnd('/'), vodId)
        .joinToString("\n") { it.length.toString() + ":" + it })
}

internal fun tvEpisodeSnapshot(position: Long, duration: Long): TvEpisodeState? = when {
    position < 0 -> null
    position == 0L && duration > 0 -> TvEpisodeState.UNWATCHED
    position == 0L -> null
    duration > 0 && position < duration -> TvEpisodeState.PARTIAL
    else -> TvEpisodeState.UNKNOWN_PROGRESS
}

/** Retain proof of a completed viewing even if the user replays it, or a stale zero arrives. */
internal fun mergeTvEpisodeEvidence(previous: TvEpisodeState?, observed: TvEpisodeState): TvEpisodeState = when {
    previous == TvEpisodeState.FINISHED || observed == TvEpisodeState.FINISHED -> TvEpisodeState.FINISHED
    observed == TvEpisodeState.UNWATCHED && previous != null -> previous
    observed == TvEpisodeState.UNKNOWN_PROGRESS && previous == TvEpisodeState.PARTIAL -> previous
    else -> observed
}

internal fun tvEpisodeState(recorded: TvEpisodeState?, legacyPosition: Long, history: HistoryEntry?): TvEpisodeState {
    if (recorded == TvEpisodeState.FINISHED || recorded == TvEpisodeState.PARTIAL) return recorded
    // Match history by exact URL/work before calling this function. It records only the position of one episode.
    if (history != null && history.durationMs > 0 && history.positionMs > 0 && history.positionMs < history.durationMs)
        return TvEpisodeState.PARTIAL
    // Historical end-position alone cannot establish a natural ended event; old resume keys were erased on finish.
    if (legacyPosition > 0 || (history?.positionMs ?: 0L) > 0 || recorded == TvEpisodeState.UNKNOWN_PROGRESS)
        return TvEpisodeState.UNKNOWN_PROGRESS
    return recorded ?: TvEpisodeState.NO_RECORD
}

internal data class TvEpisodeJump(val index: Int, val label: String)
internal fun tvEpisodeJump(states: List<TvEpisodeState>, currentIndex: Int = -1): TvEpisodeJump? {
    val unwatched = states.indices.firstOrNull { it != currentIndex && states[it] == TvEpisodeState.UNWATCHED }
    if (unwatched != null) return TvEpisodeJump(unwatched, "首个未看")
    val unknown = states.indices.firstOrNull { it != currentIndex && states[it] == TvEpisodeState.NO_RECORD }
    return unknown?.let { TvEpisodeJump(it, "首个无记录") }
}
