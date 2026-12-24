package com.lshai.cloudscreen

internal data class TvDisplayOptions(val font: Int = 0, val density: Int = 0, val gutter: Int = 0) {
    fun fontFactor(widthDp: Int, systemScale: Float): Float = when (font.coerceIn(-1, 1)) {
        -1 -> .92f
        1 -> minOf(if (widthDp < 760) 1.10f else 1.13f, (1.58f / systemScale.coerceAtLeast(1f)).coerceAtLeast(1f))
        else -> 1f
    }

    fun gutterDp(widthDp: Int, baseDp: Int): Int {
        val extra = gutter.coerceIn(0, 2) * 12
        return minOf(baseDp + extra, (widthDp / 9).coerceAtLeast(baseDp))
    }

    fun homeLayout(widthDp: Int): TvHomeLayout {
        val base = TvHomeLayout.forWidth(widthDp)
        val side = gutterDp(widthDp, base.sideDp)
        val columns = if (density == 0 && gutter == 0) base.columns else {
            val maxColumns = ((widthDp - 2 * side) / 98).coerceIn(3, 8)
            (base.columns + density.coerceIn(-1, 1)).coerceIn(3, maxColumns)
        }
        return TvHomeLayout(columns, side)
    }
}

internal data class TvRecommendationPreview(val title: String, val meta: String, val summary: String)

/** Keep optional network-provided metadata bounded and never stringify an absent JSON object. */
internal fun recommendationText(value: String, limit: Int): String {
    val clean = stripHtml(value).trim()
    if (clean.isEmpty() || clean.equals("null", true) || clean.equals("undefined", true) ||
        clean.equals("n/a", true) || clean == "暂无") return ""
    return if (clean.length <= limit) clean else clean.take(limit - 1) + "…"
}

/** Use real metadata only. The requested media category is a valid fallback, not a guessed genre. */
internal fun tvRecommendationPreview(item: DoubanItem, category: String): TvRecommendationPreview {
    val title = recommendationText(item.title, 160)
    val year = recommendationText(item.year, 16).takeIf { it.matches(Regex("[0-9]{4}")) }.orEmpty()
    val type = recommendationText(item.mediaKind, 44).let {
        when (it.lowercase()) {
            "tv" -> "剧集"
            "movie" -> "电影"
            "show" -> "综艺"
            else -> it
        }
    }.ifBlank {
        when (category) { "tv" -> "剧集"; "movie" -> "电影"; "show" -> "综艺"; else -> "" }
    }
    val score = item.rating.trim().toDoubleOrNull()?.takeIf { it > 0.0 && it <= 10.0 }
        ?.let { "评分 " + item.rating.trim() }.orEmpty()
    return TvRecommendationPreview(title, listOf(year, type, score).filter { it.isNotBlank() }.joinToString(" · "),
        recommendationText(item.summary, 210))
}
