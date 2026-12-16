package com.hawkynt.mediadroyd.player

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor

/**
 * A station logo found and taken out while a film plays (the player's Station logo, Auto) — LogoFinder and LogoMap as
 * the batch converter has them, fed as the film goes. The film is cut into parts of [partUs]; a reader skimming ahead
 * of the playing ([wanted] says which part next: the one playing, then the one after it) hands each part's frames
 * spread over it to [scouted], which finds its logo there — in copies at most [FIND_WIDTH] wide ([shrunk]), so a 4K
 * film's thirty frames take no more memory than a DVD's. From then on only the logo's corner of each picture played is
 * worked on — its [regionAt], the logo and a [MARGIN] round it —, so a picture's size costs nothing and a platform
 * whose pictures live on the graphics chip reads back that corner alone ([processRegion]); [process] does the same on a
 * whole picture. What the logo looks like — its colours and how much it lets through — is learned from the pictures
 * played alone, decoded as they are shown: every [sampleEvery]th teaches it, learned anew every [refreshEvery] of them,
 * on [learnOn] — a thread of its own keeps it off the one the pictures are drawn on —, the map learned anew taking the
 * old one's place when it is done. Until the first is, a few seconds into a part, the logo's box is painted over from
 * round it. A picture of a part not looked at yet, of a part without a logo, or of another size than the part was
 * looked at for passes as it is.
 */
