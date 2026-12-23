package com.lshai.cloudscreen

/** Source reliability is a ranking hint only; every enabled source remains eligible. */
internal data class SearchRankSample(
    val successes: Int = 0, val failures: Int = 0, val latencyMs: Long = 2500, val lastAt: Long = 0,
) {
    fun updated(ok: Boolean, elapsedMs: Long, now: Long): SearchRankSample {
        val recent = if (now - lastAt in 0..7 * 86_400_000L) this else SearchRankSample()
        return SearchRankSample(
            (recent.successes / (if (recent.successes + recent.failures >= 48) 2 else 1) + if (ok) 1 else 0),
            (recent.failures / (if (recent.successes + recent.failures >= 48) 2 else 1) + if (ok) 0 else 1),
            (recent.latencyMs * 3 + elapsedMs.coerceIn(100, 30_000)) / 4, now,
        )
    }
    fun rank(now: Long): Double {
        if (now - lastAt !in 0..7 * 86_400_000L) return 0.0
        val success = (successes + 2.0) / (successes + failures + 4.0)
        return 4 * (success - .5) - kotlin.math.ln(latencyMs.coerceAtLeast(100) / 2500.0)
    }
}

internal fun recommendationCacheIdentity(server: String, mediaType: String, tag: String): String =
    stableDigest(server.trimEnd('/') + "\n" + mediaType + "\n" + tag)

internal fun favoriteIdentity(f: Favorite): String = if (f.year.isNotBlank() && f.typeName.isNotBlank()) {
    "work:" + stableDigest(normalizeSeries(f.title) + "\n" + f.year.trim() + "\n" + f.typeName.trim())
} else if (f.sourceUrl.isNotBlank() && f.vodId.isNotBlank()) {
    "source:" + stableDigest(f.sourceUrl.trimEnd('/') + "\n" + f.vodId + "\n" + normalizeSeries(f.title))
} else "legacy:" + stableDigest(normalizeSeries(f.title))

internal fun sameFavorite(a: Favorite, b: Favorite): Boolean {
    if (a.sourceUrl.isNotBlank() && b.sourceUrl.isNotBlank() &&
        a.vodId.isNotBlank() && a.vodId == b.vodId && a.sourceUrl.trimEnd('/') == b.sourceUrl.trimEnd('/')) {
        // A provider can recycle IDs; never silently merge a different title or conflicting known year.
        return normalizeSeries(a.title) == normalizeSeries(b.title) &&
            (a.year.isBlank() || b.year.isBlank() || a.year == b.year)
    }
    return a.year.isNotBlank() && b.year.isNotBlank() && a.typeName.isNotBlank() && b.typeName.isNotBlank() &&
        favoriteIdentity(a) == favoriteIdentity(b)
}

internal fun favoriteHistoryMatch(f: Favorite, h: HistoryEntry): Boolean {
    if (f.sourceUrl.isNotBlank() && f.vodId.isNotBlank() && f.vodId == h.vodId &&
        f.sourceUrl.trimEnd('/') == h.sourceUrl.trimEnd('/')) {
        return normalizeSeries(f.title) == normalizeSeries(h.seriesTitle.ifEmpty { seriesNameOf(h.title) }) &&
            (f.year.isBlank() || h.year.isBlank() || f.year == h.year)
    }
    return f.year.isNotBlank() && h.year.isNotBlank() && f.typeName.isNotBlank() && h.typeName.isNotBlank() &&
        f.year == h.year && f.typeName == h.typeName &&
        normalizeSeries(f.title) == normalizeSeries(h.seriesTitle.ifEmpty { seriesNameOf(h.title) })
}

internal fun favoriteDetailMatches(f: Favorite, title: String, year: String): Boolean =
    title.isNotBlank() && normalizeSeries(title) == normalizeSeries(f.title) &&
        (f.year.isBlank() || year.isBlank() || f.year == year)

/** A failed/incomplete source cannot erase a user's update high water mark. */
internal fun updatedFavorite(f: Favorite, count: Int, checkedAt: Long): Favorite {
    if (count <= 0) return f
    val grown = if (f.episodeCount > 0) (count - f.episodeCount).coerceAtLeast(0) else 0
    return f.copy(episodeCount = maxOf(f.episodeCount, count), checkedAt = checkedAt,
        newEpisodes = (f.newEpisodes + grown).coerceAtMost(maxOf(f.episodeCount, count)))
}

internal fun pendingFavoriteEpisodes(f: Favorite, history: HistoryEntry?): Int {
    if (history == null || !favoriteHistoryMatch(f, history) || history.episodeIndex < 0) return f.newEpisodes
    val fullyWatched = history.durationMs > 0L && history.positionMs >= history.durationMs
    val completedThrough = history.episodeIndex + if (fullyWatched) 1 else 0
    val readNew = (completedThrough - (f.episodeCount - f.newEpisodes)).coerceAtLeast(0)
    return (f.newEpisodes - readNew).coerceAtLeast(0)
}

internal fun mergeFavoriteRows(local: List<Favorite>, imported: List<Favorite>): List<Favorite> {
    val out = local.toMutableList()
    for (item in imported) {
        val idx = out.indexOfFirst { sameFavorite(it, item) || favoriteIdentity(it) == favoriteIdentity(item) }
        if (idx < 0) out.add(item)
        else {
            val previous = out[idx]
            val newer = if (item.checkedAt > previous.checkedAt) item else previous
            val other = if (newer === item) previous else item
            out[idx] = newer.copy(
                year = newer.year.ifBlank { other.year },
                typeName = newer.typeName.ifBlank { other.typeName },
                cover = newer.cover.ifBlank { other.cover },
                episodeCount = maxOf(previous.episodeCount, item.episodeCount),
                newEpisodes = maxOf(previous.newEpisodes, item.newEpisodes),
            )
        }
    }
    return out
}
