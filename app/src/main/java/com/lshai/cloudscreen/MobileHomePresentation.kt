package com.lshai.cloudscreen

/** Phone-only compact layout; no dependence on Android views or the TV's layout policies. */
internal const val MOBILE_RECENT_LIMIT = 2

/** Shorter, but center-cropped (never stretched), portrait cards. Landscape also has a cap. */
internal fun mobileRecentPosterHeightPx(widthPx: Int, maxHeightPx: Int): Int =
    (widthPx.coerceAtLeast(1) * 1.13f).toInt().coerceIn(1, maxHeightPx.coerceAtLeast(1))

/** Keep a full touch target as text grows with system settings. */
internal fun mobileHomeButtonHeightDp(fontScale: Float): Int =
    maxOf(48, (36 * fontScale.coerceAtLeast(1f)).toInt())

internal fun mobileHomeTileHeightDp(fontScale: Float): Int =
    maxOf(62, 38 + (20 * fontScale.coerceAtLeast(1f)).toInt())

/** Two child cards fit the phone overview; any additional entries remain swipeable. */
internal fun mobileChildCardWidthPx(widthPx: Int, sidePx: Int, gapPx: Int, capPx: Int): Int =
    ((widthPx - sidePx * 2 - gapPx) / 2).coerceIn(1, capPx.coerceAtLeast(1))

internal fun mobileChildSectionSurface(index: Int): Int = when (index) {
    0 -> 0xFFFFF0DC.toInt()
    1 -> 0xFFDDF1E6.toInt()
    else -> 0xFFE1EDF8.toInt()
}
