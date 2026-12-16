package com.hawkynt.mediadroyd.player

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * A station's logo or bug found by itself (the batch converter's remove logos), from frames spread over a film: a
 * logo is drawn over the picture the same way in every frame while the picture under it changes, so the pixels near
 * the picture's edges that show a sharp edge ([EDGE] or more across them in any of red, green and blue — a red logo
 * on a dark picture hardly differs in luma) in most frames ([PERSISTENT] of them) are the logo's outline. Those marks are grown by [GROW] pixels — the strokes between the outlines, the glow around
 * them —, what they enclose is taken in, and specks too small to be letters, lines as long as the picture's edge (the
 * edge of black bars, a frame drawn round the picture), marks touching the picture's border (a capture's ragged edge)
 * and anything away from the edges are dropped. What is left is taken as the box around each mark, grown the same: an
 * animated logo's moving parts lie inside it, and a pixel of the box under no logo is measured as clear and kept as it
 * is (LogoMap). Frames near black count for nothing; a film whose frames barely change has nothing to tell a logo by
 * and gets none. A logo that moves, changes or comes and goes over a film is followed by [track], which looks for it
 * in each part of the film on its own.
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
        val edges = grow(mask, w, h, GROW)
        val marks = kept(holesFilled(edges, w, h), w, h)
        if (!marks.any { it }) return null
        return LogoMap(w, h, boxes(marks, w, h), marks, BooleanArray(w * h) { marks[it] && edges[it] }).learned(usable)
    }

    /**
     * The logos of a film from its [frames] spread over it, in order: looked for in each run of [WINDOW] frames on its
     * own, so a logo that moves, is swapped or comes and goes is found where it is in each part.
     */
    fun track(frames: List<PrepareFrame>): LogoTrack {
        val sorted = frames.sortedBy { it.timeUs }
        val parts = sorted.chunked(WINDOW).let { chunks ->
            // A short last run joins the one before.
            if (chunks.size > 1 && chunks.last().size < MIN_FRAMES) {
                chunks.dropLast(2) + listOf(chunks[chunks.size - 2] + chunks.last())
            } else {
                chunks
            }
        }
        return LogoTrack(parts.map { it.first().timeUs to find(it) })
    }

    /** The frames a part of the film is looked at in. */
    const val WINDOW = 30

    /** Each mark of [mask] as the box around it. */
    private fun boxes(mask: BooleanArray, w: Int, h: Int): BooleanArray {
        val out = BooleanArray(w * h)
        val seen = BooleanArray(w * h)
        for (start in mask.indices) {
            if (!mask[start] || seen[start]) continue
            var left = w
            var right = 0
            var top = h
            var bottom = 0
            val queue = ArrayDeque<Int>()
            seen[start] = true
            queue.addLast(start)
            while (queue.isNotEmpty()) {
                val p = queue.removeFirst()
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
            for (y in top..bottom) for (x in left..right) out[y * w + x] = true
        }
        return out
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

/** The logos of a film part by part ([LogoFinder.track]): each from its start time on, the first from the film's start. */
class LogoTrack(private val parts: List<Pair<Long, LogoMap?>>) {
    /** The logo at [timeUs]: that of the last part begun by then (the first before it); null where it has none. */
    fun at(timeUs: Long): LogoMap? = (parts.lastOrNull { it.first <= timeUs } ?: parts.firstOrNull())?.second

    /** Whether any part has a logo. */
    val any: Boolean get() = parts.any { it.second != null }
}

/**
 * A logo found ([LogoFinder]): which pixels of a [width] × [height] picture it may cover ([mask]) and, once
 * [learned] from frames, how much each pixel of it is the logo's ([alpha]: 0 clear, 1 opaque) and what the logo adds
 * there ([added], per colour) — a frame there is (1 − alpha) × the picture + added. [fill] takes the logo out: the
 * picture around it grown inwards first (each of its pixels, nearest the edge first, the mean of its eight neighbours
 * already known, the four beside it twice as much as the corners) — what is left along the logo's outline ([edges]),
 * where its soft, compressed edge would come back as a ghost; then, inside the outline where the logo is see-through,
 * the picture under it recovered — (frame − added) / (1 − alpha) — fully up to [ALPHA_RECOVERED], fading into what was grown in by
 * [ALPHA_OPAQUE]; a pixel the logo hardly covers ([ALPHA_CLEAR]) is kept as it is.
 *
 * Learning: for each pixel, over the frames, how much it changes against how much what the picture around would have
 * put there (the grown-in value) changes — the ratio of the spreads is 1 − alpha, where the two go along; then what is
 * left of the mean is what the logo adds. The colours share their alpha; near-clear ([SNAP_CLEAR]) and near-opaque
 * ([SNAP_OPAQUE]) are taken as clear and opaque — but where the logo's outline was seen ([marks]) a pixel is never
 * clear, however faint. Where the frames hardly differ there, nothing can be told: the pixel is taken as opaque.
 */
class LogoMap(
    val width: Int,
    val height: Int,
    val mask: BooleanArray,
    private val marks: BooleanArray = mask,
    private val edges: BooleanArray = marks,
) {
    /** How much each pixel is the logo's; all opaque until [learned]. */
    var alpha: FloatArray = FloatArray(mask.size) { if (mask[it]) 1f else 0f }
        private set

    /** What the logo adds at each pixel, red, green and blue in turn. */
    var added: FloatArray = FloatArray(mask.size * 3)
        private set

    /** The pixels painted: the whole box until [learned], then what the logo covers. */
    private var painted: BooleanArray = mask

    /** The box's pixels in the order they are gone through. */
    private val order: IntArray = orderOf(mask)

    /** The painted pixels in the order they are filled: nearest the picture first. */
    private var paintOrder: IntArray = order

    /** [unknown]'s pixels layer by layer from the known picture round them. */
    private fun orderOf(unknown: BooleanArray): IntArray {
        val mask = unknown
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
        return out.toIntArray()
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

    /** This map with [alpha] and [added] measured on [frames] (of its size). */
    fun learned(frames: List<PrepareFrame>): LogoMap {
        val usable = frames.filter { it.width == width && it.height == height }
        if (usable.size < 2) return this
        val n = usable.size.toDouble()
        val grown = usable.map { grow(it, even = false) }
        val a = FloatArray(mask.size)
        val add = FloatArray(mask.size * 3)
        for (p in order) {
            var varVSum = 0.0
            var varBSum = 0.0
            var covSum = 0.0
            val meanV = DoubleArray(3)
            val meanB = DoubleArray(3)
            for (k in 0 until 3) {
                var sv = 0.0
                var sb = 0.0
                for (f in usable.indices) {
                    sv += usable[f].rgba[p * 4 + k].toInt() and 255
                    sb += grown[f][p * 4 + k].toInt() and 255
                }
                meanV[k] = sv / n
                meanB[k] = sb / n
                var cov = 0.0
                var varB = 0.0
                var varV = 0.0
                for (f in usable.indices) {
                    val db = (grown[f][p * 4 + k].toInt() and 255) - meanB[k]
                    val dv = (usable[f].rgba[p * 4 + k].toInt() and 255) - meanV[k]
                    cov += dv * db
                    varB += db * db
                    varV += dv * dv
                }
                if (varB / n >= MIN_VARIANCE) {
                    varVSum += varV
                    varBSum += varB
                    covSum += cov
                }
            }
            // How much of the picture's own change comes through: the ratio of the spreads, where it goes along.
            val through = if (varBSum > 0 && covSum > 0) sqrt(varVSum / varBSum).coerceIn(0.0, 1.0) else 0.0
            a[p] = (1 - through).toFloat()
        }
        // Near-clear and near-opaque taken as they are: what is left between is noise more than see-through. Where the
        // logo's outline was seen (its marks) it is never clear, however faint.
        val smooth = FloatArray(mask.size) {
            when (val m = a[it]) {
                in 0f..SNAP_CLEAR -> if (marks[it]) m else 0f
                in SNAP_OPAQUE..1f -> 1f
                else -> m
            }
        }
        for (p in order) {
            val through = 1 - smooth[p]
            for (k in 0 until 3) {
                var sv = 0.0
                var sb = 0.0
                for (f in usable.indices) {
                    sv += usable[f].rgba[p * 4 + k].toInt() and 255
                    sb += grown[f][p * 4 + k].toInt() and 255
                }
                add[p * 3 + k] = ((sv - through * sb) / n).toFloat()
            }
        }
        alpha = smooth
        added = add
        // Only what the logo covers is painted; the clear rest of its box is picture to paint from.
        painted = BooleanArray(mask.size) { mask[it] && (marks[it] || smooth[it] >= ALPHA_CLEAR) }
        paintOrder = orderOf(painted)
        return this
    }

    /** [frame] with the logo taken out; a frame of another size is handed back as it is. */
    fun fill(frame: PrepareFrame): PrepareFrame {
        if (frame.width != width || frame.height != height) return frame
        val out = grow(frame)
        for (p in order) {
            val a = alpha[p]
            // Along the logo's outline its soft, compressed edge would come back as a ghost: painted over.
            if (edges[p]) continue
            if (!painted[p]) {
                for (k in 0 until 3) out[p * 4 + k] = frame.rgba[p * 4 + k]
                continue
            }
            val share = ((ALPHA_OPAQUE - a) / (ALPHA_OPAQUE - ALPHA_RECOVERED)).coerceIn(0f, 1f)
            if (share <= 0f) continue
            for (k in 0 until 3) {
                val v = frame.rgba[p * 4 + k].toInt() and 255
                val recovered = ((v - added[p * 3 + k]) / (1 - a)).coerceIn(0f, 255f)
                val grownIn = out[p * 4 + k].toInt() and 255
                out[p * 4 + k] = (recovered * share + grownIn * (1 - share) + 0.5f).toInt().coerceIn(0, 255).toByte()
            }
        }
        return PrepareFrame(frame.timeUs, width, height, out, frame.topFieldFirst)
    }

    /** [frame]'s RGBA with the logo's pixels grown in from around them, then evened out where [even]. */
    private fun grow(frame: PrepareFrame, even: Boolean = true): ByteArray {
        val out = frame.rgba.copyOf()
        val known = BooleanArray(mask.size) { !painted[it] }
        for (p in paintOrder) {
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
        // Then evened out — each the mean of the four beside it, over and over — so the colours round the logo meet
        // smoothly instead of running in as streaks.
        if (even) repeat(SMOOTHING) {
            for (p in paintOrder) {
                val x = p % width
                val y = p / width
                if (x == 0 || y == 0 || x == width - 1 || y == height - 1) continue
                for (k in 0 until 3) {
                    val sum = (out[(p - 1) * 4 + k].toInt() and 255) + (out[(p + 1) * 4 + k].toInt() and 255) +
                        (out[(p - width) * 4 + k].toInt() and 255) + (out[(p + width) * 4 + k].toInt() and 255)
                    out[p * 4 + k] = ((sum + 2) / 4).toByte()
                }
            }
        }
        return out
    }

    companion object {
        /** How often the painted pixels are evened out. */
        const val SMOOTHING = 40

        /** Under this alpha the logo hardly covers a pixel: kept as it is. */
        const val ALPHA_CLEAR = 0.15f

        /** Up to this alpha the picture under the logo is recovered in full. */
        const val ALPHA_RECOVERED = 0.7f

        /** From this alpha the logo is opaque: only what was grown in is left. */
        const val ALPHA_OPAQUE = 0.9f

        /** A pixel measured at most this see-through is taken as clear… */
        const val SNAP_CLEAR = 0.3f

        /** …and at least this as opaque. */
        const val SNAP_OPAQUE = 0.8f

        /** The least variance (in steps²) of what is around a pixel over the frames for its alpha to be told. */
        const val MIN_VARIANCE = 25.0
    }
}
