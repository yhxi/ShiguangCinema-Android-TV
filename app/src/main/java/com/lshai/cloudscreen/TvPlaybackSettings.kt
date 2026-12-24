package com.lshai.cloudscreen

import java.security.MessageDigest
import java.util.Locale

/** Work identity intentionally prefers isolation over guessing which remakes are the same. */
internal fun tvPlaybackWorkKey(title: String, year: String, type: String, source: String, vodId: String, mediaUrl: String): String? {
    if (title.isBlank()) return null
    val fields = if (source.isNotBlank() && vodId.isNotBlank())
        listOf("provider", title.trim(), year.trim(), type.trim(), source.trim(), vodId.trim())
    else if (mediaUrl.isNotBlank()) listOf("media", title.trim(), year.trim(), type.trim(), source.trim(), mediaUrl)
    else return null
    val identity = fields.joinToString("") { "${it.length}:$it" }
    return MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }
}

internal data class TvSubtitleChoice(val off: Boolean = false, val language: String? = null, val label: String? = null)

internal fun tvTrackChoice(language: String?, label: String?): TvSubtitleChoice = TvSubtitleChoice(
    language = language?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() && it != "und" },
    label = label?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
)
