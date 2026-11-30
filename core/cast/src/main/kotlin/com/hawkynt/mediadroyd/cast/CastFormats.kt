package com.hawkynt.mediadroyd.cast

/**
 * Which videos a Chromecast plays as they are, and the MIME type they are announced with: Google's list of the
 * containers its receivers take (developers.google.com/cast/docs/media — MP4, WebM, MPEG-2 TS; Matroska on the
 * Chromecast with Google TV and later). The rest — AVI, Windows Media, Flash, MPEG program streams… — it does not
 * play: the cast button says so instead of sending them.
 */
object CastFormats {

    private val TYPES = mapOf(
        "mp4" to "video/mp4",
        "m4v" to "video/mp4",
        "mov" to "video/mp4",
        "webm" to "video/webm",
        "mkv" to "video/x-matroska",
        "mk3d" to "video/x-matroska",
        "ts" to "video/mp2t",
        "m2ts" to "video/mp2t",
        "mts" to "video/mp2t",
    )

    /** The type to announce the video at [path] with; null where a Chromecast does not play its container. */
    fun contentType(path: String): String? =
        TYPES[path.substringAfterLast('/').substringAfterLast('.', "").lowercase()]
}
