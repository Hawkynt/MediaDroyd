package com.hawkynt.mediadroyd.player

import kotlin.math.abs

/**
 * Frames that are two neighbouring drawings mixed — what a conversion between NTSC and PAL that blends instead of
 * restoring the film leaves: a ghost of both drawings in every movement — replaced by the clean neighbour they are
 * nearest to (the batch converter's unblend). A frame is mixed where it moves against both neighbours, and the mix of
 * them that fits it best ([share] of the earlier between 0.15 and 0.85) leaves less than [FIT] of the smaller of
 * those two movements; a run of mixed frames longer than [MOST_RUN] is a dissolve and passes. Each replacement keeps
 * the mixed frame's time, so the film keeps its length and its sound. Frames are compared on every [STEP]th pixel's
 * luma. [add] the frames in order; each answer is what is settled, [finish] lets the rest out.
 *
 * Sourcing: rung 4 — that a blended frame is a linear mix of its neighbours, and is found by fitting that mix, is how
 * the restoration filters for such conversions work (SRestore for AviSynth, its documentation and behaviour; no code
 * taken); the thresholds were set on Sonic the Hedgehog, Thundercats, Silverhawks and Turtles from German TV.
 */
class Unblend {
    private val held = ArrayList<PrepareFrame>()
    private val mixed = ArrayList<Boolean>()

    // The last clean frame let out: the one before [held], to judge and replace by.
    private var last: PrepareFrame? = null

    /** The next frame; answers the frames now settled, in order. */
    fun add(frame: PrepareFrame): List<PrepareFrame> {
        held += frame
        mixed += false
        val n = held.size
        // The frame before this one can be judged now that its next is here.
        if (n >= 2) {
            val prev = held.getOrNull(n - 3) ?: last
            if (prev != null) mixed[n - 2] = isMixed(prev, held[n - 2], held[n - 1])
        }
        return settle(final = false)
    }

    /** The film has ended: what is still held. */
    fun finish(): List<PrepareFrame> = settle(final = true)

    // Lets out every frame up to the last clean one that is followed by a judged frame, replacing short runs of mixes.
    private fun settle(final: Boolean): List<PrepareFrame> {
        // Judged so far: all but the newest (its next is not here yet), unless the film has ended.
        val judged = if (final) held.size else held.size - 1
        // The last clean, judged frame: everything up to it is settled.
        var end = -1
        for (i in judged - 1 downTo 0) {
            if (!mixed[i]) {
                end = i
                break
            }
        }
        if (final) end = held.size - 1
        if (end < 0) return emptyList()
        val out = ArrayList<PrepareFrame>(end + 1)
        var i = 0
        while (i <= end) {
            if (!mixed[i]) {
                out += held[i]
                i++
                continue
            }
            var j = i
            while (j <= end && mixed[j]) j++
            val before = held.getOrNull(i - 1) ?: last
            val after = held.getOrNull(j)
            for (k in i until j) {
                val f = held[k]
                out += if (j - i > MOST_RUN || (before == null && after == null)) {
                    f
                } else {
                    val near = when {
                        before == null -> after!!
                        after == null -> before
                        distance(f, before) <= distance(f, after) -> before
                        else -> after
                    }
                    PrepareFrame(f.timeUs, near.width, near.height, near.rgba, f.topFieldFirst)
                }
            }
            i = j
        }
        last = held[end]
        repeat(end + 1) {
            held.removeAt(0)
            mixed.removeAt(0)
        }
        return out
    }

    private fun isMixed(prev: PrepareFrame, cur: PrepareFrame, next: PrepareFrame): Boolean {
        if (prev.width != cur.width || next.width != cur.width || prev.height != cur.height ||
            next.height != cur.height
        ) {
            return false
        }
        val dp = distance(cur, prev)
        val dn = distance(cur, next)
        if (dp < MOTION || dn < MOTION) return false
        var num = 0.0
        var den = 0.0
        forLuma(cur, prev, next) { c, p, n ->
            num += (c - n) * (p - n)
            den += (p - n) * (p - n)
        }
        if (den <= 0) return false
        val share = (num / den).coerceIn(0.0, 1.0)
        if (share < LOW_SHARE || share > 1 - LOW_SHARE) return false
        var residual = 0.0
        var count = 0
        forLuma(cur, prev, next) { c, p, n ->
            residual += abs(c - (share * p + (1 - share) * n))
            count++
        }
        return residual / count < FIT * minOf(dp, dn)
    }

    private inline fun forLuma(a: PrepareFrame, b: PrepareFrame, c: PrepareFrame, each: (Double, Double, Double) -> Unit) {
        val pixels = a.width * a.height
        var p = 0
        while (p < pixels) {
            each(luma(a, p), luma(b, p), luma(c, p))
            p += STEP
        }
    }

    /** The mean luma difference between [a] and [b]. */
    private fun distance(a: PrepareFrame, b: PrepareFrame): Double {
        if (a.width != b.width || a.height != b.height) return Double.MAX_VALUE
        var sum = 0.0
        var count = 0
        val pixels = a.width * a.height
        var p = 0
        while (p < pixels) {
            sum += abs(luma(a, p) - luma(b, p))
            count++
            p += STEP
        }
        return sum / count
    }

    private fun luma(f: PrepareFrame, p: Int): Double {
        val i = p * 4
        return ((f.rgba[i].toInt() and 255) * 0.299 + (f.rgba[i + 1].toInt() and 255) * 0.587 +
            (f.rgba[i + 2].toInt() and 255) * 0.114)
    }

    companion object {
        /** The least movement against each neighbour, in mean luma, for a frame to be judged. */
        const val MOTION = 3.0

        /** How far from either drawing a mix has to be. */
        const val LOW_SHARE = 0.15

        /** How closely the best mix has to fit, as a share of the smaller movement. */
        const val FIT = 0.45

        /** The longest run of mixed frames replaced; a longer one is a dissolve. */
        const val MOST_RUN = 2

        /** Every this many pixels compared. */
        const val STEP = 3
    }
}
