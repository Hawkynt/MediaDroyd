package com.hawkynt.mediadroyd.player

import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * A film brought back to the rate it was drawn at after a conversion between NTSC and PAL (the batch converter's
 * unblend): at 25 fps one frame in every 25, at 29.97 or 30 fps one in every 5, is dropped — the one most like the
 * frame before it, so a picture Unblend put in twice goes first — and the rest are timed evenly over the same time, at
 * 24 or 23.976 fps. That takes out the hitch the extra frame leaves once a second (or every fifth frame); the film
 * keeps its length and its sound. Other rates pass as they are, so does a last part shorter than a cycle. The rate is
 * told from the first two frames. [add] the frames in order; each answer is what is settled, [finish] lets the rest
 * out.
 *
 * Sourcing: rung 4 — dropping the most alike frame of each cycle (cycle 25 or 5, one out) and timing the rest evenly is
 * decimation as Decomb's and TIVTC's Decimate documents describe it; no code taken.
 */
class FilmRate {
    private val held = mutableListOf<PrepareFrame>()
    private var cycle = 0
    private var before: PrepareFrame? = null

    /** [frame]; the frames settled by it. */
    fun add(frame: PrepareFrame): List<PrepareFrame> {
        held += frame
        if (cycle == 0) {
            if (held.size < 2) return emptyList()
            cycle = cycleOf(held[1].timeUs - held[0].timeUs)
        }
        if (cycle == 1) return taken()
        if (held.size < cycle) return emptyList()
        val step = (held[1].timeUs - held[0].timeUs).toDouble()
        val drop = (0 until cycle).minBy { i -> distance(if (i == 0) before else held[i - 1], held[i]) }
        val start = held[0].timeUs
        val length = step * cycle
        val kept = held.filterIndexed { i, _ -> i != drop }
        before = held.last()
        held.clear()
        return kept.mapIndexed { k, f ->
            PrepareFrame(start + (k * length / (cycle - 1)).roundToLong(), f.width, f.height, f.rgba, f.topFieldFirst)
        }
    }

    /** The frames still held, as they are. */
    fun finish(): List<PrepareFrame> = taken()

    private fun taken(): List<PrepareFrame> = held.toList().also {
        if (it.isNotEmpty()) before = it.last()
        held.clear()
    }

    /** How far [a] and [b] differ (mean luma of every [STEP]th pixel); a frame with none before is never dropped. */
    private fun distance(a: PrepareFrame?, b: PrepareFrame): Double {
        if (a == null || a.width != b.width || a.height != b.height) return Double.MAX_VALUE
        var sum = 0.0
        var n = 0
        var p = 0
        val pixels = b.width * b.height
        while (p < pixels) {
            sum += abs(luma(a, p) - luma(b, p))
            n++
            p += STEP
        }
        return sum / n
    }

    private fun luma(f: PrepareFrame, p: Int): Double {
        val i = p * 4
        return 0.299 * (f.rgba[i].toInt() and 255) + 0.587 * (f.rgba[i + 1].toInt() and 255) +
            0.114 * (f.rgba[i + 2].toInt() and 255)
    }

    private companion object {
        /** The cycle (frames per frame dropped) for a frame step of [stepUs]; 1: none. */
        fun cycleOf(stepUs: Long): Int = when (stepUs) {
            in 39_000L..41_000L -> 25
            in 33_000L..33_500L -> 5
            else -> 1
        }

        const val STEP = 3
    }
}
