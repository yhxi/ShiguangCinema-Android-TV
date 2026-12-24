package com.lshai.cloudscreen

import android.view.KeyEvent

/** Coalesce a remote's rapid seek events without losing the user's intended target. */
internal class TvSeekBurst {
    var targetMs = -1L
        private set
    private var media = ""
    private var mediaIndex = -1
    private var startedAt = 0L
    val isPending: Boolean get() = targetMs >= 0L

    fun queue(nowMs: Long, mediaUrl: String, baseMs: Long, deltaMs: Long, durationMs: Long, itemIndex: Int = 0): Long {
        if (!isPending || media != mediaUrl || mediaIndex != itemIndex) {
            media = mediaUrl
            mediaIndex = itemIndex
            targetMs = baseMs.coerceAtLeast(0L)
            startedAt = nowMs
        }
        val raw = targetMs + deltaMs
        targetMs = if (durationMs > 0L) raw.coerceIn(0L, durationMs) else raw.coerceAtLeast(0L)
        // Brief bursts settle after 140 ms; a long-held key commits at least every 480 ms.
        return minOf(140L, (480L - (nowMs - startedAt)).coerceAtLeast(0L))
    }

    fun take(mediaUrl: String, itemIndex: Int = 0): Long? {
        val value = targetMs.takeIf { isPending && media == mediaUrl && mediaIndex == itemIndex }
        cancel()
        return value
    }

    fun cancel() { targetMs = -1L; media = ""; mediaIndex = -1; startedAt = 0L }
}

internal object TvRemoteKeys {
    fun isPlaybackKey(keyCode: Int): Boolean = isOneShot(keyCode) || when (keyCode) {
        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_REWIND -> true
        else -> false
    }

    fun isOneShot(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_SPACE,
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PREVIOUS,
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_BACK,
        KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_M -> true
        else -> false
    }
}
