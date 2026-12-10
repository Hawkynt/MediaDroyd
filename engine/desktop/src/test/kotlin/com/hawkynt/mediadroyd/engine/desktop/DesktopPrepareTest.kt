package com.hawkynt.mediadroyd.engine.desktop

import com.hawkynt.mediadroyd.engine.Track
import com.hawkynt.mediadroyd.player.NeuralEnlarging
import com.hawkynt.mediadroyd.player.PictureAdjustment
import com.hawkynt.mediadroyd.player.PrepareChain
import com.hawkynt.mediadroyd.player.PrepareConditions
import com.hawkynt.mediadroyd.player.PrepareFrame
import com.hawkynt.mediadroyd.player.PrepareJob
import com.hawkynt.mediadroyd.player.PrepareRecipe
import com.hawkynt.mediadroyd.player.PrepareRunner
import com.hawkynt.mediadroyd.player.PrepareStepsHandle
import com.hawkynt.mediadroyd.player.PreparedCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * A film rendered ahead on the desktop end to end (#456): the two-second test clip decoded by FFmpeg, its pictures
 * enlarged (by plain bilinear scaling standing in for a network) with an in-between after each, encoded part by part
 * and joined with the clip's own sound — then read back as the player reads it.
 */
class DesktopPrepareTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val clip: String = File(requireNotNull(javaClass.getResource("/clip.mp4")).toURI()).path

    private val steps = object : PrepareStepsHandle {
        override fun enlarge(frame: PrepareFrame) = PrepareChain.bilinear(frame, frame.width * 2, frame.height * 2)
        override fun between(earlier: PrepareFrame, later: PrepareFrame, timeUs: Long) =
            PrepareChain.blend(earlier, later, 0.5f).let { PrepareFrame(timeUs, it.width, it.height, it.rgba) }
        override fun close() {}
    }

    @Test
    fun `the clip prepared twice the size and twice the pictures, its sound kept`() {
        val recipe = PrepareRecipe(
            deinterlace = PictureAdjustment.Deinterlace.OFF,
            fieldRate = false,
            interpolation = PictureAdjustment.Interpolation.RIFE,
            enlarger = NeuralEnlarging.choice(PictureAdjustment(upscaler = PictureAdjustment.Upscaler.WAIFU2X)),
        )
        val cache = PreparedCache(folder.newFolder())
        // Parts of half a second: four parts, joined.
        cache.save(PrepareJob("k", clip, "Clip", recipe, durationUs = 0, chunkUs = 500_000))
        val device = PrepareConditions.Device(charging = true, inUse = false, hot = false, freeBytes = 1L shl 40)
        val outcome = PrepareRunner(cache, DesktopPrepare(steps = { steps }), { device }).run()
        assertEquals(PrepareRunner.Outcome.Done, outcome)
        val job = cache.job("k")!!
        assertEquals(job.message, PrepareJob.State.READY, job.state)
        assertEquals(4, job.chunks)
        val prepared = cache.ready("k")!!

        MediaReader(prepared.path, decoders = emptyList()).use { reader ->
            assertTrue(reader.tracks.any { it.kind == Track.Kind.AUDIO })
            assertEquals(2000.0, reader.durationMs.toDouble(), 120.0)
            var pictures = 0
            var width = 0
            while (true) {
                val picture = (reader.read() ?: break) as? MediaReader.Picture ?: continue
                width = picture.width
                pictures++
            }
            assertEquals(128, width)
            // 50 frames, an in-between after each but the last.
            assertEquals(99.0, pictures.toDouble(), 2.0)
        }
    }
}
