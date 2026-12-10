package com.hawkynt.mediadroyd.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import kotlin.math.abs

class PrepareColourTest {
    @Test
    fun `video range black, white and grey`() {
        val rgba = byteArrayOf(0, 0, 0, -1, -1, -1, -1, -1, 128.toByte(), 128.toByte(), 128.toByte(), -1, 0, 0, 0, -1)
        val yuv = PrepareColour.toI420(rgba, 2, 2, hd = true)
        assertEquals(16, yuv[0].toInt() and 0xFF)
        assertEquals(235, yuv[1].toInt() and 0xFF)
        // Grey everywhere has no colour.
        assertEquals(128, yuv[4].toInt() and 0xFF)
        assertEquals(128, yuv[5].toInt() and 0xFF)
    }

    @Test
    fun `colours survive the way there and back within a step or two, BT 601 and BT 709`() {
        for (hd in listOf(false, true)) {
            val w = 4
            val h = 4
            // Flat 2 × 2 blocks, so the halved colour loses nothing.
            val colours = listOf(intArrayOf(200, 30, 40), intArrayOf(20, 180, 60), intArrayOf(30, 50, 220), intArrayOf(90, 90, 90))
            val rgba = ByteArray(w * h * 4)
            for (y in 0 until h) for (x in 0 until w) {
                val c = colours[(y / 2) * 2 + x / 2]
                val o = (y * w + x) * 4
                rgba[o] = c[0].toByte()
                rgba[o + 1] = c[1].toByte()
                rgba[o + 2] = c[2].toByte()
                rgba[o + 3] = -1
            }
            val yuv = PrepareColour.toI420(rgba, w, h, hd)
            val back = PrepareColour.toRgba(
                w, h,
                ByteBuffer.wrap(yuv, 0, w * h).slice(), w,
                ByteBuffer.wrap(yuv, w * h, 4).slice(),
                ByteBuffer.wrap(yuv, w * h + 4, 4).slice(),
                2, 1, hd,
            )
            for (i in rgba.indices) {
                val diff = abs((rgba[i].toInt() and 0xFF) - (back[i].toInt() and 0xFF))
                assertTrue("hd=$hd byte $i off by $diff", diff <= 2)
            }
        }
    }

    @Test
    fun `interleaved colour planes are read with their pixel stride`() {
        // One grey 2 × 2 picture with its colour stored as U V pairs (NV12's way).
        val y = ByteBuffer.wrap(ByteArray(4) { 126 })
        val uv = ByteBuffer.wrap(byteArrayOf(128.toByte(), 128.toByte()))
        val rgba = PrepareColour.toRgba(2, 2, y, 2, uv, uv.duplicate().position(1).slice(), 2, 2, hd = false)
        assertEquals(128, rgba[0].toInt() and 0xFF)
        assertEquals(128, rgba[2].toInt() and 0xFF)
    }
}
