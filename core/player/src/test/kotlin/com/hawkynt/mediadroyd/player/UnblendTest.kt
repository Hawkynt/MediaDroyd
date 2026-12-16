package com.hawkynt.mediadroyd.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class UnblendTest {
    private val w = 64
    private val h = 48

    /** A drawing: a bright square at [x] on a dark ground. */
    private fun drawing(x: Int, t: Long): PrepareFrame {
        val rgba = ByteArray(w * h * 4)
        for (y in 0 until h) for (px in 0 until w) {
            val v = if (px in x until x + 16 && y in 16 until 32) 220 else 30
            val i = (y * w + px) * 4
            rgba[i] = v.toByte(); rgba[i + 1] = v.toByte(); rgba[i + 2] = v.toByte(); rgba[i + 3] = -1
        }
        return PrepareFrame(t, w, h, rgba)
    }

    private fun mix(a: PrepareFrame, b: PrepareFrame, share: Float, t: Long): PrepareFrame =
        PrepareChain.blend(a, b, share).let { PrepareFrame(t, it.width, it.height, it.rgba) }

    private fun run(frames: List<PrepareFrame>): List<PrepareFrame> {
        val out = mutableListOf<PrepareFrame>()
        val u = Unblend()
        frames.forEach { out += u.add(it) }
        out += u.finish()
        return out
    }

    @Test
    fun `a frame mixed from its neighbours is replaced by the nearer one, at its own time`() {
        val a = drawing(4, 0)
        val a2 = drawing(4, 40_000)
        val b = drawing(40, 120_000)
        val b2 = drawing(40, 160_000)
        val ghost = mix(a2, b, 0.6f, 80_000)
        val out = run(listOf(a, a2, ghost, b, b2))
        assertEquals(5, out.size)
        assertEquals(80_000L, out[2].timeUs)
        // 60 % of the earlier drawing: that one.
        assertEquals(a2.rgba.toList(), out[2].rgba.toList())
        assertSame(b, out[3])
    }

    @Test
    fun `a mix leaning to the later drawing takes the later one`() {
        val a = drawing(4, 0)
        val b = drawing(40, 80_000)
        val ghost = mix(a, b, 0.3f, 40_000)
        val out = run(listOf(drawing(4, -40_000), a, ghost, b, drawing(40, 120_000)))
        assertEquals(b.rgba.toList(), out[2].rgba.toList())
    }

    @Test
    fun `a dissolve over many frames stays as it is`() {
        val a = drawing(4, 0)
        val b = drawing(40, 0)
        val frames = listOf(a) + (1..6).map { mix(b, a, it / 7f, it * 40_000L) } + listOf(drawing(40, 280_000))
        val out = run(frames)
        assertEquals(frames.size, out.size)
        for (i in frames.indices) assertEquals("frame $i", frames[i].rgba.toList(), out[i].rgba.toList())
    }

    @Test
    fun `clean motion and held drawings pass untouched`() {
        val frames = listOf(drawing(4, 0), drawing(4, 40_000), drawing(20, 80_000), drawing(20, 120_000), drawing(36, 160_000))
        val out = run(frames)
        assertEquals(frames.map { it.rgba.toList() }, out.map { it.rgba.toList() })
    }
}
