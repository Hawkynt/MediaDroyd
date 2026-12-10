package com.hawkynt.mediadroyd.engine.desktop

import com.hawkynt.mediadroyd.player.PictureAdjustment
import com.hawkynt.mediadroyd.player.PrepareFrame
import com.hawkynt.mediadroyd.player.PrepareRecipe
import com.hawkynt.mediadroyd.player.PrepareStepsHandle

/**
 * The networks of a preparation (#456) on the desktop: the recipe's upscaler and in-between network on ncnn
 * ([DesktopNeural]), on the graphics card where it runs them, else on the processor. Opened and run on the thread that
 * renders.
 */
class NeuralPrepareSteps private constructor(
    private val enlarger: DesktopNeural.Enlarger?,
    private val interpolator: DesktopNeural.Interpolator?,
) : PrepareStepsHandle {

    override fun enlarge(frame: PrepareFrame): PrepareFrame? {
        val net = enlarger ?: return frame
        val rgb = net.run(frame.direct(), frame.width, frame.height) ?: return null
        return PrepareFrame.fromRgb(frame.timeUs, frame.width * net.scale, frame.height * net.scale, rgb)
    }

    override fun between(earlier: PrepareFrame, later: PrepareFrame, timeUs: Long): PrepareFrame? {
        val net = interpolator ?: return earlier
        val rgb = net.run(earlier.direct(), later.direct(), earlier.width, earlier.height) ?: return null
        return PrepareFrame.fromRgb(timeUs, earlier.width, earlier.height, rgb)
    }

    override fun close() {
        enlarger?.close()
        interpolator?.close()
    }

    companion object {
        /** [recipe]'s networks from [neural]; null where one it needs cannot run here or its files are not in place. */
        fun open(neural: DesktopNeural, recipe: PrepareRecipe): NeuralPrepareSteps? {
            val enlarger = recipe.enlarger?.let { neural.enlarger(it, gpu = true) ?: neural.enlarger(it, gpu = false) }
            if (recipe.enlarger != null && enlarger == null) return null
            val interpolator = recipe.interpolation.takeIf { it != PictureAdjustment.Interpolation.OFF }?.let {
                neural.interpolator(it, gpu = true) ?: neural.interpolator(it, gpu = false)
            }
            if (recipe.interpolation != PictureAdjustment.Interpolation.OFF && interpolator == null) {
                enlarger?.close()
                return null
            }
            return NeuralPrepareSteps(enlarger, interpolator)
        }
    }
}
