package com.hawkynt.mediadroyd.cast

import java.util.ArrayDeque

/** Relates the receiver's real-time progress to the corresponding position in the rendered movie. */
class CastLivePosition {
    private data class Mark(val streamMs: Long, val movieMs: Long, val speed: Float)
    private val marks = ArrayDeque<Mark>()

    /** Records a segment boundary and the playback rate at that point. */
    @Synchronized
    fun mark(streamMs: Long, movieMs: Long, speed: Float) {
        marks.addLast(Mark(streamMs, movieMs, speed))
        while (marks.size > 30) marks.removeFirst()
    }

    /** The movie time visible at [streamMs], once the stream has a position. */
    @Synchronized
    fun at(streamMs: Long): Long? {
        val mark = marks.lastOrNull { it.streamMs <= streamMs } ?: return null
        return (mark.movieMs + ((streamMs - mark.streamMs) * mark.speed).toLong()).coerceAtLeast(0)
    }
}
