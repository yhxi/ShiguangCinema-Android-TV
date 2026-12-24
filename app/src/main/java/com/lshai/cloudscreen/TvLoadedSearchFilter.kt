package com.lshai.cloudscreen

/** Local search-view matching, separate from the upstream search keyword. */
internal fun tvLoadedTitleMatches(title: String, rawQuery: String, initialsCache: MutableMap<String, String>): Boolean {
    val query = rawQuery.trim().lowercase()
    if (query.isEmpty() || title.lowercase().contains(query)) return true
    val letters = query.filterNot { it.isWhitespace() }
    if (letters.isEmpty() || !letters.all { it in 'a'..'z' || it in '0'..'9' }) return false
    val initials = initialsCache.getOrPut(title) { PinyinInitials.initialsOf(title) }
    return initials.startsWith(letters) || (letters.length >= 2 && initials.contains(letters))
}

/**
 * Work on already-loaded results only. Apply the selected source first, then match
 * group names. If a member matches, keep its group's alternatives from that same scope.
 * Source responses, cached search payloads and failed-source retries stay untouched.
 */
internal fun filterLoadedTvSearchResults(
    items: List<SearchItem>,
    sourceName: String,
    query: String,
    initialsCache: MutableMap<String, String> = mutableMapOf(),
): List<SearchItem> {
    val scoped = if (sourceName.isEmpty()) items else items.filter { it.sourceName == sourceName }
    if (query.isBlank()) return scoped
    val matchingKeys = scoped.asSequence()
        .filter { tvLoadedTitleMatches(it.name, query, initialsCache) }
        .map { it.workKey() }
        .toSet()
    return scoped.filter { it.workKey() in matchingKeys }
}
