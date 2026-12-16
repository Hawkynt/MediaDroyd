package com.hawkynt.mediadroyd.player

import java.util.concurrent.ConcurrentHashMap

/**
 * A station logo found and taken out while a film plays (the player's Station logo, Auto) — LogoFinder and LogoMap as
 * the batch converter has them, fed as the film goes. The film is cut into parts of [partUs]; a reader skimming ahead
 * of the playing ([wanted] says which part next: the one playing, then the one after it) hands each part's frames
 * spread over it to [scouted], which finds its logo there and learns it from them; from then on every [sampleEvery]th
 * frame played in the part teaches it more, learned anew every [refreshEvery] of them. [process], on the thread that
 * decodes, takes the logo out of each frame (LogoMap's fill, quick) — ahead of its showing, as decoding runs ahead; a
 * frame of a part not looked at yet, or without a logo, passes as it is.
 */
class LiveLogos(
    private val partUs: Long = PART_US,
    private val sampleEvery: Int = SAMPLE_EVERY,
    private val refreshEvery: Int = REFRESH_EVERY,
) {
    private class Part(val map: LogoMap?, val learner: LogoMap.Learner?, var learned: Int) {
        var seen = 0
        var sinceRefresh = 0
    }

    private val parts = ConcurrentHashMap<Long, Part>()

    /** The start of the part to look at next for a film playing at [positionUs]; null while both are looked at. */
    fun wanted(positionUs: Long): Long? {
        val playing = positionUs.coerceAtLeast(0) / partUs * partUs
        return listOf(playing, playing + partUs).firstOrNull { !parts.containsKey(it) }
    }

    /** The part starting at [fromUs] looked at: [samples], frames spread over it. */
    fun scouted(fromUs: Long, samples: List<PrepareFrame>) {
        val map = LogoFinder.find(samples)
        val learner = map?.learner()?.also { l -> samples.forEach { l.add(it) } }
        parts[fromUs] = Part(map, learner, samples.size)
    }

    /** How many frames the part starting at [fromUs] has learned its logo from (0: none). */
    fun learned(fromUs: Long): Int = parts[fromUs]?.learned ?: 0

    /** [frame] with its part's logo taken out, where its part has one; else [frame] itself. */
    fun process(frame: PrepareFrame): PrepareFrame {
        val part = parts[frame.timeUs.coerceAtLeast(0) / partUs * partUs] ?: return frame
        val map = part.map ?: return frame
        val learner = part.learner
        if (learner != null && part.seen++ % sampleEvery == 0) {
            learner.add(frame)
            part.learned++
            if (++part.sinceRefresh >= refreshEvery) {
                part.sinceRefresh = 0
                learner.finish()
            }
        }
        return map.fill(frame, quick = true)
    }

    /** Everything looked at forgotten: another film, or the same from elsewhere after its logo changed. */
    fun clear() = parts.clear()

    companion object {
        /** A part of the film, looked at on its own: three minutes. */
        const val PART_US = 180_000_000L

        /** Every this many frames played, one teaches the logo — about one a second… */
        const val SAMPLE_EVERY = 25

        /** …and every this many, it is learned anew. */
        const val REFRESH_EVERY = 30
    }
}
