package com.hawkynt.mediadroyd.player

import kotlin.math.abs

/**
 * A station's logo or bug found by itself (the batch converter's remove logos), from frames spread over a film: a
 * logo is drawn over the picture the same way in every frame while the picture under it changes, so the pixels near
 * the picture's edges that show a sharp edge ([EDGE] or more across them in any of red, green and blue — a red logo
 * on a dark picture hardly differs in luma) in most frames ([PERSISTENT] of them) are the logo's outline. Those marks are grown by [GROW] pixels — the strokes between the outlines, the glow around
 * them —, what they enclose is taken in, and specks too small to be letters, lines as long as the picture's edge (the
 * edge of black bars, a frame drawn round the picture), marks touching the picture's border (a capture's ragged edge)
 * and anything away from the edges are dropped. Frames near black
 * count for nothing; a film whose frames barely change has nothing to tell a logo by and gets none.
 *
 * Sourcing: rung 4/5 — the persistence of a logo's edges over time is how the published logo detectors (Albiol et
 * al., "Detection of TV commercials", 2004; the static-edge maps of logo-removal tools) find one; the thresholds here
 * are this implementation's own, set on 80s cartoons from German TV (Junior, Kids Go).
 */
object LogoFinder {
    /** The luma step across a pixel that counts as a sharp edge. */
    const val EDGE = 20

    /** The share of frames a pixel has to be an edge in to be the logo's. */
    const val PERSISTENT = 0.6f

    /** How far the marks are grown, in pixels. */
    const val GROW = 3

    /** The fewest frames worth looking at, near-black ones not counted. */
    const val MIN_FRAMES = 20

    /** A frame darker than this on average is near black. */
    private const val DARK = 16

    /** How much the frames have to change between each other on average, in luma, for a logo to be told apart. */
    private const val CHANGE = 4.0

    /** How far in from the edges a logo may sit: this share of the width or height. */
    private const val BAND = 0.3f

    /** The most of the width or height a logo spans. */
    private const val MOST_SPAN = 0.4f

    /** Marks this close to the picture's border are its ragged edge, not a logo; logos keep clear of it. */
    private const val BORDER = 2

    /** The fewest pixels a mark has, per million pixels of the picture. */
    private const val SPECK_PER_MILLION = 150

    /** The logo found in [frames] (all one size); null where there is none. */
    fun find(frames: List<PrepareFrame>): LogoMap? {
        val first = frames.firstOrNull() ?: return null
        val w = first.width
        val h = first.height
        val usable = frames.filter { it.width == w && it.height == h && luma(it).average() >= DARK }
        if (usable.size < MIN_FRAMES) return null
        val used = usable.map { luma(it) }
        var change = 0.0
        for (i in 1 until used.size) {
            var sum = 0L
            for (p in used[i].indices step 7) sum += abs(used[i][p] - used[i - 1][p])
            change += sum.toDouble() / (used[i].size / 7)
        }
        if (change / (used.size - 1) < CHANGE) return null

        val counts = IntArray(w * h)
        for (y in in1(h)) for (x in in1(w)) {
            val p = y * w + x
            for (f in usable) {
                val c = f.rgba
                var edge = 0
                for (k in 0 until 3) {
                    fun v(q: Int) = c[q * 4 + k].toInt() and 255
                    edge = maxOf(edge, abs(v(p + 1) - v(p - 1)) + abs(v(p + w) - v(p - w)))
                }
                if (edge >= EDGE) counts[p]++
            }
        }
        val needed = (used.size * PERSISTENT).toInt()
        var mask = BooleanArray(w * h) { counts[it] >= needed }
        mask = grow(mask, w, h, GROW)
        mask = holesFilled(mask, w, h)
        mask = kept(mask, w, h)
        return if (mask.any { it }) LogoMap(w, h, mask) else null
    }

    private fun in1(n: Int) = 1 until n - 1

    /** [frame]'s luma, Rec. 601 weights, 0..255. */
    private fun luma(frame: PrepareFrame): IntArray = IntArray(frame.width * frame.height) {
        val i = it * 4
        ((frame.rgba[i].toInt() and 255) * 299 + (frame.rgba[i + 1].toInt() and 255) * 587 +
            (frame.rgba[i + 2].toInt() and 255) * 114) / 1000
    }

