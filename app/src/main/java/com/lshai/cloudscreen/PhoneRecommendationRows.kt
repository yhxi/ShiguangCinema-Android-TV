package com.lshai.cloudscreen

/** Keep the phone's existing title-deduplication behavior, scoped to the selected category. */
internal fun phoneRecommendationIdentity(type: String, item: DoubanItem): String =
    "$type:" + item.title.trim()

/**
 * Merge a phone recommendation response. An incomplete first page keeps the previously
 * cached rows not included in the successful sources; an appended page never moves existing
 * rows, but replaces a matching row's metadata with its freshest version.
 */
internal fun mergePhoneRecommendationRows(
    previous: List<DoubanItem>,
    incoming: List<DoubanItem>,
    append: Boolean,
    partial: Boolean,
): List<DoubanItem> {
    val fresh = incoming.distinctBy { it.title.trim() }
    if (!append && !partial) return fresh
    val byTitle = fresh.associateBy { it.title.trim() }
    val old = previous.distinctBy { it.title.trim() }
    if (!append) return fresh + old.filter { it.title.trim() !in byTitle }
    val existingTitles = old.mapTo(hashSetOf()) { it.title.trim() }
    return old.map { byTitle[it.title.trim()] ?: it } + fresh.filter { it.title.trim() !in existingTitles }
}