class LiveLogos(
    private val partUs: Long = PART_US,
    private val sampleEvery: Int = SAMPLE_EVERY,
    private val refreshEvery: Int = REFRESH_EVERY,
    private val learnOn: Executor = Executor { it.run() },
) {
    private class Part(
        val width: Int,
        val height: Int,
        val region: PictureCrop?,
        @Volatile var map: LogoMap?,
        val learner: LogoMap.Learner?,
        @Volatile var learned: Int,
    ) {
        var seen = 0
        var sinceRefresh = 0
    }

    private val parts = ConcurrentHashMap<Long, Part>()

    private fun startOf(timeUs: Long) = timeUs.coerceAtLeast(0) / partUs * partUs

    /** The start of the part to look at next for a film playing at [positionUs]; null while both are looked at. */
    fun wanted(positionUs: Long): Long? {
        val playing = startOf(positionUs)
        return listOf(playing, playing + partUs).firstOrNull { !parts.containsKey(it) }
    }

    /**
     * The part starting at [fromUs] looked at: [samples], frames spread over it — the pictures played, [width] ×
     * [height], or copies of them shrunk to any smaller size of the same shape.
     */
    fun scouted(fromUs: Long, samples: List<PrepareFrame>, width: Int, height: Int) {
        val found = LogoFinder.find(samples)
        if (found == null) {
            parts[fromUs] = Part(width, height, null, null, null, 0)
            return
        }
        val mask = enlarged(found, width, height)
        val region = regionOf(mask, width, height)
        val cut = BooleanArray(region.width * region.height) { i ->
            mask[(region.top + i / region.width) * width + region.left + i % region.width]
        }
        val learner = LogoMap(region.width, region.height, cut).learner()
        val standIn = LogoMap(region.width, region.height, cut).paintedOver()
        parts[fromUs] = Part(width, height, region, standIn, learner, 0)
    }

    /** [found]'s logo where it is in a [width] × [height] picture: grown by a pixel of [found]'s at each side. */
    private fun enlarged(found: LogoMap, width: Int, height: Int): BooleanArray {
        if (found.width == width && found.height == height) return found.mask
        val grow = (width + found.width - 1) / found.width
        val out = BooleanArray(width * height)
        for (y in 0 until height) for (x in 0 until width) {
            val sx = (x.toLong() * found.width / width).toInt()
            val sy = (y.toLong() * found.height / height).toInt()
            if (!found.mask[sy * found.width + sx]) continue
            for (dy in -grow..grow) for (dx in -grow..grow) {
                val nx = x + dx
                val ny = y + dy
                if (nx in 0 until width && ny in 0 until height) out[ny * width + nx] = true
            }
        }
        return out
    }

    /** [mask]'s logo and a [MARGIN] round it, within the [width] × [height] picture. */
    private fun regionOf(mask: BooleanArray, width: Int, height: Int): PictureCrop {
        var left = width
        var top = height
        var right = -1
        var bottom = -1
        for (p in mask.indices) if (mask[p]) {
            val x = p % width
            val y = p / width
            left = minOf(left, x)
            right = maxOf(right, x)
            top = minOf(top, y)
            bottom = maxOf(bottom, y)
        }
        val l = (left - MARGIN).coerceAtLeast(0)
        val t = (top - MARGIN).coerceAtLeast(0)
        val r = (right + MARGIN).coerceAtMost(width - 1)
        val b = (bottom + MARGIN).coerceAtMost(height - 1)
        return PictureCrop(l, t, r - l + 1, b - t + 1)
    }

    /** How many frames the part starting at [fromUs] has learned its logo from (0: none). */
    fun learned(fromUs: Long): Int = parts[fromUs]?.learned ?: 0

    /** The corner of a [width] × [height] picture at [timeUs] to work on; null: nothing to take out there. */
    fun regionAt(timeUs: Long, width: Int, height: Int): PictureCrop? {
        val part = parts[startOf(timeUs)] ?: return null
        if (part.width != width || part.height != height) return null
        return part.region
    }

    /**
     * [region] — the corner [regionAt] gave for its time, cut out of the picture — with the logo taken out; else
     * [region] itself.
     */
    fun processRegion(region: PrepareFrame): PrepareFrame {
        val part = parts[startOf(region.timeUs)] ?: return region
        val map = part.map ?: return region
        if (region.width != map.width || region.height != map.height) return region
        val learner = part.learner
        if (learner != null && part.seen++ % sampleEvery == 0) {
            val relearn = ++part.sinceRefresh >= refreshEvery
            if (relearn) part.sinceRefresh = 0
            learnOn.execute {
                learner.add(region)
                part.learned++
                if (relearn) part.map = learner.snapshot()
            }
        }
        return map.fill(region, quick = true)
    }

    /** [frame] with its part's logo taken out, where its part has one; else [frame] itself. */
    fun process(frame: PrepareFrame): PrepareFrame {
        val region = regionAt(frame.timeUs, frame.width, frame.height) ?: return frame
        val done = processRegion(cropped(frame, region))
        val out = frame.rgba.copyOf()
        for (y in 0 until region.height) {
            System.arraycopy(
                done.rgba, y * region.width * 4, out, ((region.top + y) * frame.width + region.left) * 4,
                region.width * 4,
            )
        }
        return PrepareFrame(frame.timeUs, frame.width, frame.height, out, frame.topFieldFirst)
    }

    /** Everything looked at forgotten: another film, or the same from elsewhere after its logo changed. */
    fun clear() = parts.clear()

    companion object {
        /** A part of the film, looked at on its own: three minutes. */
        const val PART_US = 180_000_000L

        /** Every this many pictures played, one teaches the logo — about five a second… */
        const val SAMPLE_EVERY = 5

        /** …and every this many of them, it is learned anew: every four seconds or so. */
        const val REFRESH_EVERY = 20

        /** How wide the frames a logo is found in are at most ([shrunk]). */
        const val FIND_WIDTH = 720

        /** The picture round the logo worked on with it: where it is grown in and blended from. */
        const val MARGIN = 12

        /**
         * [frame] shrunk to at most [maxWidth] wide, its shape kept: each new pixel the mean of the square of old ones it
         * stands for; [frame] itself where it is no wider.
         */
        fun shrunk(frame: PrepareFrame, maxWidth: Int): PrepareFrame {
            val by = (frame.width + maxWidth - 1) / maxWidth
            if (by <= 1) return frame
            val w = frame.width / by
            val h = frame.height / by
            val out = ByteArray(w * h * 4)
            val area = by * by
            for (y in 0 until h) for (x in 0 until w) for (k in 0 until 4) {
                var sum = 0
                for (dy in 0 until by) for (dx in 0 until by) {
                    sum += frame.rgba[((y * by + dy) * frame.width + x * by + dx) * 4 + k].toInt() and 255
                }
                out[(y * w + x) * 4 + k] = ((sum + area / 2) / area).toByte()
            }
            return PrepareFrame(frame.timeUs, w, h, out, frame.topFieldFirst)
        }

        /** [frame]'s [region], as a frame of its own. */
        fun cropped(frame: PrepareFrame, region: PictureCrop): PrepareFrame {
            val out = ByteArray(region.width * region.height * 4)
            for (y in 0 until region.height) {
                System.arraycopy(
                    frame.rgba, ((region.top + y) * frame.width + region.left) * 4, out, y * region.width * 4,
                    region.width * 4,
                )
            }
            return PrepareFrame(frame.timeUs, region.width, region.height, out, frame.topFieldFirst)
        }
    }
}
