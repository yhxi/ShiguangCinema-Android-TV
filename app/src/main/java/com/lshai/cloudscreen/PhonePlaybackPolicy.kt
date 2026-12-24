package com.lshai.cloudscreen

/** Do not freeze automatic playback behind the lock screen, PiP or background audio. */
internal fun phonePlaybackShowsCountdown(foreground: Boolean, locked: Boolean, pip: Boolean): Boolean =
    foreground && !locked && !pip
