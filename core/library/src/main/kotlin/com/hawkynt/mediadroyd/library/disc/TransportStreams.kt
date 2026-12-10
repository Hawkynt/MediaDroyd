package com.hawkynt.mediadroyd.library.disc

import com.hawkynt.mediadroyd.library.FsFile
import com.hawkynt.mediadroyd.library.disc.Bytes.u16be
import com.hawkynt.mediadroyd.library.disc.Bytes.u8

/**
 * The program map of an MPEG transport stream: its elementary streams' PIDs and stream types in the order the PMT
 * lists them — the order FFmpeg's demuxer makes its streams in, which is how a Blu-ray title's sound and subtitle
 * streams, read by FFmpeg, find their languages in the playlist's stream table. Read from ISO/IEC 13818-1 (2.4.4).
 */
object TransportStreams {

    private const val TS_PACKET = 188
    private const val SYNC = 0x47

    /** An elementary stream of the program: its [pid] and [type] (`0x81` AC-3, `0x90` PGS, …). */
    data class Entry(val pid: Int, val type: Int)

    /** What a demuxer's stream is, for [languages]. */
    enum class Kind { AUDIO, SUBTITLE, OTHER }

    // A Blu-ray's sound stream types (MPEG, LPCM, AC-3, DTS, TrueHD, E-AC-3, DTS-HD, secondary AC-3 and DTS) and its
    // subtitle ones (presentation graphics, text), each a subtitle stream to FFmpeg.
    private val audioTypes = setOf(0x03, 0x04, 0x80, 0x81, 0x82, 0x83, 0x84, 0x85, 0x86, 0xa1, 0xa2)
    private val subtitleTypes = setOf(0x90, 0x92)

    /**
     * The languages of a demuxer's streams, by their index, for streams of the [kinds] it lists in the order of the
     * [program] map, as FFmpeg makes them: its n-th sound is the map's n-th sound, whose PID [title]'s stream table
     * names. A stream beyond the map's (FFmpeg's extra AC-3 core of a TrueHD stream) gets none.
     */
    fun languages(program: List<Entry>, title: DiscTitle, kinds: List<Kind>): Map<Int, String> {
        val byPid = (title.audio + title.subtitles).mapNotNull { s -> s.language?.let { s.id to it } }.toMap()
        val out = HashMap<Int, String>()
        for ((kind, types) in listOf(Kind.AUDIO to audioTypes, Kind.SUBTITLE to subtitleTypes)) {
            val pids = program.filter { it.type in types }.map { it.pid }
            kinds.withIndex().filter { it.value == kind }.forEachIndexed { n, stream ->
                pids.getOrNull(n)?.let { byPid[it] }?.let { out[stream.index] = it }
            }
        }
        return out
    }

    /** The first program's streams from the start of [file], in packets of [packetSize] bytes (188; 192 on a disc). */
    fun program(file: FsFile, packetSize: Int, limit: Int = 4 shl 20): List<Entry> {
        val prefix = packetSize - TS_PACKET
        var pmtPid = -1
        return runCatching {
            file.open().buffered(64 * 1024).use { stream ->
                val packet = ByteArray(packetSize)
                var read = 0
                while (read < limit) {
                    if (stream.readNBytes(packet, 0, packetSize) < packetSize) break
                    read += packetSize
                    if (u8(packet, prefix) != SYNC) continue
                    val pid = (u16be(packet, prefix + 1)) and 0x1fff
                    if (u8(packet, prefix + 1) and 0x40 == 0) continue
                    val section = section(packet, prefix) ?: continue
                    when {
                        pid == 0 && u8(packet, section) == 0x00 -> pmtPid = firstProgram(packet, section)
                        pid == pmtPid && u8(packet, section) == 0x02 -> return@runCatching streams(packet, section)
                    }
                }
                emptyList()
            }
        }.getOrDefault(emptyList())
    }

    /** Where a packet's section begins: past the header, any adaptation field and the pointer field. */
    private fun section(packet: ByteArray, start: Int): Int? {
        val control = (u8(packet, start + 3) shr 4) and 3
        if (control and 1 == 0) return null
        var at = start + 4
        if (control == 3) at += 1 + u8(packet, at)
        if (at >= packet.size) return null
        at += 1 + u8(packet, at)
        return at.takeIf { it + 3 <= packet.size }
    }

    private fun firstProgram(packet: ByteArray, at: Int): Int {
        val end = minOf(packet.size, at + 3 + (u16be(packet, at + 1) and 0x0fff) - 4)
        var p = at + 8
        while (p + 4 <= end) {
            if (u16be(packet, p) != 0) return u16be(packet, p + 2) and 0x1fff
            p += 4
        }
        return -1
    }

    private fun streams(packet: ByteArray, at: Int): List<Entry> {
        val end = minOf(packet.size, at + 3 + (u16be(packet, at + 1) and 0x0fff) - 4)
        var p = at + 12 + (u16be(packet, at + 10) and 0x0fff)
        val out = ArrayList<Entry>()
        while (p + 5 <= end) {
            out += Entry(u16be(packet, p + 1) and 0x1fff, u8(packet, p))
            p += 5 + (u16be(packet, p + 3) and 0x0fff)
        }
        return out
    }
}
