package com.lshai.cloudscreen

/** Pure TV home layout and focus rules, independent of Android views. */
internal data class TvHomeLayout(val columns: Int, val sideDp: Int) {
    companion object {
        fun forWidth(widthDp: Int): TvHomeLayout = when {
            widthDp < 760 -> TvHomeLayout(4, 24)
            widthDp < 1000 -> TvHomeLayout(5, 36)
            widthDp < 1440 -> TvHomeLayout(6, 48)
            else -> TvHomeLayout(7, 56)
        }
    }
    fun posterWidthPx(widthPx: Int, sidePx: Int, cellPaddingPx: Int): Int =
        ((widthPx - 2 * sidePx) / columns - 2 * cellPaddingPx).coerceAtLeast(1)
}

internal fun tvHomeWorkKey(type: String, item: DoubanItem): String {
    val id = item.subjectId.trim()
    return if (id.isNotEmpty()) "$type:id:$id"
    else "$type:legacy:" + stableDigest(item.title.trim().length.toString() + ":" + item.title.trim() + item.cover.trim())
}

/** Fallback only for an old cache/navigation state without a subject ID. Never guess between homonyms. */
internal fun tvHomeFocusIndex(type: String, items: List<DoubanItem>, key: String?, legacyTitle: String?): Int {
    if (key != null) {
        val exact = items.indexOfFirst { tvHomeWorkKey(type, it) == key }
        if (exact >= 0) return exact
        if (!key.startsWith("$type:legacy:")) return -1
    }
    if (legacyTitle.isNullOrBlank()) return -1
    val matches = items.indices.filter { items[it].title == legacyTitle }
    return matches.singleOrNull() ?: -1
}

/** Number of upcoming poster rows to warm without overwhelming old TV boxes. */
internal fun tvHomePrefetchIndices(lastAdapterPosition: Int, count: Int, columns: Int, rows: Int): IntRange {
    if (lastAdapterPosition < 0 || count <= 0) return IntRange.EMPTY
    val from = lastAdapterPosition.coerceAtMost(count)
    val end = (from + columns.coerceAtLeast(1) * rows.coerceIn(1, 3)).coerceAtMost(count)
    return from until end
}

/** An old cache row can adopt an ID only when its exact title/poster match is unique on both sides. */
internal fun tvHomeLegacyUpgrade(type: String, item: DoubanItem, old: List<DoubanItem>, new: List<DoubanItem>): String? {
    if (item.subjectId.isNotBlank() || item.cover.isBlank()) return null
    fun same(candidate: DoubanItem) = candidate.title == item.title && candidate.cover == item.cover
    if (old.count(::same) != 1) return null
    return new.singleOrNull(::same)?.takeIf { it.subjectId.isNotBlank() }?.let { tvHomeWorkKey(type, it) }
}

internal fun mergeTvHomePartial(type: String, fresh: List<DoubanItem>, cached: List<DoubanItem>): List<DoubanItem> {
    val freshKeys = fresh.mapTo(mutableSetOf()) { tvHomeWorkKey(type, it) }
    val remaining = cached.filter {
        val key = tvHomeLegacyUpgrade(type, it, cached, fresh) ?: tvHomeWorkKey(type, it)
        key !in freshKeys
    }
    return (fresh + remaining).distinctBy { tvHomeWorkKey(type, it) }
}

/** Four continuing-watching cards fit the TV child overview including each trailing gap. */
internal const val TV_CHILDREN_RECENT_LIMIT = 4

internal fun tvChildrenRecentCardWidthPx(widthPx: Int, sidePx: Int, gapPx: Int, maxWidthPx: Int): Int =
    ((widthPx - 2 * sidePx - TV_CHILDREN_RECENT_LIMIT * gapPx) / TV_CHILDREN_RECENT_LIMIT)
        .coerceIn(1, maxWidthPx.coerceAtLeast(1))

/** Keep TV gutters proportional on compact/720p logical displays, with a safe edge margin. */
internal fun tvSafePagePaddingDp(widthDp: Int, requestedDp: Int): Int =
    if (widthDp < 760) minOf(requestedDp, (widthDp / 20).coerceAtLeast(16))
    else requestedDp