    /** [mask] grown by [by] pixels each way (a square). */
    private fun grow(mask: BooleanArray, w: Int, h: Int, by: Int): BooleanArray {
        val across = BooleanArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            if (!mask[y * w + x]) continue
            for (dx in -by..by) {
                val nx = x + dx
                if (nx in 0 until w) across[y * w + nx] = true
            }
        }
        val out = BooleanArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            if (!across[y * w + x]) continue
            for (dy in -by..by) {
                val ny = y + dy
                if (ny in 0 until h) out[ny * w + x] = true
            }
        }
        return out
    }

    /** [mask] with what it encloses taken in: every pixel the picture's border cannot reach around it. */
    private fun holesFilled(mask: BooleanArray, w: Int, h: Int): BooleanArray {
        val outside = BooleanArray(w * h)
        val queue = ArrayDeque<Int>()
        fun reach(p: Int) {
            if (!mask[p] && !outside[p]) {
                outside[p] = true
                queue.addLast(p)
            }
        }
        for (x in 0 until w) {
            reach(x)
            reach((h - 1) * w + x)
        }
        for (y in 0 until h) {
            reach(y * w)
            reach(y * w + w - 1)
        }
        while (queue.isNotEmpty()) {
            val p = queue.removeFirst()
            val x = p % w
            val y = p / w
            if (x > 0) reach(p - 1)
            if (x < w - 1) reach(p + 1)
            if (y > 0) reach(p - w)
            if (y < h - 1) reach(p + w)
        }
        return BooleanArray(w * h) { !outside[it] }
    }

    /** The marks of [mask] that can be a logo: big enough, not too long, near the picture's edges. */
    private fun kept(mask: BooleanArray, w: Int, h: Int): BooleanArray {
        val out = BooleanArray(w * h)
        val seen = BooleanArray(w * h)
        val speck = maxOf(8, (w.toLong() * h * SPECK_PER_MILLION / 1_000_000).toInt())
        for (start in mask.indices) {
            if (!mask[start] || seen[start]) continue
            val pixels = ArrayList<Int>()
            val queue = ArrayDeque<Int>()
            seen[start] = true
            queue.addLast(start)
            var left = w
            var right = 0
            var top = h
            var bottom = 0
            while (queue.isNotEmpty()) {
                val p = queue.removeFirst()
                pixels += p
                val x = p % w
                val y = p / w
                left = minOf(left, x)
                right = maxOf(right, x)
                top = minOf(top, y)
                bottom = maxOf(bottom, y)
                for (dy in -1..1) for (dx in -1..1) {
                    val nx = x + dx
                    val ny = y + dy
                    if (nx !in 0 until w || ny !in 0 until h) continue
                    val n = ny * w + nx
                    if (mask[n] && !seen[n]) {
                        seen[n] = true
                        queue.addLast(n)
                    }
                }
            }
            val spanW = right - left + 1
            val spanH = bottom - top + 1
            val cx = (left + right) / 2f / w
            val cy = (top + bottom) / 2f / h
            val nearEdge = cx < BAND || cx > 1 - BAND || cy < BAND || cy > 1 - BAND
            val onBorder = left <= BORDER || top <= BORDER || right >= w - 1 - BORDER || bottom >= h - 1 - BORDER
            if (pixels.size >= speck && spanW <= w * MOST_SPAN && spanH <= h * MOST_SPAN && nearEdge && !onBorder) {
                for (p in pixels) out[p] = true
            }
        }
        return out
    }
}

/**
 * A logo found ([LogoFinder]): which pixels of a [width] × [height] picture are its ([mask]); [fill] paints them over
 * from the picture around them — the logo's pixels taken in order of their distance from its edge, each the mean of
 * its eight neighbours already known (the four beside it twice as much as the corners), so the surroundings grow
 * inwards and a flat area closes over the logo exactly.
 */
class LogoMap(val width: Int, val height: Int, val mask: BooleanArray) {
    /** The logo's pixels in the order they are filled. */
    private val order: IntArray = run {
        val w = width
        val known = BooleanArray(mask.size) { !mask[it] }
        val queued = BooleanArray(mask.size)
        val out = ArrayList<Int>()
        var layer = mask.indices.filter { p -> mask[p] && neighbours(p).any { known[it] } }
        layer.forEach { queued[it] = true }
        while (layer.isNotEmpty()) {
            out += layer
            layer.forEach { known[it] = true }
            val next = ArrayList<Int>()
            for (p in layer) for (n in neighbours(p)) {
                if (mask[n] && !queued[n]) {
                    queued[n] = true
                    next += n
                }
            }
            layer = next
        }
        // A logo filling a whole picture's border cannot be reached: left as it is.
        check(w > 0)
        out.toIntArray()
    }

    private fun neighbours(p: Int): List<Int> {
        val x = p % width
        val y = p / width
        val out = ArrayList<Int>(8)
        for (dy in -1..1) for (dx in -1..1) {
            if (dx == 0 && dy == 0) continue
            val nx = x + dx
            val ny = y + dy
            if (nx in 0 until width && ny in 0 until height) out += ny * width + nx
        }
        return out
    }

    /** How many pixels the logo covers. */
    val pixels: Int get() = mask.count { it }

    /** [frame] with the logo painted over; a frame of another size is handed back as it is. */
    fun fill(frame: PrepareFrame): PrepareFrame {
        if (frame.width != width || frame.height != height) return frame
        val out = frame.rgba.copyOf()
        val known = BooleanArray(mask.size) { !mask[it] }
        for (p in order) {
            val x = p % width
            val y = p / width
            var weight = 0
            var r = 0
            var g = 0
            var b = 0
            for (dy in -1..1) for (dx in -1..1) {
                if (dx == 0 && dy == 0) continue
                val nx = x + dx
                val ny = y + dy
                if (nx !in 0 until width || ny !in 0 until height) continue
                val n = ny * width + nx
                if (!known[n]) continue
                val k = if (dx == 0 || dy == 0) 2 else 1
                r += k * (out[n * 4].toInt() and 255)
                g += k * (out[n * 4 + 1].toInt() and 255)
                b += k * (out[n * 4 + 2].toInt() and 255)
                weight += k
            }
            if (weight > 0) {
                out[p * 4] = ((r + weight / 2) / weight).toByte()
                out[p * 4 + 1] = ((g + weight / 2) / weight).toByte()
                out[p * 4 + 2] = ((b + weight / 2) / weight).toByte()
            }
            known[p] = true
        }
        return PrepareFrame(frame.timeUs, width, height, out, frame.topFieldFirst)
    }
}
