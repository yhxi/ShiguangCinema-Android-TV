package com.lshai.cloudscreen

/** TV-only view state, not an assertion of unwatched episodes or a server-side sync state. */
internal enum class TvLibraryFilter(val label: String) {
    ALL("全部"), UPDATED("有更新"), CONTINUE("继续看"), UNFINISHED("未看完"), FINISHED("已看完")
}

internal fun tvHistoryIdentity(h: HistoryEntry): String =
    normalizeSeries(workProgressSeries(h.seriesTitle.ifEmpty { h.title.substringBefore(" · 第").substringBefore("·第").trim() }, h.year))
        .ifBlank { h.playUrl }

internal fun tvHistoryFinished(h: HistoryEntry): Boolean =
    h.durationMs > 0L && h.positionMs >= h.durationMs

/** Favorites only know the latest matching history record, not complete per-episode history.
 * Call completed only when that record reached the currently known final episode with no unread updates.
 */
internal fun tvFavoriteFinished(f: Favorite, h: HistoryEntry?): Boolean =
    h != null && favoriteHistoryMatch(f, h) && tvHistoryFinished(h) &&
        f.episodeCount > 0 && (h.episodeIndex == f.episodeCount - 1 || (f.episodeCount == 1 && h.episodeIndex == -1)) &&
        pendingFavoriteEpisodes(f, h) == 0

internal fun tvFilteredHistory(items: List<HistoryEntry>, filter: TvLibraryFilter): List<HistoryEntry> =
    items.filter {
        when (filter) {
            TvLibraryFilter.FINISHED -> tvHistoryFinished(it)
            TvLibraryFilter.CONTINUE -> !tvHistoryFinished(it)
            else -> true
        }
    }

internal fun tvFilteredFavorites(items: List<Favorite>, history: List<HistoryEntry>, filter: TvLibraryFilter): List<Favorite> =
    items.filter { f ->
        val h = history.firstOrNull { favoriteHistoryMatch(f, it) }
        when (filter) {
            TvLibraryFilter.UPDATED -> pendingFavoriteEpisodes(f, h) > 0
            TvLibraryFilter.FINISHED -> tvFavoriteFinished(f, h)
            TvLibraryFilter.UNFINISHED -> !tvFavoriteFinished(f, h)
            else -> true
        }
    }

/** Keep the visible row order during incremental refresh; new entries append without reshuffling. */
internal fun <T> tvLibraryStableRefresh(old: List<T>, fresh: List<T>, key: (T) -> String): List<T> {
    val remaining = fresh.associateByTo(linkedMapOf(), key)
    return old.mapNotNull { remaining.remove(key(it)) } + remaining.values
}

internal fun tvLibrarySelection(oldKeys: List<String>, newKeys: List<String>, oldIndex: Int): Int {
    if (newKeys.isEmpty()) return -1
    oldKeys.getOrNull(oldIndex)?.let { key ->
        val exact = newKeys.indexOf(key)
        if (exact >= 0) return exact
    }
    return oldIndex.coerceIn(0, newKeys.lastIndex)
}
