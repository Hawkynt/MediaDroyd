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

    /** A logo is at least this share of the biggest mark. */
    private const val BIG = 0.25f

    /** A logo's middle is within this share of the width and of the height from a corner. */
    private const val CORNER = 0.25f

    /** Lettering this close to a logo (share of the width) is part of it. */
    private const val NEAR = 0.05f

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
        val marks = kept(holesFilled(grow(mask, w, h, GROW), w, h), w, h)
        if (!marks.any { it }) return null
        return LogoMap(w, h, boxes(marks, w, h)).learned(usable)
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

    /** A mark: its pixels and the box round them. */
    private class Mark(val pixels: List<Int>, val left: Int, val top: Int, val right: Int, val bottom: Int) {
        /** How far apart the boxes of this and [other] are, in pixels (0: touching or overlapping). */
        fun gap(other: Mark): Int = maxOf(other.left - right, left - other.right, other.top - bottom, top - other.bottom, 0)
    }

    /**
     * The marks of [mask] that can be a logo: big enough, not too long, clear of the picture's border; then of those
     * the big ones ([BIG] of the biggest or more) in a corner — a quarter of the width and of the height ([CORNER]) —
     * and whatever lies close to one of them ([NEAR] of the width): the lettering under a logo. Small marks out on
     * their own are what a still scene leaves.
     */
    private fun kept(mask: BooleanArray, w: Int, h: Int): BooleanArray {
        val candidates = ArrayList<Mark>()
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
                candidates += Mark(pixels, left, top, right, bottom)
            }
        }
        val out = BooleanArray(w * h)
        val biggest = candidates.maxOfOrNull { it.pixels.size } ?: return out
        fun inCorner(m: Mark): Boolean {
            val cx = (m.left + m.right) / 2f / w
            val cy = (m.top + m.bottom) / 2f / h
            return (cx < CORNER || cx > 1 - CORNER) && (cy < CORNER || cy > 1 - CORNER)
        }
        val logos = candidates.filter { it.pixels.size >= biggest * BIG && inCorner(it) }
        val near = (w * NEAR).toInt()
        for (m in candidates) if (m in logos || logos.any { it.gap(m) <= near }) for (p in m.pixels) out[p] = true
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
 * A logo found ([LogoFinder]): which pixels of a [width] × [height] picture it may cover ([mask], the box round each
 * mark) and, once learned ([learner]), how it lies over the picture — at each pixel and in each of red, green and blue
 * how much of the picture comes through ([through]: 1 clear, 0 opaque) and what the logo adds ([added]): a frame there
 * is through × the picture + added. [fill] takes it out by subtracting it — (frame − added) / through, the picture's
 * own detail and edges back — in full where enough comes through ([COLOURED] or more); where less, the subtraction
 * lifts the compression's noise with it, colour worst, so down to [RECOVERED] only its brightness is taken, on the
 * colour of the picture around grown in (each pixel, nearest the edge first, the weighted mean of its known
 * neighbours, then evened out), and down to [OPAQUE] that fades into the grown-in picture, all that is left where the
 * logo is opaque.
 *
 * Learning, over the frames of a stretch of film (all of them, for the figures to hold): at each pixel of the box and a
 * ring round it, the mean and the spread of each colour. The picture behind the logo changes as much as the picture
 * just beside it, over many frames, so the spread outside — grown inwards the same way — stands for the spread behind;
 * through is the ratio of the two spreads — each pixel's spread less the compression's noise, what the least changing
 * of the box's pixels ([NOISE_SHARE]) change by, at most [MOST_NOISE] of the picture's own — and what is left of
 * the mean is what the logo adds. A pixel letting nearly all through ([CLEAR]) is taken as untouched.
 *
 * Sourcing: rung 4 — a logo as an alpha matte over the picture, measured from its statistics over many frames, is how
 * logo-removal filters describe their analysis (VirtualDub's and AviSynth's DeLogo); no code taken.
 */
