package com.hawkynt.mediadroyd.player

import java.nio.ByteBuffer
import kotlin.math.roundToInt

/**
 * The conversions a preparation (#456) needs where the platform's decoder and encoder speak Y'CbCr 4:2:0 and the
 * networks RGBA: video range (16–235, 16–240), BT.709's weights for HD pictures and BT.601's below, as YuvMatrix has
 * them for the stage.
 */
object PrepareColour {

    /** Whether a picture of [height] lines is HD, coded with BT.709 rather than BT.601. */
    fun hd(height: Int): Boolean = height > 576

    private fun weights(hd: Boolean): Pair<Float, Float> = if (hd) 0.2126f to 0.0722f else 0.299f to 0.114f

    /**
     * A 4:2:0 picture's planes as RGBA bytes: [y] with [yRowStride], [u] and [v] at half the size with
     * [uvRowStride] and [uvPixelStride] (1 planar, 2 interleaved), read from each buffer's start.
     */
    fun toRgba(
        width: Int,
        height: Int,
        y: ByteBuffer,
        yRowStride: Int,
        u: ByteBuffer,
        v: ByteBuffer,
        uvRowStride: Int,
        uvPixelStride: Int,
        hd: Boolean = hd(height),
    ): ByteArray {
        val (kr, kb) = weights(hd)
        val kg = 1f - kr - kb
        val crR = 2f * (1f - kr)
        val cbB = 2f * (1f - kb)
        val cbG = cbB * kb / kg
        val crG = crR * kr / kg
        val out = ByteArray(width * height * 4)
        for (row in 0 until height) {
            for (col in 0 until width) {
                val yy = ((y.get(row * yRowStride + col).toInt() and 0xFF) - 16) * (255f / 219f)
                val c = (row / 2) * uvRowStride + (col / 2) * uvPixelStride
                val cb = ((u.get(c).toInt() and 0xFF) - 128) * (255f / 224f)
                val cr = ((v.get(c).toInt() and 0xFF) - 128) * (255f / 224f)
                val o = (row * width + col) * 4
                out[o] = clamp(yy + crR * cr)
                out[o + 1] = clamp(yy - cbG * cb - crG * cr)
                out[o + 2] = clamp(yy + cbB * cb)
                out[o + 3] = -1
            }
        }
        return out
    }

    /**
     * RGBA bytes as a 4:2:0 picture: the Y plane ([width] × [height]), then U and V at half the size (rounded up),
     * each colour sample the average of the 2 × 2 pixels it covers.
     */
    fun toI420(rgba: ByteArray, width: Int, height: Int, hd: Boolean = hd(height)): ByteArray {
        val (kr, kb) = weights(hd)
        val kg = 1f - kr - kb
        val cw = (width + 1) / 2
        val ch = (height + 1) / 2
        val out = ByteArray(width * height + 2 * cw * ch)
        for (i in 0 until width * height) {
            val r = rgba[i * 4].toInt() and 0xFF
            val g = rgba[i * 4 + 1].toInt() and 0xFF
            val b = rgba[i * 4 + 2].toInt() and 0xFF
            out[i] = (16f + 219f / 255f * (kr * r + kg * g + kb * b)).roundToInt().coerceIn(0, 255).toByte()
        }
        for (cy in 0 until ch) {
            for (cx in 0 until cw) {
                var r = 0f
                var g = 0f
                var b = 0f
                var n = 0
                for (dy in 0..1) for (dx in 0..1) {
                    val x = cx * 2 + dx
                    val yy = cy * 2 + dy
                    if (x >= width || yy >= height) continue
                    val o = (yy * width + x) * 4
                    r += rgba[o].toInt() and 0xFF
                    g += rgba[o + 1].toInt() and 0xFF
                    b += rgba[o + 2].toInt() and 0xFF
                    n++
                }
                r /= n
                g /= n
                b /= n
                val luma = kr * r + kg * g + kb * b
                val cb = (b - luma) / (2f * (1f - kb))
                val cr = (r - luma) / (2f * (1f - kr))
                out[width * height + cy * cw + cx] = (128f + 224f / 255f * cb).roundToInt().coerceIn(0, 255).toByte()
                out[width * height + cw * ch + cy * cw + cx] =
                    (128f + 224f / 255f * cr).roundToInt().coerceIn(0, 255).toByte()
            }
        }
        return out
    }

    private fun clamp(v: Float): Byte = v.roundToInt().coerceIn(0, 255).toByte()
}
