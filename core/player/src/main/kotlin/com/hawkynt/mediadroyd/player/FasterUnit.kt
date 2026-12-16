package com.hawkynt.mediadroyd.player

/**
 * The faster of a network opened on several units (the graphics card, the processor), found on the work itself: the
 * first [run] goes to every unit in turn, timed by [clock] (ms), and the fastest that answered is kept — the others are
 * closed and never run again. Measured, not assumed: on a laptop's integrated graphics (Intel UHD 620) the upscalers
 * ran 1.5 to 1.8 times slower than on its processor, while a graphics card leaves the processor far behind.
 */
class FasterUnit<T : AutoCloseable>(units: List<T>, private val clock: () -> Long = System::currentTimeMillis) :
    AutoCloseable {
    private val open = units.toMutableList()

    /** The unit kept; null before the first run, or where every unit failed. */
    var chosen: T? = null
        private set

    /** [work] on the kept unit; on the first call on every unit, keeping the fastest that answered (null: none did). */
    fun <R> run(work: (T) -> R?): R? {
        chosen?.let { return work(it) }
        if (open.size == 1) return work(open[0]).also { if (it != null) chosen = open[0] }
        var best: Pair<T, R>? = null
        var bestMs = Long.MAX_VALUE
        for (unit in open) {
            val began = clock()
            val result = work(unit) ?: continue
            val ms = clock() - began
            if (ms < bestMs) {
                bestMs = ms
                best = unit to result
            }
        }
        val kept = best ?: return null
        chosen = kept.first
        open.filter { it !== kept.first }.forEach { it.close() }
        open.retainAll { it === kept.first }
        return kept.second
    }

    override fun close() {
        open.forEach { it.close() }
        open.clear()
    }
}
