package com.hawkynt.mediadroyd.player

import com.hawkynt.mediadroyd.player.PlaybackMath.JudderDirection
import org.junit.Assert.assertEquals
import org.junit.Test

class EvenPlaybackTest {
    private fun plan(
        frameRate: Float,
        speed: Float,
        modes: List<Float>,
        current: Float,
        switch: Boolean = true,
        maxChange: Float = 0.05f,
        transportLimitHz: Float? = null,
    ) = PlaybackMath.evenPlayback(
        frameRate, speed, modes, current, switch, maxChange, JudderDirection.NEAREST, transportLimitHz,
    )

    @Test
    fun `a film whose frame rate is not known is shown frame by frame for its own time, never left to judder`() {
        assertEquals(PlaybackMath.EvenPlan(60f, 1f, even = false), plan(0f, 1.5f, listOf(60f), current = 60f))
    }

    @Test
    fun `a rate a hair off its lock is nudged that hair, so not even one refresh slips in minutes`() {
        val plan = plan(30f * 0.99995f, 1f, listOf(60f), current = 60f)
        assertEquals(60f, plan.refreshHz)
        assertEquals(1f / 0.99995f, plan.speedFactor, 1e-6f)
    }

    @Test
    fun `a mode that is a whole multiple of the film's rate is chosen, the speed untouched`() {
        assertEquals(PlaybackMath.EvenPlan(50f, 1f), plan(25f, 1f, listOf(60f, 50f, 120f), current = 60f))
    }

    @Test
    fun `the chosen speed counts, 24 fps at 1,25x is 30 a second, even on 60 Hz`() {
        assertEquals(PlaybackMath.EvenPlan(60f, 1f), plan(24f, 1.25f, listOf(48f, 60f, 120f), current = 48f))
    }

    @Test
    fun `without a whole multiple, the mode needing the smallest change within the limit`() {
        // 25 fps: 24 on 120 Hz is 4 % slower, 30 or 20 on 60 Hz is 20 % away.
        assertEquals(PlaybackMath.EvenPlan(120f, 0.96f), plan(25f, 1f, listOf(60f, 120f), current = 60f))
    }

    @Test
    fun `where the screen may not switch, only the speed changes`() {
        val plan = plan(23.976f, 1f, listOf(60f, 120f), current = 120f, switch = false)
        assertEquals(120f, plan.refreshHz)
        assertEquals(24f / 23.976f, plan.speedFactor, 1e-4f)
    }

    @Test
    fun `nothing within reach leaves the screen as it is and the speed alone`() {
        assertEquals(PlaybackMath.EvenPlan(60f, 1f, even = false), plan(37.5f, 1f, listOf(60f), current = 60f))
    }

    @Test
    fun `between two equally good modes the current one stays`() {
        assertEquals(PlaybackMath.EvenPlan(120f, 1f), plan(30f, 1f, listOf(60f, 120f), current = 120f))
    }

    @Test
    fun `23,976 fps at 1,75x on a 60 Hz-only screen cannot play evenly within 5 percent`() {
        val plan = plan(23.976f, 1.75f, listOf(60f), current = 60f)
        assertEquals(false, plan.even)
        assertEquals(1f, plan.speedFactor)
    }

    @Test
    fun `a 60 Hz virtual screen carried by a 29,97 fps stream cannot lock to 60`() {
        val transportHz = 30_000f / 1001
        val plan = plan(60f, 1f, listOf(60f), current = 60f, transportLimitHz = transportHz)
        assertEquals(PlaybackMath.EvenPlan(transportHz, 1f, even = false), plan)
    }

    @Test
    fun `the stream cadence can lock without speeding up a near 30 fps picture to 30`() {
        val transportHz = 30_000f / 1001
        val plan = plan(24_000f / 1001, 1.25f, listOf(60f), current = 60f, transportLimitHz = transportHz)
        assertEquals(PlaybackMath.EvenPlan(transportHz, 1f), plan)
    }

    @Test
    fun `a 29,97 fps stream keeps the chosen 1,75x speed when it cannot lock within the limit`() {
        val transportHz = 30_000f / 1001
        val plan = plan(24f, 1.75f, listOf(60f), current = 60f, maxChange = 0.25f, transportLimitHz = transportHz)
        assertEquals(PlaybackMath.EvenPlan(transportHz, 1f, even = false), plan)
    }