class LogoMap(val width: Int, val height: Int, val mask: BooleanArray) {
    /** How much of the picture comes through at each pixel, red, green and blue in turn; all clear until learned. */
    var through: FloatArray = FloatArray(mask.size * 3) { 1f }
        private set

    /** What the logo adds at each pixel, red, green and blue in turn. */
    var added: FloatArray = FloatArray(mask.size * 3)
        private set

    /** The pixels painted from around: the whole box until learned, then where too little comes through. */
    private var painted: BooleanArray = mask

    /** The box's pixels, layer by layer from the picture round them. */
    private val order: IntArray = orderOf(mask)

    /** The painted pixels in the order they are filled. */
    private var paintOrder: IntArray = order

    /** The pixels the logo changes, blended into the picture round them once taken out. */
    private var blended: IntArray = IntArray(0)

    /** For each pixel, which of its four sides ([SIDES]) cross the logo's own edges, a bit each. */
    private var cuts: ByteArray = ByteArray(0)

    // Scratch [fill] works in, kept from picture to picture instead of made anew for each: one map is filled on one
    // thread at a time (the player's, or the learning one's before the map is put in place).
    private var before: ByteArray? = null
    private var guide: FloatArray? = null
    private var value: FloatArray? = null
    private var constant: FloatArray? = null
    private var known: BooleanArray? = null

    private inline fun scratch(size: Int, kept: () -> ByteArray?): ByteArray =
        kept()?.takeIf { it.size == size } ?: ByteArray(size)

    private inline fun floats(size: Int, kept: () -> FloatArray?): FloatArray =
        kept()?.takeIf { it.size == size } ?: FloatArray(size)

    /** What the blend changed last time, for the next frame's to start from (see fill's quick). */
    private var settled: FloatArray = FloatArray(0)

    /** For each blended pixel's four sides: the neighbour's pixel (−1: off the picture)… */
    private var neighbourPixel: IntArray = IntArray(0)

    /** …and its place among the blended (−1: not one of them). */
    private var neighbourIndex: IntArray = IntArray(0)

    /** [unknown]'s pixels layer by layer from the known picture round them. */
    private fun orderOf(unknown: BooleanArray): IntArray = layersOf(unknown).first

