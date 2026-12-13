package com.hawkynt.mediadroyd.cast

import java.util.ArrayDeque

/**
 * The stretches, on the encoder's clock, in which the player stood paused. The encoder runs on through a pause, the
 * still picture becoming part of the stream; these tell which part of it shows the film running and which the film
 * standing, so the TV's playhead maps back to the film's time.
 */
class CastPauses {
    private class Pause(val fromUs: Long, var untilUs: Long = Long.MAX_VALUE)

    private val pauses = ArrayDeque<Pause>()

    /** The player paused at [atUs]. */
    @Synchronized
    fun pause(atUs: Long) {
        if (pauses.peekLast()?.untilUs == Long.MAX_VALUE) return
        pauses.addLast(Pause(atUs))
        while (pauses.size > KEPT) pauses.removeFirst()
    }

    /** The player plays again from [atUs]. */
    @Synchronized
    fun resume(atUs: Long) {
        val last = pauses.peekLast() ?: return
        if (last.untilUs == Long.MAX_VALUE) last.untilUs = atUs
    }

    /** Whether the player was playing at [atUs]. */
    @Synchronized
    fun playingAt(atUs: Long): Boolean = pauses.none { atUs >= it.fromUs && atUs < it.untilUs }

    /** The time from [fromUs] to [toUs] the player spent playing. */
    @Synchronized
    fun playedUs(fromUs: Long, toUs: Long): Long = (toUs - fromUs) - pauses.sumOf {
        (minOf(toUs, it.untilUs) - maxOf(fromUs, it.fromUs)).coerceAtLeast(0)
    }

    private companion object {
        const val KEPT = 16
    }
}
