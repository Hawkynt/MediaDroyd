package com.hawkynt.mediadroyd.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToLong

class FilmRateTest {
    private val w = 32
    private val h = 24

    /** Picture [n]: a grey of its own, so each differs from the next. */
    private fun picture(n: Int, t: Long): PrepareFrame {
        val v = (n * 37 % 200 + 20).toByte()
        val rgba = ByteArray(w * h * 4) { if (it % 4 == 3) -1 else v }
        return PrepareFrame(t, w, h, rgba)
    }

    private fun run(frames: List<PrepareFrame>): List<PrepareFrame> {
        val rate = FilmRate()
        val out = mutableListOf<PrepareFrame>()
        frames.forEach { out += rate.add(it) }
        out += rate.finish()
        return out
    }

    private fun id(f: PrepareFrame) = f.rgba[0].toInt() and 255

    @Test
    fun `at 25 fps one picture shown twice in each 25 is dropped and the rest timed evenly at 24`() {
        // 24 pictures over 25 frames: picture 10 shown twice (frames 10 and 11), then on.
        val frames = (0 until 50).map { i ->
            val cycle = i / 25
            val k = i % 25
            val n = cycle * 24 + if (k <= 10) k else k - 1
            picture(n, i * 40_000L)
        }
        val out = run(frames)
        assertEquals(48, out.size)
        // Every picture once, in order.
        assertEquals((0 until 48).map { id(picture(it, 0)) }, out.map { id(it) })
        // Evenly 1/24 s apart, the film's length kept.
        out.forEachIndexed { i, f -> assertEquals((i * 1_000_000.0 / 24).roundToLong(), f.timeUs) }
    }

    @Test
    fun `where no picture is shown twice the frame most like the one before goes`() {
        val frames = (0 until 25).map { i -> picture(if (i == 7) 6 else i, i * 40_000L) }
        val out = run(frames)
        assertEquals(24, out.size)
        assertEquals(1, out.count { id(it) == id(picture(6, 0)) })
    }

    @Test
    fun `at 29_97 fps one of every five goes, timed evenly at 23_976`() {
        val step = 1_000_000.0 * 1001 / 30000
        val frames = (0 until 20).map { i -> picture(i - i / 5 + if (i % 5 == 4) -1 else 0, (i * step).toLong()) }
        val out = run(frames)
        assertEquals(16, out.size)
        val gap = out[1].timeUs - out[0].timeUs
        assertTrue("gap $gap", gap in 41_700L..41_720L)
    }

    @Test
    fun `other rates pass as they are`() {
        val frames = (0 until 30).map { i -> picture(i, i * 41_708L) }
        assertEquals(frames.map { it.timeUs }, run(frames).map { it.timeUs })
    }

    @Test
    fun `a last part shorter than a cycle passes at its own times`() {
        val frames = (0 until 30).map { i -> picture(i, i * 40_000L) }
        val out = run(frames)
        assertEquals(29, out.size)
        assertEquals(frames.takeLast(5).map { it.timeUs }, out.takeLast(5).map { it.timeUs })
    }
}
