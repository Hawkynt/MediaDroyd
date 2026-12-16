package com.hawkynt.mediadroyd.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

class LiveLogosTest {
    private val w = 160
    private val h = 120
    private val part = 60_000_000L

    private fun inLogo(x: Int, y: Int) = (y in 8..10 && x in 8..21) || (x in 13..15 && y in 8..21)

    /** Scene [seed] at [timeUs]: flat areas and a bar of its own colours, the white logo over it where [logo]. */
    private fun scene(seed: Int, timeUs: Long, logo: Boolean = true): PrepareFrame {
        val r = Random(seed)
        val bg = IntArray(3) { 40 + r.nextInt(160) }
        val fg = IntArray(3) { 40 + r.nextInt(160) }
        val barX = r.nextInt(w)
        val rgba = ByteArray(w * h * 4)
        for (y in 0 until h) for (x in 0 until w) {
            val i = (y * w + x) * 4
            val c = if (abs(x - barX) < 12 || y > h / 2 + seed % 20) fg else bg
            for (k in 0 until 3) rgba[i + k] = (if (logo && inLogo(x, y)) 255 else c[k]).toByte()
            rgba[i + 3] = -1
        }
        return PrepareFrame(timeUs, w, h, rgba)
    }

    private fun worstAtLogo(a: PrepareFrame, b: PrepareFrame): Int {
        var worst = 0
        for (y in 0 until h) for (x in 0 until w) if (inLogo(x, y)) for (k in 0 until 3) {
            val i = (y * w + x) * 4 + k
            worst = maxOf(worst, abs((a.rgba[i].toInt() and 255) - (b.rgba[i].toInt() and 255)))
        }
        return worst
    }

    @Test
    fun `before its part is looked at a frame passes as it is`() {
        val logos = LiveLogos(part)
        val frame = scene(1, 1_000_000)
        assertSame(frame, logos.process(frame))
    }

    @Test
    fun `the part to look at next is the one playing, then the one after it`() {
        val logos = LiveLogos(part)
        assertEquals(0L, logos.wanted(5_000_000))
        logos.scouted(0L, List(30) { scene(it, it * 2_000_000L) })
        assertEquals(part, logos.wanted(5_000_000))
        logos.scouted(part, List(30) { scene(it, part + it * 2_000_000L) })
        assertNull(logos.wanted(5_000_000))
        assertEquals(2 * part, logos.wanted(part + 1_000_000))
    }

    @Test
    fun `once its part is looked at the logo is taken out of every frame played`() {
        val logos = LiveLogos(part)
        logos.scouted(0L, List(30) { scene(it, it * 2_000_000L) })
        for (i in 0 until 5) {
            val t = 40_000L * i
            val out = logos.process(scene(100 + i, t))
            assertTrue("frame $i worst ${worstAtLogo(out, scene(100 + i, t, logo = false))}",
                worstAtLogo(out, scene(100 + i, t, logo = false)) < 90)
        }
    }

    @Test
    fun `a part without a logo lets its frames pass`() {
        val logos = LiveLogos(part)
        logos.scouted(0L, List(30) { scene(it, it * 2_000_000L, logo = false) })
        val frame = scene(5, 1_000_000)
        assertSame(frame, logos.process(frame))
        assertNull(logos.wanted(1_000_000).takeIf { it == 0L })
    }

    @Test
    fun `frames played keep teaching the logo`() {
        val logos = LiveLogos(part, sampleEvery = 1, refreshEvery = 10)
        logos.scouted(0L, List(30) { scene(it, it * 2_000_000L) })
        repeat(40) { logos.process(scene(200 + it, 70_000L * it)) }
        assertEquals(70, logos.learned(0L))
    }
}
