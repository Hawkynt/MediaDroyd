package com.hawkynt.mediadroyd.engine.desktop

import com.hawkynt.mediadroyd.player.BatchMedia
import com.hawkynt.mediadroyd.player.BatchStage
import com.hawkynt.mediadroyd.player.PictureAdjustment
import com.hawkynt.mediadroyd.player.PrepareFrame
import com.hawkynt.mediadroyd.player.PrepareMedia

/**
 * The batch converter's media on the desktop: a preparation's ([prepare]: FFmpeg's decoding, the networks on ncnn,
 * FFmpeg's encoder and joining) and a picture stage of its own (GlStage, read back at once) for the denoising and the
 * colour.
 */
class DesktopBatch(
    private val prepare: PrepareMedia = DesktopPrepare(steps = { null }),
) : BatchMedia, PrepareMedia by prepare {

    override fun stage(picture: PictureAdjustment): BatchStage? {
        val stage = GlStage(Presentation.SYNC)
        if (!stage.ready) {
            stage.close()
            return null
        }
        return object : BatchStage {
            override fun process(frame: PrepareFrame): PrepareFrame {
                val shown = MediaReader.Picture(frame.timeUs / 1000, frame.width, frame.height, frame.rgba)
                val out = stage.process(shown, picture, frame.width, frame.height)
                return PrepareFrame(frame.timeUs, out.width, out.height, out.rgba, frame.topFieldFirst)
            }

            override fun close() = stage.close()
        }
    }
}
