package com.hawkynt.mediadroyd.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

class LogoFinderTest {
    private val w = 160
    private val h = 120

    /** The logo: a white "T" in the top-left corner, 3 pixels thick, 14 × 14, at (8, 8). */
    private fun inLogo(x: Int, y: Int): Boolean =
        (y in 8..10 && x in 8..21) || (x in 13..15 && y in 8..21)

    /** A scene: flat areas of [seed]'s colours with a moving bar, the logo over it where [logo]. */
    private fun scene(seed: Int, logo: Boolean = true, alpha: Float = 1f): PrepareFrame {
        val r = Random(seed)
        val bg = IntArray(3) { 40 + r.nextInt(160) }
        val fg = IntArray(3) { 40 + r.nextInt(160) }
        val barX = r.nextInt(w)
        val rgba = ByteArray(w * h * 4)
        for (y in 0 until h) for (x in 0 until w) {
            val i = (y * w + x) * 4
            val c = if (abs(x - barX) < 12 || y > h / 2 + seed % 20) fg else bg
            for (k in 0 until 3) {
                var v = c[k].toFloat()
                if (logo && inLogo(x, y)) v = v * (1 - alpha) + 255 * alpha
                rgba[i + k] = v.toInt().toByte()
            }
            rgba[i + 3] = -1
        }
        return PrepareFrame(seed * 40_000L, w, h, rgba)
    }

    @Test
    fun `a logo in a corner over changing scenes is found to the pixel`() {
        val map = LogoFinder.find(List(60) { scene(it) })
        assertNotNull(map)
        map!!
        var covered = 0
        var logo = 0
        for (y in 0 until h) for (x in 0 until w) if (inLogo(x, y)) {
            logo++
            if (map.mask[y * w + x]) covered++
        }
        assertEquals(logo, covered)
        // Grown by a margin, nothing more: no pixel far from the logo is marked.
        for (y in 0 until h) for (x in 0 until w) if (map.mask[y * w + x]) {
            assertTrue("($x, $y) marked", x in 4..26 && y in 4..26)
        }
    }

    @Test
    fun `a half-transparent logo is found too`() {
        val map = LogoFinder.find(List(60) { scene(it, alpha = 0.5f) })
        assertNotNull(map)
        assertTrue(map!!.mask[9 * w + 15])
    }

    @Test
    fun `a film without a logo has none`() {
        assertNull(LogoFinder.find(List(60) { scene(it, logo = false) }))
    }

    @Test
    fun `a still picture is not a logo, nothing under it changed`() {
        assertNull(LogoFinder.find(List(60) { scene(7) }))
    }

    @Test
    fun `the filled logo takes the colour around it`() {
        val map = LogoFinder.find(List(60) { scene(it) })!!
        val clean = scene(5, logo = false)
        val filled = map.fill(scene(5))
        var worst = 0
        for (y in 0 until h) for (x in 0 until w) if (inLogo(x, y)) {
            for (k in 0 until 3) {
                val i = (y * w + x) * 4 + k
                worst = maxOf(worst, abs((filled.rgba[i].toInt() and 255) - (clean.rgba[i].toInt() and 255)))
            }
        }
        // Flat background at the logo, but the moving bar may reach it: off by a little at most where it does.
        assertTrue("worst $worst", worst < 90)
        val far = (60 * w + 100) * 4
        assertEquals(clean.rgba[far], filled.rgba[far])
    }

    @Test
    fun `a logo over a flat area is filled with that area's colour exactly`() {
        val map = LogoFinder.find(List(60) { scene(it) })!!
        val rgba = ByteArray(w * h * 4)
        for (p in 0 until w * h) {
            val logo = inLogo(p % w, p / w)
            rgba[p * 4] = (if (logo) 255 else 90).toByte()
            rgba[p * 4 + 1] = (if (logo) 255 else 140).toByte()
            rgba[p * 4 + 2] = (if (logo) 255 else 60).toByte()
            rgba[p * 4 + 3] = -1
        }
        val filled = map.fill(PrepareFrame(0, w, h, rgba))
        for (p in 0 until w * h) {
            assertEquals(90, filled.rgba[p * 4].toInt() and 255)
            assertEquals(140, filled.rgba[p * 4 + 1].toInt() and 255)
            assertEquals(60, filled.rgba[p * 4 + 2].toInt() and 255)
        }
    }
}