    /** [orderOf], with where in it each layer starts (and, last, its end). */
    private fun layersOf(unknown: BooleanArray): Pair<IntArray, IntArray> {
        val known = BooleanArray(unknown.size) { !unknown[it] }
        val queued = BooleanArray(unknown.size)
        val out = ArrayList<Int>()
        val starts = ArrayList<Int>()
        var layer = unknown.indices.filter { p -> unknown[p] && neighbours(p).any { known[it] } }
        layer.forEach { queued[it] = true }
        while (layer.isNotEmpty()) {
            starts += out.size
            out += layer
            layer.forEach { known[it] = true }
            val next = ArrayList<Int>()
            for (p in layer) for (n in neighbours(p)) {
                if (unknown[n] && !queued[n]) {
                    queued[n] = true
                    next += n
                }
            }
            layer = next
        }
        // A box filling a whole picture's border cannot be reached: left as it is.
        starts += out.size
        return out.toIntArray() to starts.toIntArray()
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

    /** This map with every pixel of its box painted over from round it: what stands in until the logo is learned. */
    fun paintedOver(): LogoMap = apply {
        through = FloatArray(mask.size * 3) { if (mask[it / 3]) 0f else 1f }
        planned = null
    }

    /** A learner for this logo: [Learner.add] a stretch of film's frames, then [Learner.finish]. */
    fun learner(): Learner = Learner()

    /** This map learned from [frames]. */
    fun learned(frames: List<PrepareFrame>): LogoMap = learner().also { l -> frames.forEach { l.add(it) } }.finish()

    /** The figures of the box and a ring round it, gathered frame by frame. */
    inner class Learner internal constructor() {
        private val region: IntArray = run {
            val near = BooleanArray(mask.size)
            for (p in mask.indices) if (mask[p]) {
                val x = p % width
                val y = p / width
                for (dy in -RING..RING) for (dx in -RING..RING) {
                    val nx = x + dx
                    val ny = y + dy
                    if (nx in 0 until width && ny in 0 until height) near[ny * width + nx] = true
                }
            }
            near.indices.filter { near[it] }.toIntArray()
        }
        private val sum = DoubleArray(region.size * 3)
        private val squares = DoubleArray(region.size * 3)
        private var count = 0

        /** [frame] counted (one of another size is not). */
        fun add(frame: PrepareFrame) {
            if (frame.width != width || frame.height != height) return
            val c = frame.rgba
            for (r in region.indices) {
                val i = region[r] * 4
                for (k in 0 until 3) {
                    val v = (c[i + k].toInt() and 255).toDouble()
                    sum[r * 3 + k] += v
                    squares[r * 3 + k] += v * v
                }
            }
            count++
        }

        /** The map, learned from the frames counted. */
        fun finish(): LogoMap = finishInto(this@LogoMap)

        /**
         * A new map learned from the frames counted, this one left as it is: learned on another thread while this one
         * is in use, then put in its place.
         */
        fun snapshot(): LogoMap = finishInto(LogoMap(width, height, mask))

        private fun finishInto(target: LogoMap): LogoMap = with(target) {
            if (count < 2) return target
            val n = count.toDouble()
            val mean = DoubleArray(mask.size * 3)
            val spread = DoubleArray(mask.size * 3)
            for (r in region.indices) for (k in 0 until 3) {
                val m = sum[r * 3 + k] / n
                mean[region[r] * 3 + k] = m
                spread[region[r] * 3 + k] = (squares[r * 3 + k] / n - m * m).coerceAtLeast(0.0)
            }
            // The picture's mean and spread behind the box, grown in from round it.
            val behindMean = mean.copyOf()
            val behindSpread = spread.copyOf()
            val known = BooleanArray(mask.size) { !mask[it] }
            for (p in order) {
                val x = p % width
                val y = p / width
                var weight = 0.0
                val m = DoubleArray(3)
                val s = DoubleArray(3)
                for (dy in -1..1) for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val nx = x + dx
                    val ny = y + dy
                    if (nx !in 0 until width || ny !in 0 until height) continue
                    val q = ny * width + nx
                    if (!known[q]) continue
                    val wq = if (dx == 0 || dy == 0) 2.0 else 1.0
                    for (k in 0 until 3) {
                        m[k] += wq * behindMean[q * 3 + k]
                        s[k] += wq * behindSpread[q * 3 + k]
                    }
                    weight += wq
                }
                if (weight > 0) for (k in 0 until 3) {
                    behindMean[p * 3 + k] = m[k] / weight
                    behindSpread[p * 3 + k] = s[k] / weight
                }
                known[p] = true
            }
            // The compression's noise changes even an opaque logo's pixels: taken as what its most opaque pixels
            // change by, and taken off every pixel's spread before it is compared with the picture's.
            // A logo without an opaque core has none to tell it by: never more than a small share of the picture's own.
            val noise = DoubleArray(3) { k ->
                val spreads = order.map { spread[it * 3 + k] }.sorted()
                val behind = order.map { behindSpread[it * 3 + k] }.sorted()
                if (spreads.isEmpty()) {
                    0.0
                } else {
                    minOf(spreads[(spreads.size * NOISE_SHARE).toInt()], behind[behind.size / 2] * MOST_NOISE)
                }
            }
            for (p in order) for (k in 0 until 3) {
                spread[p * 3 + k] = (spread[p * 3 + k] - noise[k]).coerceAtLeast(0.0)
            }
            val t = FloatArray(mask.size * 3) { 1f }
            val a = FloatArray(mask.size * 3)
            for (p in order) {
                // Shared across the colours where one alone changes too little behind to tell.
                var allV = 0.0
                var allB = 0.0
                for (k in 0 until 3) {
                    allV += spread[p * 3 + k]
                    allB += behindSpread[p * 3 + k]
                }
                val shared = if (allB > 3 * MIN_VARIANCE) sqrt(allV / allB).coerceIn(0.0, 1.0) else 0.0
                var clear = true
                for (k in 0 until 3) {
                    val b = behindSpread[p * 3 + k]
                    val tk = if (b >= MIN_VARIANCE) sqrt(spread[p * 3 + k] / b).coerceIn(0.0, 1.0) else shared
                    t[p * 3 + k] = tk.toFloat()
                    if (tk < CLEAR) clear = false
                }
                for (k in 0 until 3) {
                    if (clear) {
                        t[p * 3 + k] = 1f
                        a[p * 3 + k] = 0f
                    } else {
                        a[p * 3 + k] = (mean[p * 3 + k] - t[p * 3 + k] * behindMean[p * 3 + k]).toFloat()
                    }
                }
            }
            through = t
            added = a
            // Along the logo's own hard edges the compression rings, and the figures there do not hold: painted.
            fun hardEdge(p: Int): Boolean {
                val x = p % width
                val y = p / width
                for ((dx, dy) in SIDES) {
                    val nx = x + dx
                    val ny = y + dy
                    if (nx !in 0 until width || ny !in 0 until height) continue
                    val q = ny * width + nx
                    for (k in 0 until 3) if (abs(a[p * 3 + k] - a[q * 3 + k]) >= HARD_EDGE) return true
                }
                return false
            }
            // For the blend into the picture around: the pixels changed, and which of their sides cross the logo's own
            // edges (what it adds or lets through steps there) — a step the picture shows there is the logo's.
            val changed = order.filter { p -> (0 until 3).any { t[p * 3 + it] < 1f } }
            blended = changed.toIntArray()
            settled = FloatArray(0)
            val slot = IntArray(mask.size) { -1 }
            for ((i, p) in changed.withIndex()) slot[p] = i
            neighbourPixel = IntArray(changed.size * 4) { -1 }
            neighbourIndex = IntArray(changed.size * 4) { -1 }
            for ((i, p) in changed.withIndex()) {
                for ((side, d) in SIDES.withIndex()) {
                    val nx = p % width + d.first
                    val ny = p / width + d.second
                    if (nx !in 0 until width || ny !in 0 until height) continue
                    val q = ny * width + nx
                    neighbourPixel[i * 4 + side] = q
                    neighbourIndex[i * 4 + side] = slot[q]
                }
            }
            cuts = ByteArray(mask.size)
            for (p in changed) {
                val x = p % width
                val y = p / width
                for ((side, d) in SIDES.withIndex()) {
                    val nx = x + d.first
                    val ny = y + d.second
                    if (nx !in 0 until width || ny !in 0 until height) continue
                    val q = ny * width + nx
                    val across = (0 until 3).any { k ->
                        abs(a[p * 3 + k] - a[q * 3 + k]) >= CUT_ADDED || abs(t[p * 3 + k] - t[q * 3 + k]) >= CUT_THROUGH
                    }
                    if (across) cuts[p] = (cuts[p].toInt() or (1 shl side)).toByte()
                }
            }
            val hard = BooleanArray(mask.size) { mask[it] && hardEdge(it) }
            painted = BooleanArray(mask.size) { p ->
                mask[p] && ((0 until 3).any { t[p * 3 + it] < COLOURED } || neighbours(p).any { hard[it] } || hard[p])
            }
            paintOrder = orderOf(painted)
            planned = null
            return target
        }
    }

