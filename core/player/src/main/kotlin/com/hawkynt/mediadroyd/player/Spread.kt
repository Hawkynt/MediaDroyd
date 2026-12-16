package com.hawkynt.mediadroyd.player

import java.util.concurrent.ForkJoinPool
import java.util.concurrent.Future

/**
 * How work done pixel by pixel, each pixel on its own, is shared out: [over] hands ranges that together cover
 * `0 until count` to work, and returns once all are done. Which range goes where changes nothing in the result.
 */
fun interface Spread {
    fun over(count: Int, work: (from: Int, to: Int) -> Unit)

    companion object {
        /** All of it on the calling thread. */
        val ALONE = Spread { count, work -> work(0, count) }

        /** The fewest pixels worth handing to another thread. */
        const val LEAST = 1_024

        /**
         * Across [threads] at most — the calling one and the shared pool's —, in ranges of no fewer than [LEAST]: a
         * phone's cores taking a picture's logo between them.
         */
        fun across(threads: Int): Spread = Spread { count, work ->
            val parts = minOf(threads, count / LEAST).coerceAtLeast(1)
            if (parts == 1) {
                work(0, count)
                return@Spread
            }
            val pool = ForkJoinPool.commonPool()
            val others = ArrayList<Future<*>>(parts - 1)
            for (i in 1 until parts) {
                val from = count * i / parts
                val to = count * (i + 1) / parts
                others += pool.submit { work(from, to) }
            }
            work(0, count / parts)
            for (f in others) f.get()
        }
    }
}
