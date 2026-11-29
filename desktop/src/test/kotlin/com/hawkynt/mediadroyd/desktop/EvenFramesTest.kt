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
}
