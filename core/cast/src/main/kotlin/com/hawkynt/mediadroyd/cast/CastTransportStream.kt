package com.hawkynt.mediadroyd.cast

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/** H.264 and AAC-LC into independent MPEG-TS segments, using RootEncoder's PES and TS packet layout. */
class CastTransportStream(sampleRate: Int, private val channels: Int) {
    private val rateIndex = AAC_RATES.indexOf(sampleRate)
    private val counters = IntArray(0x2000)
    private val bytes = ByteArrayOutputStream()

    init {
        require(rateIndex >= 0 && channels in 1..6)
        tables()
    }

    /** Writes an Annex B access unit at [timeUs]. A key frame includes its parameter sets in [data]. */
    fun video(timeUs: Long, data: ByteArray, key: Boolean) {
        val ticks = (timeUs + CLOCK_LEAD_US) * 9 / 100
        packetize(VIDEO_PID, pes(0xe0, ticks, ACCESS_UNIT_DELIMITER + data), key, ticks - CLOCK_LEAD_US * 9 / 100)
    }

    /** Writes an AAC-LC access unit from the encoder, without ADTS headers. */
    fun audio(timeUs: Long, data: ByteArray) {
        val length = data.size + 7
        require(length < 1 shl 13)
        val header = byteArrayOf(
            0xff.toByte(), 0xf1.toByte(),
            ((1 shl 6) or (rateIndex shl 2) or (channels shr 2)).toByte(),
            (((channels and 3) shl 6) or (length shr 11)).toByte(),
            (length shr 3).toByte(), (((length and 7) shl 5) or 31).toByte(), 0xfc.toByte(),
        )
        packetize(AUDIO_PID, pes(0xc0, (timeUs + CLOCK_LEAD_US) * 9 / 100, header + data))
    }

    /** Finishes this segment and places the program tables at the start of the next. */
    fun segment(): ByteArray = bytes.toByteArray().also {
        bytes.reset()
        tables()
    }

    private fun tables() {
        table(0, 0x00, byteArrayOf(0, 1, 0xc1.toByte(), 0, 0, 0, 1, 0xf0.toByte(), 0))
        val program = ByteBuffer.allocate(19)
        program.putShort(1).put(0xc1.toByte()).put(0).put(0)
        program.putShort((0xe000 or VIDEO_PID).toShort()).putShort(0xf000.toShort())
        program.put(0x1b).putShort((0xe000 or VIDEO_PID).toShort()).putShort(0xf000.toShort())
        program.put(0x0f).putShort((0xe000 or AUDIO_PID).toShort()).putShort(0xf000.toShort())
        table(PMT_PID, 0x02, program.array().copyOf(program.position()))
    }

    private fun table(pid: Int, id: Int, entries: ByteArray) {
        val section = ByteBuffer.allocate(1 + 3 + entries.size + 4)
        section.put(0).put(id.toByte()).putShort((0xb000 or (entries.size + 4)).toShort()).put(entries)
        var crc = -1
        for (i in 1 until section.position()) {
            crc = crc xor ((section.get(i).toInt() and 0xff) shl 24)
            repeat(8) { crc = (crc shl 1) xor (if (crc < 0) 0x04c11db7 else 0) }
        }
        section.putInt(crc)
        packetize(pid, section.array())
    }

    private fun pes(streamId: Int, ticks: Long, payload: ByteArray): ByteArray {
        val buffer = ByteBuffer.allocate(14 + payload.size)
        buffer.putInt(0x00000100 or streamId)
        buffer.putShort((payload.size + 8).takeIf { it <= 0xffff && streamId != 0xe0 }?.toShort() ?: 0)
        buffer.put(0x80.toByte()).put(0x80.toByte()).put(5)
        buffer.put((0x21 or ((ticks shr 29).toInt() and 0x0e)).toByte())
        buffer.putShort((((ticks shr 14) and 0xfffe) or 1).toShort())
        buffer.putShort((((ticks shl 1) and 0xfffe) or 1).toShort())
        return buffer.put(payload).array()
    }

    private fun packetize(pid: Int, payload: ByteArray, key: Boolean = false, programClock: Long? = null) {
        var offset = 0
        while (offset < payload.size) {
            val first = offset == 0
            val pcr = programClock.takeIf { first }
            val randomAccess = first && key
            val adaptation = if (pcr != null) 8 else if (randomAccess) 2 else 0
            val dataLength = minOf(payload.size - offset, 184 - adaptation)
            val stuffing = 184 - dataLength
            val packet = ByteBuffer.allocate(188)
            packet.put(0x47).putShort((pid or if (first) 0x4000 else 0).toShort())
            packet.put(((if (stuffing > 0) 0x30 else 0x10) or (counters[pid]++ and 0xf)).toByte())
            if (stuffing > 0) {
                packet.put((stuffing - 1).toByte())
                if (stuffing > 1) {
                    packet.put(((if (randomAccess) 0x40 else 0) or (if (pcr != null) 0x10 else 0)).toByte())
                    if (pcr != null) {
                        packet.putInt((pcr shr 1).toInt())
                        packet.putShort((((pcr and 1) shl 15) or 0x7e00).toShort())
                    }
                    while (packet.position() < 4 + stuffing) packet.put(0xff.toByte())
                }
            }
            packet.put(payload, offset, dataLength)
            bytes.write(packet.array())
            offset += dataLength
        }
    }

    private companion object {
        const val PMT_PID = 0x1000
        const val VIDEO_PID = 0x100
        const val AUDIO_PID = 0x101
        const val CLOCK_LEAD_US = 500_000L
        val ACCESS_UNIT_DELIMITER = byteArrayOf(0, 0, 0, 1, 9, 0xf0.toByte())
        val AAC_RATES = listOf(96_000, 88_200, 64_000, 48_000, 44_100, 32_000, 24_000, 22_050, 16_000, 12_000,
            11_025, 8_000, 7_350)
    }
}
