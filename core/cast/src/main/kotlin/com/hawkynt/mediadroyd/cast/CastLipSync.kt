package com.hawkynt.mediadroyd.cast

/**
 * Lip sync for the rendered cast (README "Screens and TV"). The picture's frames are stamped when the system composes
 * them for the encoder, the sound's when the phone plays it, and how far apart those land depends on the device, the
 * screen's refresh and even the session: the system takes the picture drawn a refresh before, the player releases
 * frames ahead of their sound by a lag of its own. So each composed picture's stamp is corrected to when its own sound
 * is stamped: the moment of the film it shows ([drawn], [released]) looked up in when that moment is heard ([heard]).
 * The correction is the median over the last pictures, followed a little at a time, and kept while nothing plays.
 *
 * Times are System.nanoTime's: ns, or µs where named so. The film's moments are its own presentation times in µs.
 * [soundDelayUs] is the delay the household chose for the sound (later when positive): the picture is that much early.
 */
class CastLipSync(private val soundDelayUs: () -> Long = { 0L }) {
    private val drawnAt = Ring() // the system took the picture at key; it shows the film released at value
    private val releasedAt = Ring() // the frame released at key is the film's moment value
    private val heardAt = Ring() // at key the film's moment value is heard
    private val offsets = ArrayDeque<Long>()

    /** The correction applied now, µs; null until enough pictures were matched to their sound. */
    @get:Synchronized
    var correctionUs: Long? = null
        private set

    /** The system took ([latchNs]) the picture that shows the film as released at [contentNs]. */
    @Synchronized
    fun drawn(latchNs: Long, contentNs: Long) = drawnAt.add(latchNs, contentNs)

    /** The player released the frame of the film's moment [ptsUs] for [releaseNs]. */
    @Synchronized
    fun released(releaseNs: Long, ptsUs: Long) = releasedAt.add(releaseNs, ptsUs)

    /** At [atNs] the sound of the film's moment [ptsUs] is heard. */
    @Synchronized
    fun heard(atNs: Long, ptsUs: Long) = heardAt.add(atNs, ptsUs)


    /** The stamp, µs, for the picture the system composed at [composedUs]. */
    @Synchronized
    fun stamp(composedUs: Long): Long {
        target(composedUs * 1000)?.let { dueNs ->
            offsets.addLast((dueNs + 500) / 1000 - composedUs - soundDelayUs())
            if (offsets.size > WINDOW) offsets.removeFirst()
            val median = offsets.sorted()[offsets.size / 2]
            val now = correctionUs
            correctionUs = when {
                now != null -> now + (median - now).coerceIn(-STEP_US, STEP_US)
                offsets.size >= MATCHED -> median
                else -> null
            }
        }
        return composedUs + (correctionUs ?: 0L)
    }

    /** When the sound of what the picture composed at [composedNs] shows is heard; null where that is not known. */
    private fun target(composedNs: Long): Long? {
        val taken = drawnAt.atOrBefore(composedNs) ?: return null
        if (composedNs - drawnAt.key(taken) > MAX_TAKEN_NS) return null
        val pts = releasedAt.valueAt(drawnAt.value(taken)) ?: return null
        return heardAt.keyAt(pts)
    }

    /**
     * Pairs in order of key, kept for the last [SIZE]; one not past the last is late and left out. Two neighbours are
     * read as one stretch of film only where the value moves on and no faster than [FASTEST] times the key: a jump,
     * a seek or a pause is not looked across.
     */
    private class Ring {
        private val keys = LongArray(SIZE)
        private val values = LongArray(SIZE)
        private var count = 0
        private var next = 0

        fun add(key: Long, value: Long) {
            if (count > 0 && key <= key(count - 1)) return
            keys[next] = key
            values[next] = value
            next = (next + 1) % SIZE
            if (count < SIZE) count++
        }

        private fun slot(index: Int) = (next - count + index + SIZE) % SIZE


        fun key(index: Int) = keys[slot(index)]

        fun value(index: Int) = values[slot(index)]

        /** The last pair at or before [key]. */
        fun atOrBefore(key: Long): Int? {
            for (index in count - 1 downTo 0) if (key(index) <= key) return index
            return null
        }

        private fun together(index: Int): Boolean {
            val keySpan = key(index + 1) - key(index)
            val valueSpan = value(index + 1) - value(index)
            return keySpan in 1..MAX_SPAN_NS && valueSpan > 0 && valueSpan * 1000 <= keySpan * FASTEST
        }

        /** The value at [key], between the two pairs around it; null outside a stretch of film. */
        fun valueAt(key: Long): Long? {
            for (index in count - 2 downTo 0) {
                if (key(index) <= key && key <= key(index + 1)) {
                    if (!together(index)) return null
                    return value(index) + (value(index + 1) - value(index)) * (key - key(index)) /
                        (key(index + 1) - key(index))
                }
            }
            return null
        }

        /**
         * The key at [value], between the two pairs around it, or a little past the last two where it lies just
         * beyond them (sound heard soon after the last look); null outside a stretch of film.
         */
        fun keyAt(value: Long): Long? {
            for (index in count - 2 downTo 0) {
                if (value(index) <= value && value <= value(index + 1)) {
                    if (!together(index)) return null
                    return key(index) + (key(index + 1) - key(index)) * (value - value(index)) /
                        (value(index + 1) - value(index))
                }
                if (value(index + 1) < value) {
                    // Past the newest stretch: carried on at its pace, only a little way.
                    if (index != count - 2 || !together(index)) return null
                    val beyond = (key(index + 1) - key(index)) * (value - value(index + 1)) /
                        (value(index + 1) - value(index))
                    return if (beyond <= MAX_BEYOND_NS) key(index + 1) + beyond else null
                }
            }
            return null
        }
    }

    companion object {
        /** Pictures whose offsets the median is taken over: two seconds at 60 a second. */
        const val WINDOW = 120

        /** Pictures matched before the first correction. */
        const val MATCHED = 10

        /** The most the correction moves from one picture to the next. */
        const val STEP_US = 250L

        private const val SIZE = 256

        /** A picture is in the composition after the system took it, within this. */
        private const val MAX_TAKEN_NS = 100_000_000L

        /** Two looks further apart are not read as one stretch. */
        private const val MAX_SPAN_NS = 250_000_000L

        /** How far past the last look the sound's pace is carried on. */
        private const val MAX_BEYOND_NS = 100_000_000L

        /** The fastest the film runs against the phone's clock: the player's top speed and some. */
        private const val FASTEST = 6
    }
}
