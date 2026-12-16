package com.hawkynt.mediadroyd.player

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow

/**
 * A video's levels and colour measured from a handful of its frames and set right (the batch converter's
 * auto-correct): a washed-out picture stretched towards the whole range, a dark one's middle lifted, a colour cast
 * turned back to neutral — each step gentle and bounded, and spelt in the picture's own sliders (brightness, contrast,
 * gamma, temperature, tint), so the stage's last pass runs it as it runs a hand-set picture.
 *
 * Levels: the darkest and lightest half percent of the luma (Rec. 709 weights) are the picture's black and white; the
 * span between them is stretched by up to [MOST_CONTRAST], the room left shared out below and above as the picture had
 * it (a picture with true blacks keeps them). A middle (the mean, once stretched) below [DARK_MIDDLE] is lifted to it
 * by gamma, one above [LIGHT_MIDDLE] lowered to it, by at most [MOST_GAMMA] either way. Colour: the grey world — the
 * mean of the mid-tones (neither near black nor near white) is taken for a grey, and the temperature and tint found
 * whose white balance (ColourBalance.whiteMatrix) brings it nearest neutral; of that, [CAST_SHARE] is applied, the
 * temperature moved by at most [MOST_KELVIN] and the tint by [MOST_TINT]. Cartoons and night scenes are coloured on
 * purpose, and the grey world takes a warm-lit scene for a cast: tried on 80s cartoons, the whole correction turned
 * a fire-lit cell cold and orange hair salmon, so only part of it is taken.
 */
object AutoColour {
    /** The correction found: the sliders it sets, left as they are where [None]. */
    data class Correction(
        val brightness: Float = 0f,
        val contrast: Float = 1f,
        val gamma: Float = 1f,
        val temperature: Float = ColourBalance.D65_KELVIN,
        val tint: Float = 0f,
    ) {
        /** [picture] with this correction's sliders. */
        fun applyTo(picture: PictureAdjustment): PictureAdjustment =
            picture.copy(brightness = brightness, contrast = contrast, gamma = gamma, temperature = temperature, tint = tint)

        companion object {
            /** Nothing to set right. */
            val None = Correction()
        }
    }

    /** The most a picture's span is stretched. */
    const val MOST_CONTRAST = 1.6f

    /** The most gamma lifts a dark middle (and its inverse, lowers a light one). */
    const val MOST_GAMMA = 1.25f

    /** The share of the grey world's correction taken. */
    const val CAST_SHARE = 0.5f

    /** The most the temperature is moved from D65, in kelvin. */
    const val MOST_KELVIN = 1500f

    /** The most the tint is moved. */
    const val MOST_TINT = 0.3f

    /** A middle darker than this is lifted to it: only a truly dark picture; a night scene is meant to be dark. */
    const val DARK_MIDDLE = 0.3f

    /** A middle lighter than this is lowered to it. */
    const val LIGHT_MIDDLE = 0.6f

    /** The share of the pixels cut off at either end before the black and white are read. */
    private const val CLIP = 0.005

    /** Frames whose lightest is darker than this are black: nothing to measure. */
    private const val BLACK = 16 / 255f

    /** The mid-tones the grey world is taken from. */
    private const val MID_LOW = 0.1f
    private const val MID_HIGH = 0.9f

    /** The pixels read: every this many in each direction. */
    private const val STRIDE = 2

