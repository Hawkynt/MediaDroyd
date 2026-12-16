package com.hawkynt.mediadroyd.engine.desktop

import com.hawkynt.mediadroyd.player.LiveLogos
import com.hawkynt.mediadroyd.player.LogoFinder
import com.hawkynt.mediadroyd.player.PrepareFrame

/**
 * A film's station logo found by itself and taken out as it plays (LogoMask's Auto): [filter] goes into the engine's
 * pictureFilter, so every picture has it taken out as it is decoded, ahead of its showing (LiveLogos). A scout on a
 * thread of its own, with a reader of its own ([reader] opens it), skims ahead of the playing — [positionMs], the
 * engine's position — for the frames each part of the film is looked at in. HDR pictures pass as they are.
 */
class LiveLogoRemoval(
    private val reader: () -> MediaReader,
    private val positionMs: () -> Long,
    private val logos: LiveLogos = LiveLogos(),
) : AutoCloseable {
    @Volatile private var open = true

    private val scout = Thread({
        runCatching {
            reader().use { skim ->
                while (open) {
                    val from = logos.wanted(positionMs() * 1000)
                    if (from == null) {
                        Thread.sleep(IDLE_MS)
                        continue
                    }
                    logos.scouted(from, samples(skim, from, from + LiveLogos.PART_US))
                }
            }
        }
    }, "live-logos").apply {
        isDaemon = true
        priority = Thread.MIN_PRIORITY
        start()
    }

    /** LogoFinder's frames for the part [fromUs] to [toUs] by [skim]: spread over it, the first picture at each place. */
    private fun samples(skim: MediaReader, fromUs: Long, toUs: Long): List<PrepareFrame> {
        val frames = ArrayList<PrepareFrame>()
        val count = LogoFinder.WINDOW
        for (i in 0 until count) {
            if (!open) break
            val at = fromUs + (toUs - fromUs) * (2 * i + 1) / (2 * count)
            skim.seek(at / 1000)
            var picture: MediaReader.Picture? = null
            while (picture == null) {
                val item = skim.read() ?: break
                picture = item as? MediaReader.Picture
            }
            val p = picture?.takeIf { it.hdr == null } ?: continue
            frames += PrepareFrame(p.ptsMs * 1000, p.width, p.height, p.rgba)
        }
        return frames
    }

    /** [picture] with its logo taken out, where its part's is known; else [picture] itself. */
    fun filter(picture: MediaReader.Picture): MediaReader.Picture {
        if (picture.hdr != null) return picture
        val frame = PrepareFrame(picture.ptsMs * 1000, picture.width, picture.height, picture.rgba)
        val out = logos.process(frame)
        if (out === frame) return picture
        // The planes it was decoded in no longer hold what it shows: drawn from its RGBA.
        return MediaReader.Picture(picture.ptsMs, picture.width, picture.height, out.rgba, palColour = picture.palColour)
    }

    override fun close() {
        open = false
        scout.interrupt()
    }

    private companion object {
        const val IDLE_MS = 1000L
    }
}
