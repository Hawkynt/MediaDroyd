package com.hawkynt.mediadroyd.engine.desktop

import com.hawkynt.mediadroyd.player.LiveLogos
import com.hawkynt.mediadroyd.player.PictureCrop
import com.hawkynt.mediadroyd.player.PrepareFrame
import com.hawkynt.mediadroyd.player.Spread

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
    private val logos: LiveLogos = LiveLogos(learnOn = learning, spread = Spread.across(THREADS)),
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
                    val times = logos.sampleTimes(from, skim.durationMs * 1000)
                    val (samples, width, height) = samples(skim, times)
                    logos.scouted(from, samples, width, height)
                    // Found: the same frames' logo corner, at full size, to learn it from.
                    logos.regionAt(from, width, height)?.let { region ->
                        val teaching = logos.sampleTimes(from, skim.durationMs * 1000, LiveLogos.CORNERS)
                        logos.taught(from, corners(skim, teaching, region))
                    }
                }
            }
        }
    }, "live-logos").apply {
        isDaemon = true
        priority = Thread.MIN_PRIORITY
        start()
    }

    /**
     * LogoFinder's frames by [skim]: the first picture at each of [times], shrunk for finding (LiveLogos.FIND_WIDTH);
     * with the size of the pictures played.
     */
    private fun samples(skim: MediaReader, times: List<Long>): Triple<List<PrepareFrame>, Int, Int> {
        val frames = ArrayList<PrepareFrame>()
        var width = 0
        var height = 0
        for (at in times) {
            if (!open) break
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

    /** The [region] of the first picture at each of [times] by [skim], at 8 bits. */
    private fun corners(skim: MediaReader, times: List<Long>, region: PictureCrop): List<PrepareFrame> {
        val out = ArrayList<PrepareFrame>()
        for (at in times) {
            if (!open) break
            skim.seek(at / 1000)
            var picture: MediaReader.Picture? = null
            while (picture == null) {
                val item = skim.read() ?: break
                picture = item as? MediaReader.Picture
            }
            val p = picture ?: continue
            val whole = PrepareFrame(p.ptsMs * 1000, p.width, p.height, eightBit(p))
            if (region.left + region.width <= p.width && region.top + region.height <= p.height) {
                out += LiveLogos.cropped(whole, region)
            }
        }
        return out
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
        /** How many threads a picture's logo is taken out on: what a computer's cores halve an HD logo's time with. */
        const val THREADS = 4

        const val IDLE_MS = 1000L
    }
}
