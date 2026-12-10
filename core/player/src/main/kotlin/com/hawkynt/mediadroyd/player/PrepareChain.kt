package com.hawkynt.mediadroyd.player

import java.nio.ByteBuffer

/**
 * One picture on its way through a preparation (#456): [width] × [height] RGBA bytes, rows from the top, shown from
 * [timeUs] on (the video's own clock); [topFieldFirst] where it is interlaced, which field came first.
 */
class PrepareFrame(
    val timeUs: Long,
    val width: Int,
    val height: Int,
    val rgba: ByteArray,
    val topFieldFirst: Boolean = true,
) {
    init {
        require(rgba.size >= width * height * 4) { "$width × $height needs ${width * height * 4} bytes" }
    }

    /** As a direct buffer, for the networks' native side. */
    fun direct(): ByteBuffer = ByteBuffer.allocateDirect(width * height * 4).put(rgba, 0, width * height * 4)
        .also { it.rewind() }

    companion object {
        /** A network's RGB answer ([rgb], [width] × [height]) as a frame at [timeUs]. */
        fun fromRgb(timeUs: Long, width: Int, height: Int, rgb: ByteBuffer): PrepareFrame {
            val out = ByteArray(width * height * 4)
            val src = rgb.duplicate().also { it.rewind() }
            for (i in 0 until width * height) {
                out[i * 4] = src.get()
                out[i * 4 + 1] = src.get()
                out[i * 4 + 2] = src.get()
                out[i * 4 + 3] = -1
            }
            return PrepareFrame(timeUs, width, height, out)
        }
    }
}

/**
 * The networks a preparation runs, on the platform's GPU or CPU: [enlarge] a frame by the recipe's scale, [between]
 * the in-between of two frames at [timeUs]. Null where the network failed.
 */
interface PrepareSteps {
    fun enlarge(frame: PrepareFrame): PrepareFrame?

    fun between(earlier: PrepareFrame, later: PrepareFrame, timeUs: Long): PrepareFrame?
}

/** A network failed on a frame: the preparation stops there and says so. */
class PrepareFailed(message: String) : Exception(message)

/**
 * A [recipe] run over a video's frames as they are decoded, in order: each [push]ed frame deinterlaced (the temporal
 * methods with Deinterlacer, the CPU reference the stage's passes are held to; Bob and Blend by their lines), the
 * in-between made by the network between each picture and the next, then each picture enlarged (blended with plain
 * bilinear scaling where the recipe's strength is under 1) — and handed to [emit]. A deinterlaced frame waits for the
 * next one, an in-between for the picture after it; [finish] lets the last ones out.
 */