    /**
     * [frame] with the logo taken out; a frame of another size is handed back as it is. [quick], for frames shown as
     * they come: the blend starts from where the last frame's settled and goes over the pixels a few times only
     * ([QUICK_BLENDING]), the painted ones evened out less ([QUICK_SMOOTHING]) — a film changes little from frame to
     * frame, so the blend catches up within a few. Its work pixel by pixel is shared out by [spread]: the rounds of
     * evening out and of blending go over the pixels as a checkerboard does — all of one colour, then all of the
     * other —, so each colour's pixels, depending only on the other's, are worked on side by side; however they are
     * shared out, the result is the same.
     */
    fun fill(frame: PrepareFrame, quick: Boolean = false, spread: Spread = Spread.ALONE): PrepareFrame {
        if (frame.width != width || frame.height != height) return frame
        // The pixels letting enough through recovered first, so what is grown in from them is the picture, not the logo.
        val out = grow(recovered(frame, spread), if (quick) QUICK_SMOOTHING else SMOOTHING, spread)
        lifted(frame, out, spread)
        blend(out, quick, spread)
        return PrepareFrame(frame.timeUs, width, height, out, frame.topFieldFirst)
    }

    /**
     * [out] — [frame] [recovered], its painted pixels grown in from round them — with the painted pixels that let some
     * of the picture through lifted by it, and the single pixels that threw off evened out.
     */
    private fun lifted(frame: PrepareFrame, out: ByteArray, spread: Spread) {
        val plan = plan()
        val pixels = plan.pixels
        spread.over(pixels.size) { from, to -> lift(frame, out, plan, from, to) }
        // Single pixels the subtraction threw off: each painted one it lifted the median of its neighbourhood (the ones
        // grown in alone are smooth already).
        val before = scratch(out.size) { before }.also { before = it }
        System.arraycopy(out, 0, before, 0, out.size)
        spread.over(pixels.size) { from, to -> evened(before, out, plan, from, to) }
    }