    /** The correction [frames] ask for; [Correction.None] where they are black or none are given. */
    fun measure(frames: List<PrepareFrame>): Correction {
        val histogram = LongArray(256)
        val mid = DoubleArray(3)
        var midCount = 0L
        for (frame in frames) {
            for (y in 0 until frame.height step STRIDE) for (x in 0 until frame.width step STRIDE) {
                val i = (y * frame.width + x) * 4
                val r = (frame.rgba[i].toInt() and 0xFF) / 255f
                val g = (frame.rgba[i + 1].toInt() and 0xFF) / 255f
                val b = (frame.rgba[i + 2].toInt() and 0xFF) / 255f
                val luma = KR * r + KG * g + KB * b
                histogram[(luma * 255).toInt().coerceIn(0, 255)]++
                if (luma in MID_LOW..MID_HIGH) {
                    mid[0] += r.toDouble().pow(GAMMA)
                    mid[1] += g.toDouble().pow(GAMMA)
                    mid[2] += b.toDouble().pow(GAMMA)
                    midCount++
                }
            }
        }
        val total = histogram.sum()
        if (total == 0L) return Correction.None
        val low = percentile(histogram, total, CLIP)
        val high = percentile(histogram, total, 1 - CLIP)
        if (high < BLACK) return Correction.None

        // Levels: the span stretched, the room left shared out as the picture had it.
        val span = (high - low).coerceAtLeast(1e-3f)
        val contrast = (1f / span).coerceIn(1f, MOST_CONTRAST)
        val room = (1f - span * contrast).coerceAtLeast(0f)
        val below = low
        val above = 1f - high
        val outLow = if (below + above <= 0f) 0f else room * below / (below + above)
        val shift = outLow - (low - 0.5f) * contrast - 0.5f

        // The middle once stretched, lifted or lowered by gamma.
        var sum = 0.0
        for (v in 0 until 256) {
            sum += histogram[v] * (((v / 255f) - 0.5f) * contrast + 0.5f + shift).coerceIn(0f, 1f)
        }
        val middle = (sum / total).toFloat().coerceIn(1e-3f, 1f - 1e-3f)
        val gamma = when {
            middle < DARK_MIDDLE -> ln(middle) / ln(DARK_MIDDLE)
            middle > LIGHT_MIDDLE -> ln(middle) / ln(LIGHT_MIDDLE)
            else -> 1f
        }.coerceIn(1f / MOST_GAMMA, MOST_GAMMA)

        val (found, foundTint) = if (midCount == 0L) {
            ColourBalance.D65_KELVIN to 0f
        } else {
            neutral(DoubleArray(3) { mid[it] / midCount })
        }
        val d65 = ColourBalance.D65_KELVIN
        val temperature = d65 + ((found - d65) * CAST_SHARE).coerceIn(-MOST_KELVIN, MOST_KELVIN)
        val tint = (foundTint * CAST_SHARE).coerceIn(-MOST_TINT, MOST_TINT)
        return Correction(
            brightness = (shift * 255f / PictureAdjustment.BRIGHTNESS_SPAN).coerceIn(-1f, 1f),
            contrast = contrast,
            gamma = gamma,
            temperature = temperature,
            tint = tint,
        )
    }

    /** The level (0..1) below which [share] of the [total] pixels in [histogram] lie. */
    private fun percentile(histogram: LongArray, total: Long, share: Double): Float {
        val wanted = (total * share).toLong()
        var seen = 0L
        for (v in 0 until 256) {
            seen += histogram[v]
            if (seen > wanted) return v / 255f
        }
        return 1f
    }

    /**
     * The temperature and tint whose white balance brings [grey] (linear BT.709 RGB) nearest neutral: a search over
     * the slider's whole reach, D65 untinted where nothing beats it.
     */
    private fun neutral(grey: DoubleArray): Pair<Float, Float> {
        var best = ColourBalance.D65_KELVIN to 0f
        var bestCast = cast(grey, ColourBalance.whiteMatrix(best.first, best.second))
        var kelvin = ColourBalance.MIN_KELVIN
        while (kelvin <= ColourBalance.MAX_KELVIN) {
            var tint = -1f
            while (tint <= 1.0001f) {
                val c = cast(grey, ColourBalance.whiteMatrix(kelvin, tint))
                if (c < bestCast - CAST_GAIN) {
                    bestCast = c
                    best = kelvin to tint
                }
                tint += TINT_STEP
            }
            kelvin += KELVIN_STEP
        }
        return best.first to (if (abs(best.second) < TINT_STEP / 2) 0f else best.second)
    }

    /** How far from grey [colour] is once through [matrix]: its channels' spread over their mean. */
    private fun cast(colour: DoubleArray, matrix: FloatArray): Double {
        val out = DoubleArray(3) { r -> matrix[r * 3] * colour[0] + matrix[r * 3 + 1] * colour[1] + matrix[r * 3 + 2] * colour[2] }
        val mean = out.average()
        return if (mean <= 0) Double.MAX_VALUE else (out.max() - out.min()) / mean
    }

    private const val KELVIN_STEP = 50f
    private const val TINT_STEP = 0.05f

    /** What a step away from D65 has to win to be taken: a grey world that is grey stays as it is. */
    private const val CAST_GAIN = 1e-3

    /** BT.1886's gamma, as the stage's white balance takes the picture to light (adjust.frag). */
    private const val GAMMA = 2.4

    private const val KR = 0.2126f
    private const val KG = 0.7152f
    private const val KB = 0.0722f
}
