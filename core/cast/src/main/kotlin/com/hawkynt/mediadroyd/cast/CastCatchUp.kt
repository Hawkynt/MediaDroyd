package com.hawkynt.mediadroyd.cast

/**
 * Brings the TV close behind the phone. The Chromecast starts a stream only with several seconds of it at hand, and
 * so plays that far behind the phone for good; seeks and skips reach the TV that much later. Far behind, the TV plays
 * a little faster (the Chromecast keeps the pitch) until it is close. The Chromecast may go back to its own speed a
 * little earlier itself, close to the least delay it plays with; that ends the catching up as well.
 */
class CastCatchUp {
    private var hurrying = false

    /** The speed to ask the receiver for, [behindMs] behind the newest segment and playing at [receiverRate]. */
    fun rate(behindMs: Long, receiverRate: Float): Float? {
        val fast = receiverRate > (1f + FASTER) / 2
        if (!hurrying) {
            if (behindMs <= FAR_MS) return null
            hurrying = true
            return FASTER
        }
        return when {
            behindMs <= CLOSE_MS -> {
                hurrying = false
                if (fast) 1f else null
            }
            fast -> null
            behindMs > FAR_MS -> FASTER
            else -> {
                hurrying = false
                null
            }
        }
    }

    companion object {
        /** The catching-up speed. */
        const val FASTER = 1.1f
        private const val FAR_MS = 5_500L
        private const val CLOSE_MS = 3_000L
    }
}
