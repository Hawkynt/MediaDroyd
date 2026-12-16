package com.hawkynt.mediadroyd.engine.desktop

import com.hawkynt.mediadroyd.player.BatchFilm
import com.hawkynt.mediadroyd.player.BatchMedia
import com.hawkynt.mediadroyd.player.BatchStage
import com.hawkynt.mediadroyd.player.PictureAdjustment
import com.hawkynt.mediadroyd.player.PrepareFrame
import com.hawkynt.mediadroyd.player.PrepareMedia

/**
 * The batch converter's media on the desktop: a preparation's ([prepare]: FFmpeg's decoding, the networks on ncnn,
 * FFmpeg's encoder and joining), a picture stage of its own (GlStage, read back at once) for the denoising and the
 * colour, and the player's Film for pulldown.
 */
class DesktopBatch(
    private val prepare: PrepareMedia = DesktopPrepare(steps = { null }),
) : BatchMedia, PrepareMedia by prepare {

    override fun film(): BatchFilm = object : BatchFilm {
        private val film = Film()

        override fun add(frame: PrepareFrame): List<PrepareFrame> = film.add(picture(frame)).map(::frame)

        override fun finish(): List<PrepareFrame> = film.finish().map(::frame)
    }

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

    private fun picture(frame: PrepareFrame) =
        MediaReader.Picture(frame.timeUs / 1000, frame.width, frame.height, frame.rgba)

    private fun frame(picture: MediaReader.Picture) =
        PrepareFrame(picture.ptsMs * 1000, picture.width, picture.height, picture.rgba)
}