    // An imperceptible speed nudge (≤ 1 %) that locks the film exactly to the screen is applied by itself, even with
    // the household's judder limit off (maxChange 0): 29.97 or 59.94 on a 60 Hz-only screen no longer drift (n:m).

    @Test
    fun `29,97 fps on a 60 Hz-only screen locks to 30 by itself, the judder limit off`() {
        val plan = plan(29.97f, 1f, listOf(60f), current = 60f, switch = false, maxChange = 0f)
        assertEquals(60f, plan.refreshHz)
        assertEquals(30f / 29.97f, plan.speedFactor, 1e-5f)
        assertEquals(true, plan.even)
    }

    @Test
    fun `59,94 fps on a 60 Hz-only screen locks to 60 by itself`() {
        val plan = plan(59.94f, 1f, listOf(60f), current = 60f, switch = false, maxChange = 0f)
        assertEquals(60f / 59.94f, plan.speedFactor, 1e-5f)
        assertEquals(true, plan.even)
    }

    @Test
    fun `23,976 fps on a 120 Hz screen locks to 24 by itself, the judder limit off`() {
        val plan = plan(23.976f, 1f, listOf(120f), current = 120f, switch = false, maxChange = 0f)
        assertEquals(24f / 23.976f, plan.speedFactor, 1e-5f)
        assertEquals(true, plan.even)
    }

    @Test
    fun `an exact mode is preferred over nudging the speed on the current one`() {
        // 29.97 locks exactly on 59.94 with no speed change, rather than 1,001x on 60.
        assertEquals(PlaybackMath.EvenPlan(59.94f, 1f), plan(29.97f, 1f, listOf(60f, 59.94f), current = 60f))
    }

    @Test
    fun `23,976 on a 60 Hz-only screen is too far for the free lock, so it is left uneven`() {
        val plan = plan(23.976f, 1f, listOf(60f), current = 60f, switch = false, maxChange = 0f)
        assertEquals(false, plan.even)
        assertEquals(1f, plan.speedFactor)
    }

    @Test
    fun `a plan that reaches an even rate says so`() {
        assertEquals(true, plan(25f, 1f, listOf(60f, 120f), current = 60f).even)
        assertEquals(true, plan(29.97f, 1f, listOf(60f), current = 60f).even)
    }

    private val still = PictureAdjustment()

    @Test
    fun `out of reach, every frame stays on screen for its own time`() {
        val uneven = PlaybackMath.EvenPlan(60f, 1f, even = false)
        assertEquals(PictureAdjustment.Interpolation.EVEN, PlaybackMath.smoothedWhenUneven(still, uneven).interpolation)
    }

    @Test
    fun `an even plan or the video's own smooth motion leave the picture as it is`() {
        val uneven = PlaybackMath.EvenPlan(60f, 1f, even = false)
        assertEquals(still, PlaybackMath.smoothedWhenUneven(still, PlaybackMath.EvenPlan(60f, 1f)))
        val own = still.copy(interpolation = PictureAdjustment.Interpolation.MOTION)
        assertEquals(own, PlaybackMath.smoothedWhenUneven(own, uneven))
    }
}

class StandardFrameRateTest {
    @Test
    fun `a rate within a hair of a broadcast rate is that rate exactly`() {
        assertEquals(30000f / 1001f, PlaybackMath.standardFrameRate(29.97003f), 0f)
        assertEquals(24000f / 1001f, PlaybackMath.standardFrameRate(23.98f), 0f)
        assertEquals(25f, PlaybackMath.standardFrameRate(24.99f), 0f)
        assertEquals(60000f / 1001f, PlaybackMath.standardFrameRate(59.94006f), 0f)
        assertEquals(30f, PlaybackMath.standardFrameRate(30.01f), 0f)
    }

    @Test
    fun `a rate near none of them is kept as it is`() {
        assertEquals(15f, PlaybackMath.standardFrameRate(15f), 0f)
        assertEquals(27.5f, PlaybackMath.standardFrameRate(27.5f), 0f)
        assertEquals(0f, PlaybackMath.standardFrameRate(0f), 0f)
    }
}
