package com.hawkynt.mediadroyd.engine.desktop

import com.hawkynt.mediadroyd.player.FasterUnit
import com.hawkynt.mediadroyd.player.PictureAdjustment
import com.hawkynt.mediadroyd.player.PrepareFrame
import com.hawkynt.mediadroyd.player.PrepareRecipe
import com.hawkynt.mediadroyd.player.PrepareStepsHandle

/**
 * The networks of a preparation (#456) or a batch conversion on the desktop: the recipe's upscaler and in-between
 * network on ncnn ([DesktopNeural]), each opened on the graphics card and on the processor where it runs on both, and
 * the first frame run on both to keep the faster (FasterUnit) — an integrated graphics chip can be slower than the
 * processor. Opened and run on the thread that renders.
 */
class NeuralPrepareSteps private constructor(
    private val enlarger: FasterUnit<DesktopNeural.Enlarger>?,
    private val interpolator: FasterUnit<DesktopNeural.Interpolator>?,
) : PrepareStepsHandle {

    override fun enlarge(frame: PrepareFrame): PrepareFrame? {
        val units = enlarger ?: return frame
        return units.run { net ->
            net.run(frame.direct(), frame.width, frame.height)?.let { rgb ->
                PrepareFrame.fromRgb(frame.timeUs, frame.width * net.scale, frame.height * net.scale, rgb)
            }
        }
    }

    override fun between(earlier: PrepareFrame, later: PrepareFrame, timeUs: Long): PrepareFrame? {
        val units = interpolator ?: return earlier
        return units.run { net ->
            net.run(earlier.direct(), later.direct(), earlier.width, earlier.height)?.let { rgb ->
                PrepareFrame.fromRgb(timeUs, earlier.width, earlier.height, rgb)
            }
        }
    }

    /** Where each network runs once chosen: "GPU", "CPU", or null before its first frame. */
    val units: String
        get() = listOfNotNull(
            enlarger?.chosen?.let { if (it.gpu) "GPU" else "CPU" },
            interpolator?.chosen?.let { if (it.gpu) "GPU" else "CPU" },
        ).joinToString(", ")

    override fun close() {
        enlarger?.close()
        interpolator?.close()
    }

    companion object {
        /** [recipe]'s networks from [neural]; null where one it needs cannot run here or its files are not in place. */
        fun open(neural: DesktopNeural, recipe: PrepareRecipe): NeuralPrepareSteps? {
            val enlargers = recipe.enlarger?.let { choice ->
                listOfNotNull(neural.enlarger(choice, gpu = true), neural.enlarger(choice, gpu = false))
            }
            if (enlargers != null && enlargers.isEmpty()) return null
            val interpolators = recipe.interpolation.takeIf { it != PictureAdjustment.Interpolation.OFF }?.let {
                listOfNotNull(neural.interpolator(it, gpu = true), neural.interpolator(it, gpu = false))
            }
            if (interpolators != null && interpolators.isEmpty()) {
                enlargers?.forEach { it.close() }
                return null
            }
            return NeuralPrepareSteps(enlargers?.let { FasterUnit(it) }, interpolators?.let { FasterUnit(it) })
        }
    }
}
