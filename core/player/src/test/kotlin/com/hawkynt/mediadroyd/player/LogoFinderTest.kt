package com.hawkynt.mediadroyd.player

import org.junit.Assert.assertArrayEquals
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

    /** A see-through plate of [colour] ([alpha] of it) in the corner over [scene]'s picture with its texture. */
    private fun plated(
        seed: Int,
        logo: Boolean = true,
        colour: IntArray = intArrayOf(255, 255, 255),
        alpha: Float = 0.5f,
    ): PrepareFrame {
        val f = scene(seed, logo = false, texture = true)
        if (!logo) return f
        val rgba = f.rgba.copyOf()
        for (y in 8..32) for (x in 8..46) for (k in 0 until 3) {
            val i = (y * w + x) * 4 + k
            rgba[i] = ((rgba[i].toInt() and 255) * (1 - alpha) + colour[k] * alpha + 0.5f).toInt().toByte()
        }
        return PrepareFrame(f.timeUs, w, h, rgba)
    }

    /** The mean difference between [a] and [b] over the plate, edges included. */
    private fun plateError(a: PrepareFrame, b: PrepareFrame): Double {
        var sum = 0.0
        var n = 0
        for (y in 8..32) for (x in 8..46) for (k in 0 until 3) {
            val i = (y * w + x) * 4 + k
            sum += abs((a.rgba[i].toInt() and 255) - (b.rgba[i].toInt() and 255))
            n++
        }
        return sum / n
    }

    @Test
    fun `under a see-through plate the picture is recovered, its fine pattern and the plate's edges too`() {
        val map = LogoFinder.find(List(300) { plated(it) })!!
        val clean = plated(301, logo = false)
        val painted = LogoMap(map.width, map.height, map.mask).fill(plated(301))
        // Painting over loses the pattern (about 12 steps off); subtracting the plate gives it back.
        assertTrue("painted ${plateError(painted, clean)}", plateError(painted, clean) > 8)
        assertTrue("recovered ${plateError(map.fill(plated(301)), clean)}", plateError(map.fill(plated(301)), clean) <= 2.5)
    }

    @Test
    fun `a coloured see-through logo is measured in each colour and subtracted`() {
        val red = intArrayOf(230, 20, 20)
        val map = LogoFinder.find(List(300) { plated(it, colour = red, alpha = 0.4f) })!!
        val p = (20 * w + 25) * 3
        for (k in 0 until 3) assertEquals(0.6f, map.through[p + k], 0.08f)
        assertEquals(0.4f * 230, map.added[p], 12f)
        val clean = plated(301, logo = false)
        val recovered = map.fill(plated(301, colour = red, alpha = 0.4f))
        assertTrue("recovered ${plateError(recovered, clean)}", plateError(recovered, clean) <= 2.5)
    }

    @Test
    fun `a logo a little stronger than measured leaves no ghost, the picture round it carries over`() {
        val map = LogoFinder.find(List(300) { plated(it) })!!
        val clean = plated(301, logo = false)
        // Ten per cent stronger than learned: subtracting alone leaves the plate's shape a dozen steps off, a step
        // all along its edge; blended into the picture round it, the step is gone and the level close.
        val filled = map.fill(plated(301, alpha = 0.55f))
        assertTrue("off ${plateError(filled, clean)}", plateError(filled, clean) <= 8.0)
        var step = 0.0
        var n = 0
        for (x in 12..42) for ((inside, outside) in listOf(8 to 7, 32 to 33)) for (k in 0 until 3) {
            fun d(f: PrepareFrame) = (f.rgba[(inside * w + x) * 4 + k].toInt() and 255) -
                (f.rgba[(outside * w + x) * 4 + k].toInt() and 255)
            step += abs(d(filled) - d(clean))
            n++
        }
        assertTrue("step ${step / n}", step / n <= 3.0)
    }

    @Test
    fun `a quick fill on a map just learned is far from the full one, settled first it is not`() {
        val frame = plated(301, alpha = 0.55f)
        val full = LogoFinder.find(List(300) { plated(it) })!!.fill(frame)
        fun off(a: PrepareFrame): Int {
            var worst = 0
            for (i in a.rgba.indices) {
                worst = maxOf(worst, abs((a.rgba[i].toInt() and 255) - (full.rgba[i].toInt() and 255)))
            }
            return worst
        }
        val fresh = LogoFinder.find(List(300) { plated(it) })!!.fill(frame, quick = true)
        val settled = LogoFinder.find(List(300) { plated(it) })!!.also { it.fill(frame) }.fill(frame, quick = true)
        assertTrue("fresh ${off(fresh)}, settled ${off(settled)}", off(settled) <= 3 && off(fresh) > off(settled))
    }

    @Test
    fun `shared out over threads, the logo is taken out to the very same pixels as by one`() {
        val frames = List(300) { plated(it) }
        val alone = LogoFinder.find(frames)!!
        val shared = LogoFinder.find(frames)!!
        val split = Spread { count, work ->
            // In uneven pieces, the last first: any order, any cut.
            val cuts = listOf(0, count / 7, count / 3, count / 2 + 1, count).distinct()
            for (i in cuts.size - 2 downTo 0) work(cuts[i], cuts[i + 1])
        }
        for (seed in 400 until 403) {
            val a = alone.fill(plated(seed, alpha = 0.55f), quick = seed > 400)
            val b = shared.fill(plated(seed, alpha = 0.55f), quick = seed > 400, spread = split)
            assertArrayEquals(a.rgba, b.rgba)
        }
    }

    @Test
    fun `the median of nine without sorting them is the sorted fifth`() {
        val random = Random(7)
        repeat(20_000) {
            val v = IntArray(9) { random.nextInt(256) }
            val sorted = v.sorted()
            assertEquals(sorted[4], LogoMap.medianOf9(v.copyOf()))
        }
    }

    @Test
    fun `quick, frame after frame, the blend catches up with the full one within a second of frames`() {
        val map = LogoFinder.find(List(300) { plated(it) })!!
        val full = map.fill(plated(301, alpha = 0.55f))
        var quick = full
        repeat(25) { quick = map.fill(plated(301, alpha = 0.55f), quick = true) }
        var worst = 0
        for (i in full.rgba.indices) worst = maxOf(worst, abs((full.rgba[i].toInt() and 255) - (quick.rgba[i].toInt() and 255)))
        assertTrue("worst $worst", worst <= 3)
    }

    @Test
    fun `a small mark out on its own is no logo, even where it never moves`() {
        val frames = List(60) { i ->
            val f = scene(i)
            val rgba = f.rgba.copyOf()
            for (y in 55..62) for (x in 24..31) for (k in 0 until 3) rgba[(y * w + x) * 4 + k] = -1
            PrepareFrame(f.timeUs, w, h, rgba)
        }
        val map = LogoFinder.find(frames)!!
        assertTrue(map.mask[9 * w + 15])
        for (y in 50..67) for (x in 20..36) assertTrue("($x, $y)", !map.mask[y * w + x])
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
    fun `a logo that moves to the other corner halfway through is found where it is in each part`() {
        val frames = List(120) { scene(it, dx = if (it < 60) 0 else 130) }
        val track = LogoFinder.track(frames)
        val early = track.at(10 * 1_000_000L)!!
        val late = track.at(110 * 1_000_000L)!!
        assertTrue(early.mask[9 * w + 15])
        assertTrue(!early.mask[9 * w + 145])
        assertTrue(late.mask[9 * w + 145])
        assertTrue(!late.mask[9 * w + 15])
    }

    @Test
    fun `a film without a logo has no track`() {
        val track = LogoFinder.track(List(120) { scene(it, logo = false) })
        assertNull(track.at(10 * 1_000_000L))
        assertNull(track.at(110 * 1_000_000L))
    }
}