    private fun lift(frame: PrepareFrame, out: ByteArray, plan: Plan, from: Int, to: Int) {
        val pixels = plan.pixels
        val recovered = FloatArray(3)
        val grownIn = FloatArray(3)
        for (i in from until to) {
            val p = pixels[i]
            for (k in 0 until 3) {
                val v = frame.rgba[p * 4 + k].toInt() and 255
                recovered[k] = ((v - added[p * 3 + k]) * plan.inverse[i * 3 + k]).coerceIn(0f, 255f)
                grownIn[k] = (out[p * 4 + k].toInt() and 255).toFloat()
            }
            // Little coming through, the subtraction lifts the noise with it, colour worst (it is kept at half the
            // resolution): there only the brightness is taken from it, the colour from around.
            val lift = plan.lift[i] * (luma(recovered) - luma(grownIn))
            val colour = plan.colour[i]
            for (k in 0 until 3) {
                val v = (grownIn[k] + lift) * (1 - colour) + recovered[k] * colour
                out[p * 4 + k] = (v + 0.5f).toInt().coerceIn(0, 255).toByte()
            }
        }
    }

    private fun evened(before: ByteArray, out: ByteArray, plan: Plan, from: Int, to: Int) {
        val pixels = plan.pixels
        val near = IntArray(9)
        val row = width * 4
        for (i in from until to) {
            if (!plan.inner[i]) continue
            val p = pixels[i]
            for (k in 0 until 3) {
                val c = p * 4 + k
                near[0] = before[c - row - 4].toInt() and 255
                near[1] = before[c - row].toInt() and 255
                near[2] = before[c - row + 4].toInt() and 255
                near[3] = before[c - 4].toInt() and 255
                near[4] = before[c].toInt() and 255
                near[5] = before[c + 4].toInt() and 255
                near[6] = before[c + row - 4].toInt() and 255
                near[7] = before[c + row].toInt() and 255
                near[8] = before[c + row + 4].toInt() and 255
                out[c] = medianOf9(near).toByte()
            }
        }
    }

