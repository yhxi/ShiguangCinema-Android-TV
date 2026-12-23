package com.lshai.cloudscreen

import androidx.media3.common.C
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.common.Timeline

/** Runtime policy driven by actual network estimates and observed stalls. Values are thread-safe. */
internal class AutoBufferPolicy(private val lowRam: Boolean, initialKbps: Int) {
    @Volatile private var bandwidthKbps = initialKbps.coerceAtLeast(0)
    @Volatile private var pressureUntil = 0L

    fun bandwidth(bitsPerSecond: Long) {
        if (bitsPerSecond > 0L) bandwidthKbps = (bitsPerSecond / 1000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    fun stalled(now: Long) { pressureUntil = now + 90_000L }
    fun targetMillis(now: Long, rebuffering: Boolean): Int {
        val unstable = now < pressureUntil || bandwidthKbps in 1..2499
        val fast = bandwidthKbps >= 12_000 && !unstable
        return when {
            rebuffering && unstable -> if (lowRam) 3_000 else 6_000
            rebuffering && fast -> 1_500
            rebuffering -> 3_000
            unstable -> 1_800
            fast -> 500
            else -> 1_250
        }
    }
}

@androidx.media3.common.util.UnstableApi
internal class AdaptiveVodLoadControl(private val policy: AutoBufferPolicy, lowRam: Boolean) : DefaultLoadControl(
    DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE),
    if (lowRam) 12_000 else 20_000, if (lowRam) 30_000 else 60_000,
    500, 1_000, if (lowRam) 32 * 1024 * 1024 else 64 * 1024 * 1024, false, 0, false
) {
    private val allocationSoftLimit = if (lowRam) 32 * 1024 * 1024 else 64 * 1024 * 1024
    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean {
        if (!super.shouldStartPlayback(parameters)) return false
        // Keep the live offset rule and size cap. Never require another segment once allocation is full.
        if (parameters.targetLiveOffsetUs != C.TIME_UNSET || allocator.totalBytesAllocated >= allocationSoftLimit) return true
        val bufferedTime = parameters.bufferedDurationUs / 1000.0 / parameters.playbackSpeed.coerceAtLeast(0.1f)
        return bufferedTime >= policy.targetMillis(android.os.SystemClock.elapsedRealtime(), parameters.rebuffering)
    }
    // No downloading separate, future episode media just to warm it.
    override fun shouldContinuePreloading(timeline: Timeline, mediaPeriodId: MediaSource.MediaPeriodId, bufferedDurationUs: Long) = false
}

internal data class VodRecoveryPoint(val url: String, val index: Int, val positionMs: Long, val shouldPlay: Boolean) {
    fun matches(url: String, index: Int) = this.url == url && this.index == index
}

/** A failed/idle source must not replace the recorded progress with an unknown zero. */
internal fun recoveryPosition(current: Long, known: Long, saved: Long, isReady: Boolean): Long =
    if (isReady) current.coerceAtLeast(0L) else current.takeIf { it > 0 } ?: maxOf(known, saved, 0L)

internal fun canWarmEpisodeMetadata(isPlaying: Boolean, ready: Boolean, bufferedAheadMs: Long, lowRamOrTrim: Boolean, online: Boolean): Boolean =
    isPlaying && ready && bufferedAheadMs >= 3_000L && !lowRamOrTrim && online
