package com.lshai.cloudscreen

import org.junit.Assert.*
import org.junit.Test

class LiveRecentChannelsTest {
    private fun key(index: Int) = stableDigest("channel-$index")

    @Test fun recentChannelsAreBoundedDistinctAndMostRecentFirst() {
        var recent = emptyList<String>()
        for (i in 0..12) recent = rememberLiveChannel(recent, key(i))
        assertEquals((12 downTo 5).map(::key), recent)
        recent = rememberLiveChannel(recent, key(9))
        assertEquals(key(9), recent.first())
        assertEquals(8, recent.distinct().size)
    }

    @Test fun reorderedOrMissingChannelsResolveByIdentity() {
        val recent = listOf(key(1), key(2), key(3))
        val ids = listOf(key(3), key(4), key(1))
        assertEquals(listOf(2, 0), recentLiveChannelIndices(recent, ids))
        assertEquals(0, previousLiveChannelIndex(recent, ids, 2))
    }

    @Test fun previousChannelTogglesAfterSuccessfulTune() {
        val ids = listOf(key(1), key(2))
        var recent = rememberLiveChannel(emptyList(), key(1))
        recent = rememberLiveChannel(recent, key(2))
        assertEquals(0, previousLiveChannelIndex(recent, ids, 1))
        recent = rememberLiveChannel(recent, key(1))
        assertEquals(1, previousLiveChannelIndex(recent, ids, 0))
    }

    @Test fun invalidStorageAndMissingPreviousIgnoreRawUrls() {
        assertEquals(listOf(key(1)), sanitizeLiveRecents(listOf("https://example.com/private", key(1), key(1))))
        assertNull(previousLiveChannelIndex(listOf(key(1)), listOf(key(1)), 0))
        assertNull(previousLiveChannelIndex(listOf(key(2)), listOf(key(1)), 0))
    }
}
