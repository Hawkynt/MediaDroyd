package com.hawkynt.mediadroyd.cast

import org.junit.Assert.assertEquals
import org.junit.Test

class CastTransportStreamTest {
    @Test
    fun `a segment starts with PAT and PMT and keeps independent continuity for sound and picture`() {
        val muxer = CastTransportStream(48_000, 2)
        muxer.video(0, ByteArray(170), key = true)
        muxer.audio(0, ByteArray(40))
        muxer.video(16_667, ByteArray(170), key = false)
        muxer.audio(21_333, ByteArray(40))
        val packets = muxer.segment().asList().chunked(188)
        assertEquals(listOf(0, 0x1000, 0x100, 0x100, 0x101, 0x100, 0x100, 0x101), packets.map(::pid))
        assertEquals(listOf(0, 1, 2, 3), packets.filter { pid(it) == 0x100 }.map(::counter))
        assertEquals(listOf(0, 1), packets.filter { pid(it) == 0x101 }.map(::counter))
        assertEquals(setOf(0x47.toByte()), packets.map { it[0] }.toSet())
    }

    private fun pid(packet: List<Byte>) = ((packet[1].toInt() and 31) shl 8) or (packet[2].toInt() and 255)

    private fun counter(packet: List<Byte>) = packet[3].toInt() and 15
}
