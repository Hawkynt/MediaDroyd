package com.hawkynt.mediadroyd.engine.desktop

import com.hawkynt.mediadroyd.engine.Track
import com.hawkynt.mediadroyd.player.BatchRunner
import com.hawkynt.mediadroyd.player.BatchSettings
import com.hawkynt.mediadroyd.player.PictureAdjustment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The batch converter on the desktop end to end: the two-second test clip deinterlaced and run over the picture stage
 * (denoised and auto-corrected), encoded by FFmpeg and joined with the clip's own sound — then read back as the player
 * reads it.
 */
class DesktopBatchTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val clip: String = File(requireNotNull(javaClass.getResource("/clip.mp4")).toURI()).path

    private fun firstPicture(path: String): MediaReader.Picture = MediaReader(path, decoders = emptyList()).use {
        while (true) {
            val read = it.read() ?: error("no picture in $path")
            if (read is MediaReader.Picture) return@use read.eightBit()
        }
        @Suppress("UNREACHABLE_CODE") error("")
    }

    @Test
    fun `the clip deinterlaced into a new file, its sound kept, the picture the same size`() {
        val out = File(folder.root, "clip (MediaDroyd).mkv")
        BatchRunner(DesktopBatch()).convert(
            clip,
            BatchSettings(deinterlace = PictureAdjustment.Deinterlace.BLEND),
            out,
        ) {}
        MediaReader(out.path, decoders = emptyList()).use { reader ->
            assertTrue(reader.tracks.any { it.kind == Track.Kind.AUDIO })
            assertEquals(2000.0, reader.durationMs.toDouble(), 120.0)
            var pictures = 0
            var width = 0
            while (true) {
                val picture = (reader.read() ?: break) as? MediaReader.Picture ?: continue
                width = picture.width
                pictures++
            }
            assertEquals(64, width)
            assertEquals(50.0, pictures.toDouble(), 2.0)
        }
    }

    @Test
    fun `denoised and auto-corrected on the stage, the picture changes`() {
        val windows = System.getProperty("os.name").startsWith("Windows")
        val required = System.getenv("MEDIADROYD_GL") == "required"
        val display = System.getenv("DISPLAY") != null || System.getenv("WAYLAND_DISPLAY") != null
        if (!required) assumeTrue("no display", windows || display)
        val out = File(folder.root, "clip (MediaDroyd).mkv")
        BatchRunner(DesktopBatch()).convert(
            clip,
            BatchSettings(denoise = BatchSettings.Denoise.STRONG, autoCorrect = true),
            out,
        ) {}
        val before = firstPicture(clip)
        val after = firstPicture(out.path)
        assertEquals(before.width, after.width)
        assertNotEquals(before.rgba.toList(), after.rgba.toList())
    }
}
