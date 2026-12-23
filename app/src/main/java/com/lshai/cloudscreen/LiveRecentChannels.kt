package com.lshai.cloudscreen

private const val MAX_LIVE_RECENTS = 8

/** Only one-way digests are persisted, and only after the selected channel renders. */
internal fun isLiveChannelDigest(value: String): Boolean =
    value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }

internal fun sanitizeLiveRecents(values: List<String>): List<String> =
    values.filter(::isLiveChannelDigest).distinct().take(MAX_LIVE_RECENTS)

internal fun rememberLiveChannel(recent: List<String>, channel: String): List<String> =
    sanitizeLiveRecents(listOf(channel) + recent)

/** Resolve by stable identity rather than index; refreshed or reordered playlists can drop channels. */
internal fun recentLiveChannelIndices(recent: List<String>, channelIds: List<String>): List<Int> {
    val lookup = channelIds.withIndex().associate { it.value to it.index }
    return sanitizeLiveRecents(recent).mapNotNull(lookup::get)
}

internal fun previousLiveChannelIndex(recent: List<String>, channelIds: List<String>, current: Int): Int? =
    recentLiveChannelIndices(recent, channelIds).firstOrNull { it != current }
