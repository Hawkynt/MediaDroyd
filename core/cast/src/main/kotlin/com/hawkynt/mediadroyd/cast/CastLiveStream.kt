package com.hawkynt.mediadroyd.cast

import java.io.ByteArrayInputStream
import java.util.ArrayDeque

/** Serves the rolling HLS playlist and MPEG-TS segments of an encoded Cast stream (RFC 8216). */
class CastLiveStream(
    private val server: CastServer,
    private val playlistSize: Int = 6,
    private val targetSeconds: Long = 3,
) : AutoCloseable {

    private class Segment(val number: Long, val durationUs: Long, val url: String)

    init {
        require(playlistSize >= 3 && targetSeconds in 1..60)
    }

    private val segments = ArrayDeque<Segment>()
    private val retired = ArrayDeque<Pair<String, Long>>()
    private var windowUs = 0L
    private var longestWindowUs = 0L
    private var publishedUs = 0L
    private var next = 0L
    private var closed = false

    /** A stable address whose playlist follows the encoder. */
    val url: String = server.serve("live.m3u8", ::playlist)

    /** Adds one MPEG-TS segment beginning at an independently decodable video frame. */
    @Synchronized
    fun publish(bytes: ByteArray, durationUs: Long) {
        check(!closed)
        require(bytes.isNotEmpty() && durationUs in 1 until (targetSeconds * 1_000_000 + 500_000))
        val number = next++
        val asset = source(bytes, "video/mp2t")
        segments += Segment(number, durationUs, server.serve("$number.ts") { asset })
        publishedUs += durationUs
        windowUs += durationUs
        val minimumWindowUs = 3 * targetSeconds * 1_000_000
        while (segments.size > playlistSize && windowUs - segments.first.durationUs >= minimumWindowUs) {
            val removed = segments.removeFirst()
            windowUs -= removed.durationUs
            retired.addLast(removed.url to publishedUs + longestWindowUs + removed.durationUs)
        }
        longestWindowUs = maxOf(longestWindowUs, windowUs)
        // A receiver can still finish fetching any published version of the playlist.
        while (retired.peekFirst()?.second?.let { it <= publishedUs } == true) {
            server.forget(retired.removeFirst().first)
        }
    }

    @Synchronized
    private fun playlist(): CastServer.Source? {
        if (closed) return null
        val bytes = buildString {
            appendLine("#EXTM3U")
            appendLine("#EXT-X-VERSION:3")
            appendLine("#EXT-X-TARGETDURATION:$targetSeconds")
            appendLine("#EXT-X-MEDIA-SEQUENCE:${segments.peekFirst()?.number ?: next}")
            appendLine("#EXT-X-INDEPENDENT-SEGMENTS")
            for (segment in segments) {
                appendLine("#EXTINF:${segment.durationUs / 1_000_000.0},")
                appendLine(segment.url)
            }
        }.toByteArray()
        return source(bytes, "application/vnd.apple.mpegurl")
    }

    @Synchronized
    override fun close() {
        closed = true
        server.forget(url)
        segments.forEach { server.forget(it.url) }
        segments.clear()
        retired.forEach { server.forget(it.first) }
        retired.clear()
    }

    private fun source(bytes: ByteArray, type: String) = CastServer.Source(bytes.size.toLong(), type) {
        ByteArrayInputStream(bytes, it.toInt(), bytes.size - it.toInt())
    }
}
