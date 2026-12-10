package com.hawkynt.mediadroyd.library.disc

import com.hawkynt.mediadroyd.library.FsFile
import java.io.InputStream

/**
 * A run of [length] bytes from [file], starting at [offset]; with no file, [length] zero bytes (an extent a disc image
 * leaves unrecorded).
 */
data class Segment(val file: FsFile?, val offset: Long, val length: Long)

/** Bytes laid end to end from [segments], read from [start] on: one stream per segment, each opened as it is reached. */
internal class SegmentStream(private val segments: List<Segment>, start: Long) : InputStream() {
    private var index = 0
    private var within = 0L
    private var current: InputStream? = null

    init {
        var skip = start
        while (index < segments.size && skip >= segments[index].length) {
            skip -= segments[index].length
            index++
        }
        within = skip
    }

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        while (index < segments.size) {
            val segment = segments[index]
            val left = segment.length - within
            if (left <= 0) {
                next()
                continue
            }
            val wanted = minOf(len.toLong(), left).toInt()
            val file = segment.file
            if (file == null) {
                b.fill(0, off, off + wanted)
                within += wanted
                return wanted
            }
            val stream = current ?: file.open(segment.offset + within).also { current = it }
            val read = stream.read(b, off, wanted)
            if (read < 0) {
                // The file ends before the segment does: what is missing reads as nothing more of it.
                next()
                continue
            }
            within += read
            return read
        }
        return -1
    }

    private fun next() {
        current?.close()
        current = null
        index++
        within = 0
    }

    override fun close() {
        current?.close()
        current = null
        index = segments.size
    }
}

/** Big- and little-endian numbers out of a byte array, as the disc structures store them. */
internal object Bytes {
    fun u8(b: ByteArray, at: Int): Int = b[at].toInt() and 0xff

    fun u16be(b: ByteArray, at: Int): Int = (u8(b, at) shl 8) or u8(b, at + 1)

    fun u32be(b: ByteArray, at: Int): Long = (u16be(b, at).toLong() shl 16) or u16be(b, at + 2).toLong()

    fun u16le(b: ByteArray, at: Int): Int = u8(b, at) or (u8(b, at + 1) shl 8)

    fun u32le(b: ByteArray, at: Int): Long = u16le(b, at).toLong() or (u16le(b, at + 2).toLong() shl 16)

    fun u64le(b: ByteArray, at: Int): Long = u32le(b, at) or (u32le(b, at + 4) shl 32)

    fun ascii(b: ByteArray, at: Int, length: Int): String =
        String(b, at, length, Charsets.ISO_8859_1).trimEnd('\u0000', ' ')
}

/** Reads all [length] bytes at [at] from [file]; null where the file ends first or cannot be read. */
internal fun readBytes(file: FsFile, at: Long, length: Int): ByteArray? = runCatching {
    file.open(at).use { stream ->
        val buffer = ByteArray(length)
        var done = 0
        while (done < length) {
            val read = stream.read(buffer, done, length - done)
            if (read < 0) return@runCatching null
            done += read
        }
        buffer
    }
}.getOrNull()

/** The whole of a small [file] (an IFO, a playlist); null when it cannot be read or is larger than [limit]. */
internal fun readSmall(file: FsFile, limit: Int = 4 shl 20): ByteArray? = runCatching {
    file.open().use { stream ->
        val bytes = stream.readNBytes(limit + 1)
        if (bytes.size > limit) null else bytes
    }
}.getOrNull()