    /**
     * What [fill] works with, worked out once from what was learned. For [lifted]: the painted pixels some of the
     * picture comes through ([pixels]), for each its share of the lift and of the colour, 1 / how much comes through in
     * each colour, and whether it is clear of the box's border (for the median). For the rounds: the painted pixels
     * clear of the border ([evening]) and the blended ones ([blending], their places among them), each by colour of a
     * checkerboard; where each layer of the painted pixels grown in starts ([layers], [paintOrder]'s, its end last);
     * and for each blended pixel's four sides, where its neighbour's value is among the blended ([near], −1: not
     * among them), and the share each side has ([share]).
     */
    private class Plan(
        val pixels: IntArray,
        val lift: FloatArray,
        val colour: FloatArray,
        val inverse: FloatArray,
        val inner: BooleanArray,
        val evening: Array<IntArray>,
        val blending: Array<IntArray>,
        val layers: IntArray,
        val near: IntArray,
        val share: FloatArray,
    )

    private var planned: Plan? = null

    /** [pixels] parted by the colour of a checkerboard they fall on, as [at] places them. */
    private fun checkered(count: Int, at: (Int) -> Int): Array<IntArray> {
        val black = ArrayList<Int>()
        val white = ArrayList<Int>()
        for (i in 0 until count) {
            val p = at(i)
            if ((p % width + p / width) % 2 == 0) black += i else white += i
        }
        return arrayOf(black.toIntArray(), white.toIntArray())
    }

    private fun plan(): Plan = planned ?: run {
        val pixels = paintOrder.filter { p -> minOf(through[p * 3], through[p * 3 + 1], through[p * 3 + 2]) > OPAQUE }
        val least = FloatArray(pixels.size) { i ->
            val p = pixels[i]
            minOf(through[p * 3], through[p * 3 + 1], through[p * 3 + 2])
        }
        val inner = paintOrder.filter { p ->
            val x = p % width
            val y = p / width
            x > 0 && y > 0 && x < width - 1 && y < height - 1
        }
        Plan(
            pixels.toIntArray(),
            FloatArray(pixels.size) { smooth(least[it], OPAQUE, RECOVERED) },
            FloatArray(pixels.size) { smooth(least[it], RECOVERED, COLOURED) },
            FloatArray(pixels.size * 3) { 1f / through[pixels[it / 3] * 3 + it % 3].coerceAtLeast(OPAQUE) },
            BooleanArray(pixels.size) {
                val x = pixels[it] % width
                val y = pixels[it] / width
                x > 0 && y > 0 && x < width - 1 && y < height - 1
            },
            checkered(inner.size) { inner[it] }.map { side -> IntArray(side.size) { inner[side[it]] } }.toTypedArray(),
            checkered(blended.size) { blended[it] },
            layersOf(painted).second,
            IntArray(blended.size * 4) { e -> neighbourIndex[e].let { j -> if (j >= 0) j * 3 else -1 } },
            FloatArray(blended.size) { i ->
                val sides = (0 until 4).count { neighbourPixel[i * 4 + it] >= 0 }
                if (sides == 0) 0f else 1f / sides
            },
        ).also { planned = it }
    }

    /**
     * [frame]'s RGBA (a copy) with the logo subtracted where enough comes through — [fill]'s first step, what keeps the
     * picture's own detail —; the painted pixels ([isPainted]) and everything else as they are.
     */
    private fun recovered(frame: PrepareFrame, spread: Spread): ByteArray {
        val base = frame.rgba.copyOf()
        spread.over(order.size) { from, to ->
            for (i in from until to) {
                val p = order[i]
                if (painted[p]) continue
                for (k in 0 until 3) {
                    val t = through[p * 3 + k]
                    if (t >= 1f) continue
                    val v = frame.rgba[p * 4 + k].toInt() and 255
                    base[p * 4 + k] = (((v - added[p * 3 + k]) / t).coerceIn(0f, 255f) + 0.5f).toInt().toByte()
                }
            }
        }
        return base
    }

