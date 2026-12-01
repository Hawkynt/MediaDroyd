package com.hawkynt.mediadroyd.cast

/**
 * A video as the Chromecast is told it: where it fetches it ([url], served by CastServer), its MIME [contentType],
 * what the TV shows while it loads ([title], [subtitle] — a show's name, say), its length where known, and the
 * [subtitles] it may show, each a WebVTT file of its own. [live] means the receiver starts at the live edge.
 */
data class CastMedia(
    val url: String,
    val contentType: String,
    val title: String? = null,
    val subtitle: String? = null,
    val durationMs: Long? = null,
    val subtitles: List<Subtitle> = emptyList(),
    val live: Boolean = false,
) {
    /** A subtitle track: its number among the video's tracks ([id]), its WebVTT file, language (BCP 47) and name. */
    data class Subtitle(val id: Int, val url: String, val language: String, val name: String)
}
