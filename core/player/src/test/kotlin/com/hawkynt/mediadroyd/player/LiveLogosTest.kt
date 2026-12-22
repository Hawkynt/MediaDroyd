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

    private fun crop(frame: PrepareFrame, r: PictureCrop): PrepareFrame {
        val out = ByteArray(r.width * r.height * 4)
        for (y in 0 until r.height) {
            System.arraycopy(frame.rgba, ((r.top + y) * w + r.left) * 4, out, y * r.width * 4, r.width * 4)
        }
        return PrepareFrame(frame.timeUs, r.width, r.height, out)
    }

    private fun scouted(logos: LiveLogos, from: Long = 0L, logo: Boolean = true) =
        logos.scouted(from, List(30) { scene(it, from + it * 2_000_000L, logo) }, w, h)

    @Test
    fun `a part's frames are spread over it, the last part's only up to the film's end`() {
        val logos = LiveLogos(part)
        val whole = logos.sampleTimes(part, durationUs = 0)
        assertEquals(LogoFinder.WINDOW, whole.size)
        assertTrue(whole.all { it in part until 2 * part })
        val last = logos.sampleTimes(part, durationUs = part + 20_000_000)
        assertEquals(LogoFinder.WINDOW, last.size)
        assertTrue("$last", last.all { it in part until part + 20_000_000 })
        assertEquals(LogoFinder.WINDOW, last.distinct().size)
        val teaching = logos.sampleTimes(part, durationUs = 0, count = LiveLogos.CORNERS)
        assertEquals(LiveLogos.CORNERS, teaching.distinct().size)
        assertTrue(teaching.all { it in part until 2 * part })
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
        scouted(logos)
        assertEquals(part, logos.wanted(5_000_000))
        scouted(logos, part)
        assertNull(logos.wanted(5_000_000))
        assertEquals(2 * part, logos.wanted(part + 1_000_000))
    }

    @Test
    fun `until it is learned from the frames played the logo's box is painted over from round it`() {
        val logos = LiveLogos(part)
        scouted(logos)
        assertEquals(0, logos.learned(0L))
        val out = logos.process(scene(100, 40_000))
        var white = 0
        for (y in 0 until h) for (x in 0 until w) if (inLogo(x, y) && (out.rgba[(y * w + x) * 4].toInt() and 255) == 255) white++
        assertEquals("no white of the logo left", 0, white)
    }

    @Test
    fun `learned from the frames played, the logo is taken out of every frame`() {
        val logos = LiveLogos(part, sampleEvery = 1, refreshEvery = 10)
        scouted(logos)
        repeat(40) { logos.process(scene(400 + it, 70_000L * it)) }
        assertEquals(40, logos.learned(0L))
        val out = logos.process(scene(500, 3_000_000))
        val worst = worstAtLogo(out, scene(500, 3_000_000, logo = false))
        assertTrue("worst $worst", worst < 90)
    }

    @Test
    fun `taught the logo's corner of the frames looked at, it is taken out at once`() {
        val logos = LiveLogos(part)
        scouted(logos)
        val r = logos.regionAt(0, w, h)!!
        logos.taught(0L, List(30) { crop(scene(it, it * 2_000_000L), r) })
        assertEquals(30, logos.learned(0L))
        val out = logos.process(scene(500, 3_000_000))
        val worst = worstAtLogo(out, scene(500, 3_000_000, logo = false))
        assertTrue("worst $worst", worst < 90)
    }

    @Test
    fun `the same logo in the next part goes on from what the one before learned`() {
        val logos = LiveLogos(part)
        scouted(logos)
        logos.taught(0L, List(30) { crop(scene(it, it * 2_000_000L), logos.regionAt(0, w, h)!!) })
        scouted(logos, part)
        assertEquals(logos.regionAt(0, w, h), logos.regionAt(part, w, h))
        assertEquals(30, logos.learned(part))
    }

    @Test
    fun `a part without a logo lets its frames pass`() {
        val logos = LiveLogos(part)
        scouted(logos, logo = false)
        val frame = scene(5, 1_000_000)
        assertSame(frame, logos.process(frame))
        assertNull(logos.regionAt(1_000_000, w, h))
    }

    @Test
    fun `the region to read back is the logo's corner, a margin round it, known once its part is looked at`() {
        val logos = LiveLogos(part)
        assertNull(logos.regionAt(1_000_000, w, h))
        scouted(logos)
        val r = logos.regionAt(1_000_000, w, h)!!
        assertTrue("$r", r.left <= 8 - LiveLogos.MARGIN / 2 && r.top <= 8 - LiveLogos.MARGIN / 2)
        assertTrue("$r", r.left + r.width >= 22 && r.top + r.height >= 22)
        assertTrue("$r", r.width < w / 3 && r.height < h / 3)
        assertNull("another size: none", logos.regionAt(1_000_000, w * 2, h * 2))
    }

    /** [frame] at twice its size, each pixel four. */
    private fun doubled(frame: PrepareFrame): PrepareFrame {
        val out = ByteArray(w * h * 16)
        for (y in 0 until h * 2) for (x in 0 until w * 2) {
            System.arraycopy(frame.rgba, ((y / 2) * w + x / 2) * 4, out, (y * w * 2 + x) * 4, 4)
        }
        return PrepareFrame(frame.timeUs, w * 2, h * 2, out)
    }

    @Test
    fun `found in small copies of the frames, the logo's box is where it is in the pictures played`() {
        val logos = LiveLogos(part)
        logos.scouted(0L, List(30) { LiveLogos.shrunk(doubled(scene(it, it * 2_000_000L)), w) }, w * 2, h * 2)
        val r = logos.regionAt(1_000_000, w * 2, h * 2)!!
        assertTrue("$r", r.left <= 16 && r.top <= 16 && r.left + r.width >= 44 && r.top + r.height >= 44)
        assertTrue("$r", r.width < w * 2 / 3 && r.height < h * 2 / 3)
    }

    @Test
    fun `a frame larger than finding needs is shrunk to it, its shape kept`() {
        val big = PrepareFrame(0, 1920, 1080, ByteArray(1920 * 1080 * 4))
        val small = LiveLogos.shrunk(big, LiveLogos.FIND_WIDTH)
        assertTrue(small.width <= LiveLogos.FIND_WIDTH)
        assertEquals(1920.0 / 1080, small.width.toDouble() / small.height, 0.02)
        val sd = scene(1, 0)
        assertSame(sd, LiveLogos.shrunk(sd, LiveLogos.FIND_WIDTH))
    }

    @Test
    fun `the region alone, read back and handed in, comes out with its logo taken out, nothing outside it changed`() {
        val logos = LiveLogos(part, sampleEvery = 1, refreshEvery = 10)
        scouted(logos)
        repeat(40) { logos.process(scene(400 + it, 70_000L * it)) }
        val r = logos.regionAt(40_000, w, h)!!
        var out = crop(scene(300, 40_000), r)
        repeat(4) { out = logos.processRegion(crop(scene(300, 40_000), r)) }
        val clean = crop(scene(300, 40_000, logo = false), r)
        var worst = 0
        for (i in out.rgba.indices) worst = maxOf(worst, abs((out.rgba[i].toInt() and 255) - (clean.rgba[i].toInt() and 255)))
        assertTrue("worst $worst", worst < 90)
        val full = logos.process(scene(300, 40_000))
        val original = scene(300, 40_000)
        var unchangedFar = true
        for (y in 0 until h) for (x in 0 until w) {
            if (x in r.left until r.left + r.width && y in r.top until r.top + r.height) continue
            for (k in 0 until 4) if (full.rgba[(y * w + x) * 4 + k] != original.rgba[(y * w + x) * 4 + k]) unchangedFar = false
        }
        assertTrue("outside the region nothing changes", unchangedFar)
    }
}