class PrepareChain(
    private val recipe: PrepareRecipe,
    private val steps: PrepareSteps,
    private val emit: (PrepareFrame) -> Unit,
) {
    private var prev: PrepareFrame? = null
    private var cur: PrepareFrame? = null
    private var lastDurationUs = 0L
    private var pending: PrepareFrame? = null

    /** The next decoded frame. */
    fun push(frame: PrepareFrame) {
        if (recipe.deinterlace == PictureAdjustment.Deinterlace.OFF) {
            interpolate(frame)
            return
        }
        val current = cur
        if (current != null) deinterlaced(prev ?: current, current, frame)
        prev = current
        cur = frame
    }

    /** The end of the frames: whatever still waits goes out. */
    fun finish() {
        cur?.let { deinterlaced(prev ?: it, it, it) }
        prev = null
        cur = null
        pending?.let { enlarge(it) }
        pending = null
    }

    /** Forgets what waits, for a fresh start elsewhere in the video. */
    fun reset() {
        prev = null
        cur = null
        pending = null
        lastDurationUs = 0L
    }

    private fun deinterlaced(before: PrepareFrame, frame: PrepareFrame, after: PrepareFrame) {
        val duration = (after.timeUs - frame.timeUs).takeIf { it > 0 } ?: lastDurationUs
        lastDurationUs = duration
        interpolate(field(before, frame, after, second = false, frame.timeUs))
        if (recipe.fieldRate) interpolate(field(before, frame, after, second = true, frame.timeUs + duration / 2))
    }

    private fun field(before: PrepareFrame, frame: PrepareFrame, after: PrepareFrame, second: Boolean, timeUs: Long) =
        PrepareFrame(timeUs, frame.width, frame.height, deinterlace(before, frame, after, second), frame.topFieldFirst)

    private fun deinterlace(before: PrepareFrame, frame: PrepareFrame, after: PrepareFrame, second: Boolean): ByteArray {
        val w = frame.width
        val h = frame.height
        val method = recipe.deinterlace.method
        val out = frame.rgba.copyOf()
        val parity = Deinterlacer.rebuiltParity(second, frame.topFieldFirst)
        for (c in 0 until 3) {
            if (method != null) {
                val plane = Deinterlacer.deinterlace(
                    method, before.plane(c), frame.plane(c), after.plane(c), second, frame.topFieldFirst,
                )
                for (i in 0 until w * h) out[i * 4 + c] = plane.pixels[i].toByte()
                continue
            }
            for (y in 0 until h) {
                val rebuilt = (y xor parity) and 1 != 0
                if (recipe.deinterlace == PictureAdjustment.Deinterlace.BOB && !rebuilt) continue
                val up = (if (y > 0) y - 1 else y + 1).coerceIn(0, h - 1)
                val down = (if (y < h - 1) y + 1 else y - 1).coerceIn(0, h - 1)
                for (x in 0 until w) {
                    val a = frame.rgba[(up * w + x) * 4 + c].toInt() and 0xFF
                    val b = frame.rgba[(down * w + x) * 4 + c].toInt() and 0xFF
                    val m = frame.rgba[(y * w + x) * 4 + c].toInt() and 0xFF
                    out[(y * w + x) * 4 + c] = if (recipe.deinterlace == PictureAdjustment.Deinterlace.BOB) {
                        ((a + b + 1) / 2).toByte()
                    } else {
                        ((a + 2 * m + b + 2) / 4).toByte()
                    }
                }
            }
        }
        return out
    }

    private fun interpolate(frame: PrepareFrame) {
        if (recipe.interpolation == PictureAdjustment.Interpolation.OFF) {
            enlarge(frame)
            return
        }
        val earlier = pending
        pending = frame
        if (earlier == null) return
        enlarge(earlier)
        val middle = earlier.timeUs + (frame.timeUs - earlier.timeUs) / 2
        enlarge(
            steps.between(earlier, frame, middle)
                ?: throw PrepareFailed("${recipe.interpolation.label} failed at ${middle / 1000} ms"),
        )
    }

    private fun enlarge(frame: PrepareFrame) {
        if (recipe.enlarger == null) {
            emit(frame)
            return
        }
        val big = steps.enlarge(frame)
            ?: throw PrepareFailed("${recipe.enlarger.label} failed at ${frame.timeUs / 1000} ms")
        emit(if (recipe.strength >= 1f) big else blend(big, bilinear(frame, big.width, big.height), recipe.strength))
    }

    private fun PrepareFrame.plane(channel: Int) =
        Deinterlacer.Plane(width, height, IntArray(width * height) { rgba[it * 4 + channel].toInt() and 0xFF })

    companion object {
        /** [frame] scaled to [width] × [height] by bilinear interpolation, pixel centres aligned. */
        fun bilinear(frame: PrepareFrame, width: Int, height: Int): PrepareFrame {
            val out = ByteArray(width * height * 4)
            val sx = frame.width.toFloat() / width
            val sy = frame.height.toFloat() / height
            for (y in 0 until height) {
                val fy = ((y + 0.5f) * sy - 0.5f).coerceIn(0f, (frame.height - 1).toFloat())
                val y0 = fy.toInt()
                val y1 = minOf(y0 + 1, frame.height - 1)
                val wy = fy - y0
                for (x in 0 until width) {
                    val fx = ((x + 0.5f) * sx - 0.5f).coerceIn(0f, (frame.width - 1).toFloat())
                    val x0 = fx.toInt()
                    val x1 = minOf(x0 + 1, frame.width - 1)
                    val wx = fx - x0
                    for (c in 0 until 4) {
                        fun at(px: Int, py: Int) = frame.rgba[(py * frame.width + px) * 4 + c].toInt() and 0xFF
                        val top = at(x0, y0) * (1 - wx) + at(x1, y0) * wx
                        val bottom = at(x0, y1) * (1 - wx) + at(x1, y1) * wx
                        out[(y * width + x) * 4 + c] = (top * (1 - wy) + bottom * wy + 0.5f).toInt().toByte()
                    }
                }
            }
            return PrepareFrame(frame.timeUs, width, height, out, frame.topFieldFirst)
        }

        /** [share] of [a] and the rest of [b], pixel by pixel. */
        fun blend(a: PrepareFrame, b: PrepareFrame, share: Float): PrepareFrame {
            val out = ByteArray(a.rgba.size)
            for (i in out.indices) {
                val v = (a.rgba[i].toInt() and 0xFF) * share + (b.rgba[i].toInt() and 0xFF) * (1 - share)
                out[i] = (v + 0.5f).toInt().coerceIn(0, 255).toByte()
            }
            return PrepareFrame(a.timeUs, a.width, a.height, out, a.topFieldFirst)
        }
    }
}
