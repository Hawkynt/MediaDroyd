package com.hawkynt.mediadroyd.player

/**
 * How far playback's two clocks are from what they say, measured while a video plays: the screen, which refreshes at
 * a rate a little off its nominal one (a "60 Hz" panel at 60.22), and the media clock frames are released by — the
 * sound's — which runs a little off the wall clock. Even a frame rate locked exactly to the nominal refresh then slips
 * a refresh every few seconds (a frame held three refreshes instead of two: judder). [ratio] is the factor a frame
 * rate is multiplied by to be compared with the nominal refresh as the screen really sees it (PlaybackMath.evenPlayback).
 *
 * The screen is measured from its vsync times ([frame]), the media clock from the position against the wall clock
 * ([position]), both over a window that grows as long as playback runs on — the longer, the closer.
 */
class ClockDrift(private val minWindowNs: Long = MIN_WINDOW_NS) {

    private var nominalHz = 0f
    private var lastFrameNs = Long.MIN_VALUE
    private var vsyncs = 0L
    private var vsyncNs = 0L

    private var lastAtNs = Long.MIN_VALUE
    private var lastPositionMs = 0L
    private var lastSpeed = 1f

    /** The stretch of playback measured: since its start, the wall clock and the media clock (speed taken out), s. */
    private var wall = 0.0
    private var media = 0.0

    /** The least-squares fit of the media clock against the wall clock, from [firstWall] on. */
    private var n = 0
    private var firstWall = 0.0
    private var sumW = 0.0
    private var sumM = 0.0
    private var sumWW = 0.0
    private var sumWM = 0.0

    /** A vsync at [frameTimeNs] (the monotonic clock) on a screen whose mode says [nominalHz]. */
    fun frame(frameTimeNs: Long, nominalHz: Float) {
        if (nominalHz != this.nominalHz) {
            this.nominalHz = nominalHz
            lastFrameNs = Long.MIN_VALUE
            vsyncs = 0
            vsyncNs = 0
        }
        val last = lastFrameNs
        lastFrameNs = frameTimeNs
        if (last == Long.MIN_VALUE || nominalHz <= 0f) return
        val delta = frameTimeNs - last
        // A stall of the thread the vsyncs reach is left out rather than guessed at.
        if (delta <= 0 || delta > MAX_GAP_NS) return
        val count = Math.round(delta * nominalHz / 1e9)
        if (count < 1) return
        vsyncs += count
        vsyncNs += delta
    }

    /**
     * The media clock at [positionMs] at [nowNs] (the monotonic clock), played at [speed]; [playing] or not. Its slope
     * against the wall clock is fitted over every look (least squares), so the few milliseconds a position read on
     * the app's thread wanders by average out instead of deciding it.
     */
    fun position(nowNs: Long, positionMs: Long, speed: Float, playing: Boolean) {
        val last = lastAtNs
        val lastPosition = lastPositionMs
        val lastSpeed = this.lastSpeed
        lastAtNs = if (playing) nowNs else Long.MIN_VALUE
        lastPositionMs = positionMs
        this.lastSpeed = speed
        if (last == Long.MIN_VALUE || !playing || lastSpeed <= 0f) return restart()
        val step = (nowNs - last) / 1e9
        if (step <= 0.0) return
        // The time the media clock went on, at the speed it was played at since the last look.
        val went = (positionMs - lastPosition) / 1e3 / lastSpeed
        // A seek, a new video, a stall, an underrun: what was counted belongs to another stretch — a step left in
        // the fit would be taken for drift for as long as the video plays.
        if (kotlin.math.abs(went - step) > HITCH_S) return restart()
        wall += step
        media += went
        // The sound settling as it starts is no drift either.
        if (wall < WARM_UP_S) return
        if (n == 0) firstWall = wall
        val w = wall - firstWall
        n++
        sumW += w
        sumM += media
        sumWW += w * w
        sumWM += w * media
    }

    private fun restart() {
        wall = 0.0
        media = 0.0
        n = 0
        sumW = 0.0
        sumM = 0.0
        sumWW = 0.0
        sumWM = 0.0
    }

    /** The screen's refresh as measured, in Hz; 0 before enough of it is. */
    val realHz: Float
        get() = if (vsyncNs < minWindowNs || vsyncs == 0L) 0f else (vsyncs * 1e9 / vsyncNs).toFloat()

    /** How fast the media clock runs against the wall clock, the speed taken out; 1 before enough of it is measured. */
    val skew: Float
        get() {
            val span = if (n > 1) wall - firstWall else 0.0
            if (span * 1e9 < minWindowNs) return 1f
            return ((n * sumWM - sumW * sumM) / (n * sumWW - sumW * sumW)).toFloat()
        }

    /** The factor a frame rate is multiplied by to meet the nominal refresh as the screen really runs; 1 unmeasured. */
    val ratio: Float
        get() {
            val real = realHz
            val span = if (n > 1) wall - firstWall else 0.0
            if (real <= 0f || span * 1e9 < minWindowNs || nominalHz <= 0f) return 1f
            return skew * nominalHz / real
        }

    private companion object {
        const val MIN_WINDOW_NS = 6_000_000_000L
        const val MAX_GAP_NS = 250_000_000L

        /** How far off the wall clock a look may find the media clock: well past its jitter (±8 ms), short of a hitch. */
        const val HITCH_S = 0.04

        /** How long after a stretch starts the media clock is left to settle before it is measured. */
        const val WARM_UP_S = 2.0
    }
}
