package com.hawkynt.mediadroyd.player

/**
 * A Matroska file's frame rate, from its first bytes: its video track's `DefaultDuration` — every frame's length in
 * nanoseconds. Media3's Matroska reader reads it but never hands it on (`Format.frameRate` stays unset for every
 * Matroska file), so without this the player knows no frame rate to keep the picture even by (PlaybackMath.evenPlayback).
 *
 * The element IDs are Matroska's own (RFC 9559): Segment, Tracks, TrackEntry, TrackType, DefaultDuration, Cluster.
 */
object MatroskaFrameRate {

    private const val EBML = 0x1A45DFA3L
    private const val SEGMENT = 0x18538067L
    private const val TRACKS = 0x1654AE6BL
    private const val TRACK_ENTRY = 0xAEL
    private const val TRACK_TYPE = 0x83L
    private const val DEFAULT_DURATION = 0x23E383L
    private const val CLUSTER = 0x1F43B675L
    private const val TRACK_TYPE_VIDEO = 1L

    /**
     * The frame rate of the first video track the Matroska [header] (a file's first bytes) declares before its first
     * cluster, in frames a second; 0 where it declares none, or the header ends before it says.
     */
    fun of(header: ByteArray): Float {
        val first = element(header, 0, header.size) ?: return 0f
        if (first.id != EBML) return 0f
        var at = first.end
        while (true) {
            val e = element(header, at, header.size) ?: return 0f
            if (e.id == SEGMENT) return inSegment(header, e.body, e.end)
            at = e.end
        }
    }

    private fun inSegment(bytes: ByteArray, from: Int, until: Int): Float {
        var at = from
        while (true) {
            val e = element(bytes, at, until) ?: return 0f
            when (e.id) {
                CLUSTER -> return 0f
                TRACKS -> inTracks(bytes, e.body, e.end).takeIf { it > 0f }?.let { return it }
            }
            at = e.end
        }
    }

    private fun inTracks(bytes: ByteArray, from: Int, until: Int): Float {
        var at = from
        while (true) {
            val e = element(bytes, at, until) ?: return 0f
            if (e.id == TRACK_ENTRY) videoRate(bytes, e.body, e.end).takeIf { it > 0f }?.let { return it }
            at = e.end
        }
    }

    /** The rate a TrackEntry's body declares where it is a video track; 0 otherwise. */
    private fun videoRate(bytes: ByteArray, from: Int, until: Int): Float {
        var type = 0L
        var durationNs = 0L
        var at = from
        while (true) {
            val e = element(bytes, at, until) ?: break
            if (!e.complete) break
            when (e.id) {
                TRACK_TYPE -> type = uint(bytes, e.body, e.end)
                DEFAULT_DURATION -> durationNs = uint(bytes, e.body, e.end)
            }
            at = e.end
        }
        return if (type == TRACK_TYPE_VIDEO && durationNs > 0) (1e9 / durationNs).toFloat() else 0f
    }

    /**
     * An element at [at]: its ID (marker bits kept, as IDs are written), where its body begins and ends — cut at
     * [until] where it runs past it ([Element.complete] false), and running to [until] where its size is unknown.
     */
    private class Element(val id: Long, val body: Int, val end: Int, val complete: Boolean)

    private fun element(bytes: ByteArray, at: Int, until: Int): Element? {
        if (at >= until) return null
        val idLength = vintLength(bytes[at])
        if (idLength == 0 || idLength > 4 || at + idLength >= until) return null
        val id = (0 until idLength).fold(0L) { v, i -> (v shl 8) or (bytes[at + i].toLong() and 0xFF) }
        val sizeAt = at + idLength
        val sizeLength = vintLength(bytes[sizeAt])
        if (sizeLength == 0 || sizeAt + sizeLength > until) return null
        val mask = (1 shl (8 - sizeLength)) - 1
        var size = (bytes[sizeAt].toLong() and mask.toLong())
        var unknown = size == mask.toLong()
        for (i in 1 until sizeLength) {
            val b = bytes[sizeAt + i].toLong() and 0xFF
            size = (size shl 8) or b
            unknown = unknown && b == 0xFFL
        }
        val body = sizeAt + sizeLength
        if (unknown) return Element(id, body, until, complete = false)
        val end = body + size
        return if (end <= until) Element(id, body, end.toInt(), true) else Element(id, body, until, false)
    }

    /** How many bytes the variable-length integer opening with [first] takes: its leading zero bits plus one. */
    private fun vintLength(first: Byte): Int {
        val b = first.toInt() and 0xFF
        return if (b == 0) 0 else Integer.numberOfLeadingZeros(b) - 23
    }

    private fun uint(bytes: ByteArray, from: Int, until: Int): Long =
        (from until until).fold(0L) { v, i -> (v shl 8) or (bytes[i].toLong() and 0xFF) }
}
