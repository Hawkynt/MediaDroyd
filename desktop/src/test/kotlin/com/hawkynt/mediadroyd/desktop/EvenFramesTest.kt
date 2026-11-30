package com.hawkynt.mediadroyd.desktop

import com.hawkynt.mediadroyd.player.PictureAdjustment
import com.hawkynt.mediadroyd.state.Settings
import org.junit.Assert.assertEquals
import org.junit.Test

class EvenFramesTest {

    private val hz60 = 1_000_000_000L / 60

    @Test
    fun `off, a film plays at its speed whatever the screen's refresh, each frame on screen for its own time`() {
        val even = EvenFrames(Settings())
        even.plan(24f, 1f, hz60)
        assertEquals(1f, even.speedFactor)
        assertEquals(PictureAdjustment.Interpolation.EVEN, even.shown(PictureAdjustment()).interpolation)
    }

    @Test
    fun `off, a film the screen shows evenly is left as it is`() {
        val even = EvenFrames(Settings())
        even.plan(30f, 1f, hz60)
        assertEquals(PictureAdjustment(), even.shown(PictureAdjustment()))
    }

    @Test
    fun `on, an NTSC video on a 60 Hz screen runs at 30 so every frame stays equally long`() {
        val even = EvenFrames(Settings(judderLimitPercent = 5))
        even.plan(29.97f, 1f, hz60)
        assertEquals(30f / 29.97f, even.speedFactor, 1e-4f)
    }

    @Test
    fun `on, with no even rate within reach every frame stays on screen for its own time instead`() {
        val even = EvenFrames(Settings(judderLimitPercent = 1))
        even.plan(25f, 1f, hz60)
        assertEquals(1f, even.speedFactor)
        assertEquals(PictureAdjustment.Interpolation.EVEN, even.shown(PictureAdjustment()).interpolation)
    }

    @Test
    fun `an NTSC video locks to the screen as it really runs, against the sound's clock as it really runs`() {
        // Measured (ClockDrift): the screen refreshes at 60.22 Hz, the sound's clock runs 0.03 % slow.
        val even = EvenFrames(Settings())
        even.plan(29.97003f, 1f, hz60, skew = 0.9997f, realHz = 60.22f)
        assertEquals(30.11f / (30000f / 1001f * 0.9997f), even.speedFactor, 2e-5f)
        assertEquals(PictureAdjustment(), even.shown(PictureAdjustment()))
    }

    @Test
    fun `matching on, the monitor kept at 60 Hz that really runs at 60,22 is locked to as it runs`() {
        val displays = object : DisplaySystem {
            override val unavailable: String? = null
            val now = DisplayMode(1920, 1080, 60f, "60.00")
            override fun outputs() = listOf(DisplayOutput("HDMI-1", 0, 0, now, listOf(now)))
            override fun switch(output: String, mode: DisplayMode) = false
        }
        val even = EvenFrames(Settings(matchRefreshRate = true), RefreshMatcher(displays))
        even.plan(30000f / 1001f, 1f, hz60, skew = 1f, realHz = 60.22f) { displays.outputs().single() }
        assertEquals(30.11f / (30000f / 1001f), even.speedFactor, 2e-5f)
    }
}