    /**
     * [out]'s changed pixels blended into the picture round them: the detail taken out is kept — each pixel's steps to
     * its neighbours — but where a side crosses the logo's own edges its step is dropped, and the whole is solved
     * against the picture round it (Poisson image editing: Pérez, Gangnet, Blake 2003, by successive over-relaxation).
     * What the logo leaves where it was measured a little off — its shape, a step along its edges — goes; the level
     * comes from the picture round it.
     */
    private fun blend(out: ByteArray, quick: Boolean, spread: Spread) {
        if (blended.isEmpty()) return
        val count = blended.size
        val guide = floats(count * 3) { guide }.also { guide = it }
        for ((i, p) in blended.withIndex()) {
            for (k in 0 until 3) guide[i * 3 + k] = (out[p * 4 + k].toInt() and 255).toFloat()
        }
        val previous = settled.takeIf { quick && it.size == count * 3 }
        val value = floats(count * 3) { value }.also { value = it }
        for (i in 0 until count * 3) value[i] = guide[i] + (previous?.get(i) ?: 0f)
        // Each pixel's four neighbours: inside (where in value) or outside, whose fixed value counts as it is, together
        // with every side's step kept — what does not change from round to round summed once, ahead of them.
        val plan = plan()
        val inside = neighbourIndex
        val near = plan.near
        val constant = floats(count * 3) { constant }.also { constant = it }
        constant.fill(0f)
        val share = plan.share
        spread.over(count) { from, to ->
            for (i in from until to) {
                for (side in 0 until 4) {
                    val e = i * 4 + side
                    val q = neighbourPixel[e]
                    if (q < 0) continue
                    val j = inside[e]
                    val cut = cuts[blended[i]].toInt() and (1 shl side) != 0
                    for (k in 0 until 3) {
                        val there = if (j >= 0) guide[j * 3 + k] else (out[q * 4 + k].toInt() and 255).toFloat()
                        constant[i * 3 + k] += (if (j < 0) there else 0f) + (if (cut) 0f else guide[i * 3 + k] - there)
                    }
                }
            }
        }
        val colours = plan.blending
        repeat((if (quick) QUICK_BLENDING else BLENDING) * 2) { half ->
            val colour = colours[half % 2]
            spread.over(colour.size) { from, to ->
                for (slot in from until to) {
                    val i = colour[slot]
                    val part = share[i]
                    if (part == 0f) continue
                    val a = near[i * 4]
                    val b = near[i * 4 + 1]
                    val c = near[i * 4 + 2]
                    val d = near[i * 4 + 3]
                    for (k in 0 until 3) {
                        var sum = constant[i * 3 + k]
                        if (a >= 0) sum += value[a + k]
                        if (b >= 0) sum += value[b + k]
                        if (c >= 0) sum += value[c + k]
                        if (d >= 0) sum += value[d + k]
                        val old = value[i * 3 + k]
                        value[i * 3 + k] = old + OVER_RELAXATION * (sum * part - old)
                    }
                }
            }
        }
        for ((i, p) in blended.withIndex()) {
            for (k in 0 until 3) out[p * 4 + k] = (value[i * 3 + k] + 0.5f).toInt().coerceIn(0, 255).toByte()
        }
        if (settled.size != count * 3) settled = FloatArray(count * 3)
        for (i in 0 until count * 3) settled[i] = value[i] - guide[i]
    }

    private fun smooth(x: Float, from: Float, to: Float): Float {
        val t = ((x - from) / (to - from)).coerceIn(0f, 1f)
        return t * t * (3 - 2 * t)
    }

    private fun luma(c: FloatArray) = 0.299f * c[0] + 0.587f * c[1] + 0.114f * c[2]

