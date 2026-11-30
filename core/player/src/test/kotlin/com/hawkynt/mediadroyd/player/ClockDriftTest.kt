package com.hawkynt.mediadroyd.player

import org.junit.Assert.assertEquals
import org.junit.Test

class ClockDriftTest {
    private val second = 1_000_000_000L

    /** [drift] fed [seconds] of a screen refreshing at [realHz] (said to be [nominalHz]) and a media clock advancing
     * [skew] times as fast as the wall clock at [speed], sampled every [sampleMs]. */
    private fun feed(
        drift: ClockDrift,
        seconds: Double,
        realHz: Double,
        nominalHz: Float,
        skew: Double,
        speed: Float = 1f,
        sampleMs: Long = 500,
        fromNs: Long = 0,
        fromMs: Double = 0.0,
    ): Pair<Long, Double> {
        val end = fromNs + (seconds * second).toLong()
        var vsync = 0L
        while (true) {
            val t = fromNs + (vsync * second / realHz).toLong()
            if (t > end) break
            drift.frame(t, nominalHz)
            vsync++
        }
        var t = fromNs
        var media = fromMs
        while (t <= end) {
            drift.position(t, media.toLong(), speed, playing = true)
            t += sampleMs * 1_000_000
            media += sampleMs * skew * speed
        }
        return t to media
    }

    @Test
    fun `nothing measured yet, no correction`() {
        assertEquals(1f, ClockDrift().ratio, 0f)
    }

    @Test
    fun `a screen faster than it says and a slow media clock are both corrected for - the Tab S7 FE's case`() {
        val drift = ClockDrift()
        feed(drift, 20.0, realHz = 60.22, nominalHz = 60f, skew = 0.9988)
        // 29.97 fps × ratio is what the screen sees, so the lock aims at 60.22 / 2 against a clock 0.12 % slow.
        assertEquals(0.9988 * 60.0 / 60.22, drift.ratio.toDouble(), 2e-5)
    }

    @Test
    fun `the measurement does not count the speed it is played at`() {
        val drift = ClockDrift()
        feed(drift, 20.0, realHz = 60.0, nominalHz = 60f, skew = 1.0, speed = 1.5f)
        assertEquals(1.0, drift.ratio.toDouble(), 2e-5)
    }

    @Test
    fun `too short a window is no measurement`() {
        val drift = ClockDrift()
        feed(drift, 2.0, realHz = 60.22, nominalHz = 60f, skew = 0.99)
        assertEquals(1f, drift.ratio, 0f)
    }

    @Test
    fun `a seek starts the media clock's count afresh, the screen's goes on`() {
        val drift = ClockDrift()
        val (t, _) = feed(drift, 20.0, realHz = 60.0, nominalHz = 60f, skew = 0.95)
        // A jump of ten minutes, then a true clock: the jump is not taken for drift, the old count is gone.
        feed(drift, 20.0, realHz = 60.0, nominalHz = 60f, skew = 1.0, fromNs = t, fromMs = 600_000.0)
        assertEquals(1.0, drift.ratio.toDouble(), 2e-5)
    }

    @Test
    fun `another display mode measures the screen afresh`() {
        val drift = ClockDrift()
        val (t, media) = feed(drift, 20.0, realHz = 60.22, nominalHz = 60f, skew = 1.0)
        feed(drift, 3.0, realHz = 50.0, nominalHz = 50f, skew = 1.0, fromNs = t, fromMs = media)
        assertEquals(1f, drift.ratio, 0f)
    }

    @Test
    fun `a paused stretch is no media time`() {
        val drift = ClockDrift()
        feed(drift, 20.0, realHz = 60.0, nominalHz = 60f, skew = 1.0)
        drift.position(21 * second, 20_000, 1f, playing = false)
        drift.position(40 * second, 20_000, 1f, playing = false)
        assertEquals(1f, drift.ratio, 0f)
    }

    @Test
    fun `a hitch of the media clock as the sound starts is not taken for drift`() {
        val drift = ClockDrift()
        drift.position(0, 0, 1f, playing = true)
        // 150 ms lost in the first look: far less than a seek, far more than any drift.
        val (t, media) = 500_000_000L to 350.0
        feed(drift, 30.0, realHz = 60.0, nominalHz = 60f, skew = 1.0, fromNs = t, fromMs = media)
        assertEquals(1.0, drift.ratio.toDouble(), 2e-5)
    }

    @Test
    fun `the media clock's jitter as the app reads it averages out`() {
        val drift = ClockDrift()
        feed(drift, 30.0, realHz = 60.0, nominalHz = 60f, skew = 1.0, sampleMs = 1_000_000)
        val random = java.util.Random(7)
        var t = 0L
        while (t <= 30 * second) {
            // ±8 ms around the true position, as Media3's position read on the app's thread wanders (measured).
            drift.position(t, Math.round(t / 1e6 * 0.9997 + (random.nextDouble() * 16 - 8)), 1f, playing = true)
            t += (if (random.nextInt(12) == 0) 50 else 266) * 1_000_000L
        }
        assertEquals(0.9997, drift.ratio.toDouble(), 5e-5)
    }

    @Test
    fun `the screen's real refresh and the media clock's pace are read on their own, for a screen of no known mode`() {
        val drift = ClockDrift()
        assertEquals(0f, drift.realHz, 0f)
        assertEquals(1f, drift.skew, 0f)
        feed(drift, 20.0, realHz = 143.86, nominalHz = 144f, skew = 1.0004)
        assertEquals(143.86f, drift.realHz, 0.01f)
        assertEquals(1.0004f, drift.skew, 2e-5f)
    }
}
