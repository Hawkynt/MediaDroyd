package com.hawkynt.mediadroyd.engine.desktop

import com.hawkynt.mediadroyd.player.LiveLogos
import com.hawkynt.mediadroyd.player.LogoFinder
import com.hawkynt.mediadroyd.player.PrepareFrame

/**
 * A film's station logo found by itself and taken out as it plays (LogoMask's Auto): [filter] goes into the engine's
 * pictureFilter, so every picture has it taken out as it is decoded, ahead of its showing (LiveLogos). A scout on a
 * thread of its own, with a reader of its own ([reader] opens it), skims ahead of the playing — [positionMs], the
 * engine's position — for the frames each part of the film is looked at in. An HDR picture's 16-bit values are looked
 * at and worked on by their upper 8 bits; only the values the logo's removal changes are written back.
 */
class LiveLogoRemoval(
    private val reader: () -> MediaReader,
    private val positionMs: () -> Long,
    private val learning: java.util.concurrent.ExecutorService = java.util.concurrent.Executors.newSingleThreadExecutor {
        Thread(it, "logo-learning").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    },
    private val logos: LiveLogos = LiveLogos(learnOn = learning),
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
                    val (samples, width, height) = samples(skim, from, from + LiveLogos.PART_US)
                    logos.scouted(from, samples, width, height)
                }
            }
        }
    }, "live-logos").apply {
        isDaemon = true
        priority = Thread.MIN_PRIORITY
        start()
    }

    /**
     * LogoFinder's frames for the part [fromUs] to [toUs] by [skim]: spread over it, the first picture at each place,
     * shrunk for finding (LiveLogos.FIND_WIDTH); with the size of the pictures played.
     */
    private fun samples(skim: MediaReader, fromUs: Long, toUs: Long): Triple<List<PrepareFrame>, Int, Int> {
        val frames = ArrayList<PrepareFrame>()
        var width = 0
        var height = 0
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
            val p = picture ?: continue
            width = p.width
            height = p.height
            frames += LiveLogos.shrunk(PrepareFrame(p.ptsMs * 1000, p.width, p.height, eightBit(p)), LiveLogos.FIND_WIDTH)
        }
        return Triple(frames, width, height)
    }

    /** [picture] with its logo taken out, where its part's is known; else [picture] itself. */
    fun filter(picture: MediaReader.Picture): MediaReader.Picture {
        val w = picture.width
        val region = logos.regionAt(picture.ptsMs * 1000, w, picture.height) ?: return picture
        val deep = picture.hdr != null
        val bytes = if (deep) 8 else 4
        val src = picture.rgba
        val cut = ByteArray(region.width * region.height * 4)
        for (y in 0 until region.height) for (x in 0 until region.width) {
            val from = ((region.top + y) * w + region.left + x) * bytes
            val to = (y * region.width + x) * 4
            for (k in 0 until 4) cut[to + k] = if (deep) src[from + k * 2 + 1] else src[from + k]
        }
        val done = logos.processRegion(PrepareFrame(picture.ptsMs * 1000, region.width, region.height, cut))
        if (done.rgba === cut) return picture
        val out = src.copyOf()
        for (y in 0 until region.height) for (x in 0 until region.width) {
            val at = ((region.top + y) * w + region.left + x) * bytes
            val i = (y * region.width + x) * 4
            for (k in 0 until 3) {
                if (done.rgba[i + k] == cut[i + k]) continue
                if (deep) {
                    out[at + k * 2] = done.rgba[i + k]
                    out[at + k * 2 + 1] = done.rgba[i + k]
                } else {
                    out[at + k] = done.rgba[i + k]
                }
            }
        }
        // The planes it was decoded in no longer hold what it shows: drawn from its RGBA.
        return MediaReader.Picture(
            picture.ptsMs, w, picture.height, out, hdr = picture.hdr, palColour = picture.palColour,
        )
    }

    /** [picture]'s RGBA at 8 bits: an HDR picture's by its values' upper bytes. */
    private fun eightBit(picture: MediaReader.Picture): ByteArray {
        if (picture.hdr == null) return picture.rgba
        return ByteArray(picture.width * picture.height * 4) { picture.rgba[(it / 4) * 8 + (it % 4) * 2 + 1] }
    }

    override fun close() {
        open = false
        scout.interrupt()
        learning.shutdownNow()
    }

    private companion object {
        const val IDLE_MS = 1000L
    }
}