    /** [rgba] (taken over) with the painted pixels grown in from around them, then evened out [rounds] times. */
    private fun grow(rgba: ByteArray, rounds: Int, spread: Spread): ByteArray {
        val out = rgba
        val known = known?.takeIf { it.size == mask.size } ?: BooleanArray(mask.size).also { known = it }
        for (i in known.indices) known[i] = !painted[i]
        // Layer by layer from the known picture round them, each pixel of a layer from those known before it.
        val layers = plan().layers
        for (layer in 0 until layers.size - 1) {
            val start = layers[layer]
            spread.over(layers[layer + 1] - start) { from, to ->
                for (i in start + from until start + to) grownIn(out, known, paintOrder[i])
            }
            for (i in start until layers[layer + 1]) known[paintOrder[i]] = true
        }
        // Evened out — each the mean of the four beside it, over and over — so the colours round meet smoothly instead
        // of running in as streaks.
        val colours = plan().evening
        repeat(rounds * 2) { half ->
            val colour = colours[half % 2]
            spread.over(colour.size) { from, to ->
                for (c in from until to) {
                    val p = colour[c]
                    for (k in 0 until 3) {
                        val sum = (out[(p - 1) * 4 + k].toInt() and 255) + (out[(p + 1) * 4 + k].toInt() and 255) +
                            (out[(p - width) * 4 + k].toInt() and 255) + (out[(p + width) * 4 + k].toInt() and 255)
                        out[p * 4 + k] = ((sum + 2) / 4).toByte()
                    }
                }
            }
        }
        return out
    }

    /** Painted pixel [p] grown in: the weighted mean of its [known] neighbours in [out], those beside it counting double. */
    private fun grownIn(out: ByteArray, known: BooleanArray, p: Int) {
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
    }

    companion object {
        /** How often the painted pixels are evened out. */
        const val SMOOTHING = 40

        /** Letting this much through or more, a pixel's picture is recovered in full, colour and all… */
        const val COLOURED = 0.5f

        /** …this much or more, its brightness in full, its colour from around… */
        const val RECOVERED = 0.25f

        /** …and this little or less, it is painted from around. */
        const val OPAQUE = 0.08f

        /** A step in what the logo adds this big, between neighbours, is its hard edge. */
        const val HARD_EDGE = 25f

        private val SIDES = listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)

        /** A step this big in what the logo adds, between neighbours, is its edge, for the blend… */
        const val CUT_ADDED = 6f

        /** …and so is one this big in how much it lets through. */
        const val CUT_THROUGH = 0.08f

        /**
         * The median of [v]'s nine values (reordered): nineteen exchanges, Paeth's network as Devillard's opt_med9 has
         * it ("Fast median search: an ANSI C implementation", 1998) — what sorting them all would give, without it.
         */
        internal fun medianOf9(v: IntArray): Int {
            fun order(a: Int, b: Int) {
                if (v[a] > v[b]) {
                    val t = v[a]
                    v[a] = v[b]
                    v[b] = t
                }
            }
            order(1, 2); order(4, 5); order(7, 8); order(0, 1); order(3, 4); order(6, 7)
            order(1, 2); order(4, 5); order(7, 8); order(0, 3); order(5, 8); order(4, 7)
            order(3, 6); order(1, 4); order(2, 5); order(4, 7); order(4, 2); order(6, 4)
            order(4, 2)
            return v[4]
        }

        /** How often a frame shown as it comes goes over the painted pixels… */
        const val QUICK_SMOOTHING = 8

        /** …and the blend, starting from the last frame's. */
        const val QUICK_BLENDING = 6

        /** How often the blend goes over the pixels… */
        const val BLENDING = 120

        /** …and how far past each new value it goes, to settle sooner. */
        const val OVER_RELAXATION = 1.85f

        /** Letting this much through in every colour, a pixel is taken as untouched. */
        const val CLEAR = 0.92

        /** The share of the box's pixels, the least changing, whose change is the compression's noise alone. */
        const val NOISE_SHARE = 0.03

        /** The most the noise is taken as: this share of the picture's own spread. */
        const val MOST_NOISE = 0.02

        /** How far round the box the picture is measured, in pixels. */
        const val RING = 3

        /** The least spread (variance, in steps²) behind a pixel for how much comes through to be told. */
        const val MIN_VARIANCE = 25.0
    }
}
