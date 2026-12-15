package com.hawkynt.mediadroyd.cast

/**
 * Keeps the TV a cushion of stream behind the phone. The Chromecast starts a stream only with several seconds of it
 * at hand, and so plays that far behind the phone; seeks and skips reach the TV that much later. Far behind, the TV
 * plays a little faster (the Chromecast keeps the pitch) until it is back at the cushion — never closer: the cushion
 * is what carries it over the network's hiccups. Each stall ([stalled]) makes the cushion larger for the rest of the
 * cast, so a stall is not hurried straight into the next one. The Chromecast may go back to its own speed a little
 * earlier itself; that ends the catching up as well.
 */
class CastCatchUp {
    private var hurrying = false

    /** How far behind the newest segment the TV is kept. */
    var cushionMs = FIRST_CUSHION_MS
        private set

    /** The receiver ran out of stream while playing: it is kept further behind from now on. */
    fun stalled() {
        cushionMs = (cushionMs + GROWTH_MS).coerceAtMost(MOST_CUSHION_MS)
        hurrying = false
    }

    /** The speed to ask the receiver for, [behindMs] behind the newest segment and playing at [receiverRate]. */
    fun rate(behindMs: Long, receiverRate: Float): Float? {
        val fast = receiverRate > (1f + FASTER) / 2
        val farMs = cushionMs + MARGIN_MS
        if (!hurrying) {
            if (fast) return 1f
            if (behindMs <= farMs) return null
            hurrying = true
            return FASTER
        }
        return when {
            behindMs <= cushionMs -> {
                hurrying = false
                if (fast) 1f else null
            }
            fast -> null
            behindMs > farMs -> FASTER
            else -> {
                hurrying = false
                null
            }
        }
    }

    companion object {
        /** The catching-up speed. */
        const val FASTER = 1.1f
        private const val FIRST_CUSHION_MS = 6_000L
        private const val GROWTH_MS = 4_000L
        private const val MOST_CUSHION_MS = 20_000L
        private const val MARGIN_MS = 2_500L
    }
}
