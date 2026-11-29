package com.hawkynt.mediadroyd.player

import org.junit.Assert.assertEquals
import org.junit.Test

class MatroskaFrameRateTest {

    /** An EBML element: its ID bytes as written, an 8-byte size, the body. */
    private fun element(id: Long, body: ByteArray): ByteArray {
        val idBytes = generateSequence(id) { it shr 8 }.takeWhile { it != 0L }.map { it.toByte() }.toList().reversed()
        val size = ByteArray(8) { i -> (body.size.toLong() shr (8 * (7 - i))).toByte() }.also { it[0] = 0x01 }
        return idBytes.toByteArray() + size + body
    }

    private fun uint(id: Long, value: Long): ByteArray =
        element(id, ByteArray(8) { i -> (value shr (8 * (7 - i))).toByte() })

    private fun join(vararg parts: ByteArray) = parts.fold(ByteArray(0)) { a, b -> a + b }

    private val ebmlHeader = element(0x1A45DFA3, element(0x4282, "matroska".toByteArray()))

    private fun track(type: Long, defaultDuration: Long?) = element(
        0xAE,
        join(uint(0xD7, 1), uint(0x83, type), defaultDuration?.let { uint(0x23E383, it) } ?: ByteArray(0)),
    )

    private fun file(vararg segmentChildren: ByteArray) = ebmlHeader + element(0x18538067, join(*segmentChildren))

    private val info = element(0x1549A966, uint(0x2AD7B1, 1_000_000))
    private val cluster = element(0x1F43B675, uint(0xE7, 0))

    @Test
    fun `the video track's DefaultDuration gives the frame rate - Digimon's 33366700 ns is 29,97`() {
        val header = file(info, element(0x1654AE6B, join(track(2, 21_333_333), track(1, 33_366_700))), cluster)
        assertEquals(29.97003f, MatroskaFrameRate.of(header), 1e-4f)
    }

    @Test
    fun `no DefaultDuration on the video track, no frame rate`() {
        val header = file(element(0x1654AE6B, track(1, null)), cluster)
        assertEquals(0f, MatroskaFrameRate.of(header))
    }

    @Test
    fun `tracks only after the first cluster are past what the header shows`() {
        assertEquals(0f, MatroskaFrameRate.of(file(cluster, element(0x1654AE6B, track(1, 41_708_333)))))
    }

    @Test
    fun `a segment of unknown size is read on into its children`() {
        val tracks = element(0x1654AE6B, track(1, 41_708_333))
        val unknownSize = byteArrayOf(0x18, 0x53, 0x80.toByte(), 0x67, 0x01, -1, -1, -1, -1, -1, -1, -1)
        assertEquals(23.976f, MatroskaFrameRate.of(ebmlHeader + unknownSize + tracks + cluster), 1e-3f)
    }

    @Test
    fun `a header cut short or not Matroska at all gives no frame rate`() {
        val header = file(info, element(0x1654AE6B, track(1, 40_000_000)))
        assertEquals(25f, MatroskaFrameRate.of(header), 1e-4f)
        assertEquals(0f, MatroskaFrameRate.of(header.copyOf(header.size - 3)))
        assertEquals(0f, MatroskaFrameRate.of("RIFF....AVI ".toByteArray()))
        assertEquals(0f, MatroskaFrameRate.of(ByteArray(0)))
    }
}
