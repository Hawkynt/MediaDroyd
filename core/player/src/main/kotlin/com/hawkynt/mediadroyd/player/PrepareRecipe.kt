package com.hawkynt.mediadroyd.player

/**
 * What of a video's picture is rendered ahead into a file (#456): the heavy networks too slow to run while it plays on
 * most devices — an upscaler on ncnn ([enlarger]: waifu2x, Real-CUGAN, RealSR, Real-ESRGAN) and a network making the
 * in-betweens ([interpolation]: RIFE, IFRNet, DAIN, XVFI, CAIN, FLAVR) — and the deinterlacing that has to come before
 * them ([deinterlace], each field a picture of its own where [fieldRate]). Everything else of the picture — colour,
 * sharpening, the light upscalers, the screen's own scaling — stays live on the stage ([remaining]).
 */
data class PrepareRecipe(
    /** The deinterlacing baked in: [PictureAdjustment.Deinterlace.OFF], BOB, BLEND or one with a temporal method. */
    val deinterlace: PictureAdjustment.Deinterlace,
    /** Both fields of each frame a picture of their own (with a temporal deinterlacer or BOB). */
    val fieldRate: Boolean,
    /** The in-between network, or [PictureAdjustment.Interpolation.OFF]. */
    val interpolation: PictureAdjustment.Interpolation,
    /** The upscaling network, or null. */
    val enlarger: NeuralEnlarging.Choice?,
    /** The network's share of the enlarged picture, the rest plain bilinear scaling (PictureAdjustment's strength). */
    val strength: Float = 1f,
) {
    /** How much larger the prepared picture is than the video's. */
    val scale: Int get() = enlarger?.scale ?: 1

    /** How many pictures the prepared file has for each of the video's frames. */
    val picturesPerFrame: Int
        get() = (if (fieldRate) 2 else 1) * (if (interpolation != PictureAdjustment.Interpolation.OFF) 2 else 1)

    /** How it is told apart from another recipe: part of the prepared file's name, so a changed picture renders anew. */
    val key: String
        get() = buildString {
            append("d=").append(deinterlace.name)
            if (fieldRate) append("+field")
            append(";i=").append(interpolation.name)
            append(";u=").append(enlarger?.key ?: "none")
            if (enlarger != null && strength < 1f) append("@").append((strength * 100).toInt())
        }

    /** As the gear names it: "RealSR, RIFE" and the like. */
    val label: String
        get() = listOfNotNull(
            deinterlace.takeIf { it != PictureAdjustment.Deinterlace.OFF }?.label,
            enlarger?.label,
            interpolation.takeIf { it != PictureAdjustment.Interpolation.OFF }?.label,
        ).joinToString(", ")

    /** [picture] as the stage still runs it over the prepared file: what is baked in taken out. */
    fun remaining(picture: PictureAdjustment): PictureAdjustment {
        var left = picture
        if (deinterlace != PictureAdjustment.Deinterlace.OFF) {
            left = left.copy(deinterlace = PictureAdjustment.Deinterlace.OFF, fieldRate = false)
        }
        if (interpolation != PictureAdjustment.Interpolation.OFF) {
            left = left.copy(interpolation = PictureAdjustment.Interpolation.OFF)
        }
        if (enlarger != null) {
            left = left.copy(
                upscaler = PictureAdjustment.Upscaler.STANDARD,
                upscalerModel = "",
                upscalerTta = false,
                upscalerStrength = 1f,
            )
        }
        return left
    }

    companion object {
        /** The deinterlacing a prepared picture can carry: those with a method of their own, Bob and Blend. */
        fun bakes(deinterlace: PictureAdjustment.Deinterlace): Boolean =
            deinterlace.method != null || deinterlace == PictureAdjustment.Deinterlace.BOB ||
                deinterlace == PictureAdjustment.Deinterlace.BLEND

        /**
         * The recipe for [picture]; null where nothing of it is heavy enough to render ahead, or where its deinterlacing
         * cannot be baked in ([why] tells).
         */
        fun of(picture: PictureAdjustment): PrepareRecipe? {
            if (why(picture) != null) return null
            val enlarger = NeuralEnlarging.choice(picture)?.takeIf { picture.upscales }
            val interpolation = picture.interpolation.takeIf { it.isNeural } ?: PictureAdjustment.Interpolation.OFF
            val deinterlace = picture.deinterlace.takeIf { bakes(it) } ?: PictureAdjustment.Deinterlace.OFF
            val fieldRate = deinterlace != PictureAdjustment.Deinterlace.BLEND &&
                deinterlace != PictureAdjustment.Deinterlace.OFF && picture.fieldRate
            return PrepareRecipe(deinterlace, fieldRate, interpolation, enlarger, picture.upscalerStrength.coerceIn(0f, 1f))
        }

        /** Why [picture] cannot be prepared, as the gear says it; null where it can. */
        fun why(picture: PictureAdjustment): String? {
            val heavy = (NeuralEnlarging.choice(picture) != null && picture.upscales) || picture.interpolation.isNeural
            if (!heavy) return "Only a neural upscaler or neural smooth motion is worth preparing ahead."
            val d = picture.deinterlace
            if (d != PictureAdjustment.Deinterlace.OFF && !bakes(d)) {
                return "${d.label} deinterlacing runs only while playing; choose YADIF, BWDIF, Bob or Blend to prepare."
            }
            return null
        }
    }
}
