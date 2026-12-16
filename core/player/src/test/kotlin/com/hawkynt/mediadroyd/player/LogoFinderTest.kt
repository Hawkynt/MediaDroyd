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

    /**
     * A scene: flat areas of [seed]'s colours with a moving bar and, where [texture], a fine pattern of its own; the
     * logo over it where [logo], [dx] pixels to the right.
     */
    private fun scene(
        seed: Int,
        logo: Boolean = true,
        alpha: Float = 1f,
        texture: Boolean = false,
        dx: Int = 0,
    ): PrepareFrame {
        val r = Random(seed)
        val bg = IntArray(3) { 40 + r.nextInt(160) }
        val fg = IntArray(3) { 40 + r.nextInt(160) }
        val barX = r.nextInt(w)
        val rgba = ByteArray(w * h * 4)
        for (y in 0 until h) for (x in 0 until w) {
            val i = (y * w + x) * 4
            val c = if (abs(x - barX) < 12 || y > h / 2 + seed % 20) fg else bg
            // 8 × 8 blocks of +24 in a checkerboard that moves every frame: its edges never stay put.
            val grain = if (texture && ((x + seed * 3) / 8 + (y + seed * 5) / 8) % 2 == 0) 24 else 0
            for (k in 0 until 3) {
                var v = (c[k] + grain).coerceIn(0, 255).toFloat()
                if (logo && inLogo(x - dx, y)) v = v * (1 - alpha) + 255 * alpha
                rgba[i + k] = v.toInt().toByte()
            }
            rgba[i + 3] = -1
        }
        return PrepareFrame(seed * 1_000_000L, w, h, rgba)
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

    /** The mean difference at the logo's pixels between [a] and [b]. */
    private fun meanAtLogo(a: PrepareFrame, b: PrepareFrame): Double {
        var sum = 0.0
        var n = 0
        for (y in 0 until h) for (x in 0 until w) if (inLogo(x, y)) {
            for (k in 0 until 3) {
                val i = (y * w + x) * 4 + k
                sum += abs((a.rgba[i].toInt() and 255) - (b.rgba[i].toInt() and 255))
                n++
            }
        }
        return sum / n
    }

    /** The largest difference at the logo's pixels between [a] and [b]. */
    private fun worstAtLogo(a: PrepareFrame, b: PrepareFrame, dx: Int = 0): Int {
        var worst = 0
        for (y in 0 until h) for (x in 0 until w) if (inLogo(x - dx, y)) {
            for (k in 0 until 3) {
                val i = (y * w + x) * 4 + k
                worst = maxOf(worst, abs((a.rgba[i].toInt() and 255) - (b.rgba[i].toInt() and 255)))
            }
        }
        return worst
    }

    /** A half-transparent white plate in the corner over [scene]'s picture (with its texture). */
    private fun plated(seed: Int, logo: Boolean = true): PrepareFrame {
        val f = scene(seed, logo = false, texture = true)
        if (!logo) return f
        val rgba = f.rgba.copyOf()
        for (y in 8..32) for (x in 8..46) for (k in 0 until 3) {
            val i = (y * w + x) * 4 + k
            rgba[i] = (((rgba[i].toInt() and 255) + 255) / 2).toByte()
        }
        return PrepareFrame(f.timeUs, w, h, rgba)
    }

    @Test
    fun `under a half-transparent plate the picture is recovered, its fine pattern too`() {
        val map = LogoFinder.find(List(60) { plated(it) })!!
        val clean = plated(61, logo = false)
        val filled = map.fill(plated(61))
        val painted = LogoMap(map.width, map.height, map.mask).fill(plated(61))
        // Inside the plate, clear of its outline: painting over loses the pattern, recovering keeps it.
        fun mean(f: PrepareFrame): Double {
            var sum = 0.0
            var n = 0
            for (y in 14..26) for (x in 14..40) for (k in 0 until 3) {
                val i = (y * w + x) * 4 + k
                sum += abs((f.rgba[i].toInt() and 255) - (clean.rgba[i].toInt() and 255))
                n++
            }
            return sum / n
        }
        // Painted: about 12.5 steps off (the pattern's 24, half the time); recovered: about 3.7.
        assertTrue("recovered ${mean(filled)}", mean(filled) <= 4.5)
        assertTrue("painted ${mean(painted)}", mean(painted) >= 3 * mean(filled))
    }

    @Test
    fun `the logo's box beyond its letters is left as it was`() {
        val map = LogoFinder.find(List(60) { scene(it, texture = true) })!!
        val frame = scene(61, texture = true)
        val filled = map.fill(frame)
        // (20, 20): inside the T's box, outside its strokes.
        assertTrue(map.mask[20 * w + 20])
        val i = (20 * w + 20) * 4
        for (k in 0 until 3) assertEquals(frame.rgba[i + k], filled.rgba[i + k])
    }

    @Test
    fun `a logo that moves halfway through is found where it is in each part of the film`() {
        val frames = List(120) { scene(it, dx = if (it < 60) 0 else 90) }
        val track = LogoFinder.track(frames)
        val early = track.at(10 * 1_000_000L)!!
        val late = track.at(110 * 1_000_000L)!!
        assertTrue(early.mask[9 * w + 15])
        assertTrue(!early.mask[9 * w + 105])
        assertTrue(late.mask[9 * w + 105])
        assertTrue(!late.mask[9 * w + 15])
    }

    @Test
    fun `a film without a logo has no track`() {
        val track = LogoFinder.track(List(120) { scene(it, logo = false) })
        assertNull(track.at(10 * 1_000_000L))
        assertNull(track.at(110 * 1_000_000L))
    }
}
