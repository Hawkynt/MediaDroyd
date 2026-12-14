package com.hawkynt.mediadroyd.cast

import java.io.ByteArrayInputStream
import java.util.ArrayDeque

/**
 * Serves an encoded Cast stream as a growing HLS event playlist and fragmented MP4 (RFC 8216 §6.2.1). An event
 * playlist, not a rolling live one: the Chromecast's player then pauses and plays on in place, where on a live
 * playlist it jumps back near the newest segment when played again, or fetches nothing more once the playlist stood
 * still while paused. Every segment stays listed — an event playlist only grows — by a short name beside the
 * playlist; only the newest [kept] are still served, the receiver playing a few seconds behind them.
 */
class CastLiveStream(
    private val server: CastServer,
    private val kept: Int = 32,
    private val targetSeconds: Long = 3,
) : AutoCloseable {

    init {
        require(kept >= 3 && targetSeconds in 1..60)
    }

    private val playlist = StringBuilder()
    private val served = ArrayDeque<String>()
    private var next = 0L
    private var closed = false

    private var initializationUrl: String? = null

    /** A stable address whose playlist follows the encoder. */
    val url: String = server.serve("live.m3u8", ::playlist)

    /** Registers the shared [initialization] segment and appends a fragment. */
    @Synchronized
    fun publish(bytes: ByteArray, durationUs: Long, initialization: ByteArray) {
        check(!closed)
        require(bytes.isNotEmpty() && initialization.isNotEmpty())
        require(durationUs in 1 until (targetSeconds * 1_000_000 + 500_000))
        if (initializationUrl == null) {
            val header = source(initialization, "video/mp4")
            initializationUrl = server.serveBeside(url, "init.mp4") { header }
        }
        val name = "${next++}.m4s"
        val asset = source(bytes, "video/mp4")
        served += server.serveBeside(url, name) { asset }
        playlist.append("#EXTINF:").append(durationUs / 1_000_000.0).append(",\n").append(name).append('\n')
        while (served.size > kept) server.forget(served.removeFirst())
    }

    @Synchronized
    private fun playlist(): CastServer.Source? {
        if (closed) return null
        val bytes = buildString {
            appendLine("#EXTM3U")
            appendLine("#EXT-X-VERSION:7")
            appendLine("#EXT-X-TARGETDURATION:$targetSeconds")
            appendLine("#EXT-X-PLAYLIST-TYPE:EVENT")
            appendLine("#EXT-X-MEDIA-SEQUENCE:0")
            appendLine("#EXT-X-INDEPENDENT-SEGMENTS")
            if (initializationUrl != null) appendLine("#EXT-X-MAP:URI=\"init.mp4\"")
            append(playlist)
        }.toByteArray()
        return source(bytes, "application/vnd.apple.mpegurl")
    }

    @Synchronized
    override fun close() {
        closed = true
        server.forget(url)
        initializationUrl?.let(server::forget)
        served.forEach(server::forget)
        served.clear()
    }

    private fun source(bytes: ByteArray, type: String) = CastServer.Source(bytes.size.toLong(), type) {
        ByteArrayInputStream(bytes, it.toInt(), bytes.size - it.toInt())
    }
}
