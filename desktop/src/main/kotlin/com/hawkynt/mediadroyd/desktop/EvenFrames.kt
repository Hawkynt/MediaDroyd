package com.hawkynt.mediadroyd.desktop

import com.hawkynt.mediadroyd.player.PictureAdjustment
import com.hawkynt.mediadroyd.player.PlaybackMath
import com.hawkynt.mediadroyd.state.Settings

/**
 * Settings → Match the refresh rate and Even frames on this computer, as the phone plays them
 * (PlaybackMath.evenPlayback): with matching on, the monitor switched to a mode whose refresh is a whole multiple of
 * the film's rate at its speed ([matcher], RefreshMatcher), put back once matching is switched off; otherwise, or where
 * no mode fits, the film run a little faster or slower — within the household's limit, in its direction — so that at
 * the screen's refresh every frame stays on screen equally long; where no such rate is within reach, every frame on
 * screen for its own time all the same (PlaybackMath.smoothedWhenUneven).
 */
class EvenFrames(private val settings: Settings, private val matcher: RefreshMatcher? = null) {

    /** The factor on top of the chosen speed. */
    var speedFactor: Float = 1f
        private set

    private var even = true

    /**
     * Plans for a [frameRate] film at [speed] on a screen refreshing every [refreshNs] nanoseconds — the monitor the
     * window is on ([output], asked only where matching is on) switched where that fits. [skew] and [realHz] are the
     * media clock's pace and the screen's refresh as measured (ClockDrift): locked to the nominal refresh alone, a
     * rate still slips a refresh every few seconds where either runs a little off.
     */
    fun plan(
        frameRate: Float,
        speed: Float,
        refreshNs: Long,
        skew: Float = 1f,
        realHz: Float = 0f,
        output: () -> DisplayOutput? = { null },
    ) {
        val direction = runCatching { PlaybackMath.JudderDirection.valueOf(settings.judderDirection) }
            .getOrDefault(PlaybackMath.JudderDirection.NEAREST)
        val maxChange = settings.judderLimitPercent / 100f
        if (matcher != null && !settings.matchRefreshRate && matcher.switched) matcher.restore()
        val monitor = if (matcher != null && settings.matchRefreshRate) output() else null
        // The rate the frames really come at, against the wall clock.
        val rate = PlaybackMath.standardFrameRate(frameRate) * skew
        val plan = if (matcher != null && monitor != null) {
            // Against the monitor's modes as they say, the screen's own drift counted where it is this mode measured.
            val nominal = monitor.current.refreshHz
            val screen = if (realHz > 0f && kotlin.math.abs(realHz / nominal - 1f) < SAME_MODE) nominal / realHz else 1f
            matcher.match(monitor, rate * screen, speed, maxChange, direction)
        } else {
            val hz = realHz.takeIf { it > 0f } ?: if (refreshNs > 0) 1e9f / refreshNs else 0f
            PlaybackMath.evenPlayback(
                rate, speed, listOf(hz), hz, canSwitch = false, maxChange = maxChange, direction = direction,
            )
        }
        speedFactor = plan.speedFactor
        even = plan.even
    }

    /** [picture] as shown under the plan: every frame on screen for its own time where no even rate is reached. */
    fun shown(picture: PictureAdjustment): PictureAdjustment =
        PlaybackMath.smoothedWhenUneven(picture, PlaybackMath.EvenPlan(0f, speedFactor, even))

    private companion object {
        /** A measured refresh this near a mode's is that mode measured (a mode's own drift is a fraction of 1 %). */
        const val SAME_MODE = 0.01f
    }
}
