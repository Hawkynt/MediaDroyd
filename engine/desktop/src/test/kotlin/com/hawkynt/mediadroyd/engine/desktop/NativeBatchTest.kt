package com.hawkynt.mediadroyd.engine.desktop

import com.hawkynt.mediadroyd.engine.Track
import com.hawkynt.mediadroyd.player.BatchRunner
import com.hawkynt.mediadroyd.player.BatchSettings
import com.hawkynt.mediadroyd.player.NeuralEnlarging
import com.hawkynt.mediadroyd.player.PictureAdjustment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The batch converter on the real networks (the native library's tier, `-PnativeLibrary`): the test clip given RIFE's
 * in-betweens and enlarged by waifu2x — both carried — on ncnn, encoded and joined with its sound.
 */
class NativeBatchTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val clip: String = File(requireNotNull(javaClass.getResource("/clip.mp4")).toURI()).path

    @Test
    fun `smooth motion and an upscaler on the real networks, twice the size and twice the pictures`() {
        val neural = DesktopNeural(folder.newFolder("models"))
        assertTrue("the native library did not load", neural.loaded)
        val media = DesktopBatch(DesktopPrepare(steps = { NeuralPrepareSteps.open(neural, it) }))
        val out = File(folder.root, "clip (MediaDroyd).mkv")
        BatchRunner(media).convert(
            clip,
            BatchSettings(
                interpolation = PictureAdjustment.Interpolation.RIFE,
                upscaler = NeuralEnlarging.choice(PictureAdjustment(upscaler = PictureAdjustment.Upscaler.WAIFU2X)),
            ),
            out,
        ) {}
        MediaReader(out.path, decoders = emptyList()).use { reader ->
            assertTrue(reader.tracks.any { it.kind == Track.Kind.AUDIO })
            var pictures = 0
            var width = 0
            while (true) {
                val picture = (reader.read() ?: break) as? MediaReader.Picture ?: continue
                width = picture.width
                pictures++
            }
            assertEquals(128, width)
            assertEquals(99.0, pictures.toDouble(), 2.0)
        }
    }
}
