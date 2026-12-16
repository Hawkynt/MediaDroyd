package com.hawkynt.mediadroyd.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class BatchConversionTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val realsr = NeuralEnlarging.choice(PictureAdjustment(upscaler = PictureAdjustment.Upscaler.REALSR))!!

    @Test
    fun `a batch with nothing chosen does not start`() {
        assertTrue(BatchSettings().isEmpty)
        assertFalse(BatchSettings(autoCorrect = true).isEmpty)
        assertFalse(BatchSettings(denoise = BatchSettings.Denoise.LIGHT).isEmpty)
        assertFalse(BatchSettings(removeLogos = true).isEmpty)
        assertFalse(BatchSettings(unblend = true).isEmpty)
    }

    @Test
    fun `deinterlacing alone runs in the first chain, the networks in the second`() {
        val s = BatchSettings(
            deinterlace = PictureAdjustment.Deinterlace.YADIF,
            interpolation = PictureAdjustment.Interpolation.RIFE,
            upscaler = realsr,
        )
        val first = s.before!!
        assertEquals(PictureAdjustment.Deinterlace.YADIF, first.deinterlace)
        assertEquals(PictureAdjustment.Interpolation.OFF, first.interpolation)
        assertNull(first.enlarger)
        val second = s.networks!!
        assertEquals(PictureAdjustment.Deinterlace.OFF, second.deinterlace)
        assertEquals(PictureAdjustment.Interpolation.RIFE, second.interpolation)
        assertEquals(realsr, second.enlarger)
        assertNull(BatchSettings(autoCorrect = true).before)
        assertNull(BatchSettings(autoCorrect = true).networks)
    }

    @Test
    fun `the stage cleans and corrects, and is not used where neither is chosen`() {
        assertNull(BatchSettings(upscaler = realsr).stage(AutoColour.Correction.None))
        val p = BatchSettings(denoise = BatchSettings.Denoise.STRONG).stage(AutoColour.Correction.None)!!
        assertEquals(-1f, p.noise, 1e-6f)
        val c = AutoColour.Correction(contrast = 1.3f, gamma = 1.1f)
        val q = BatchSettings(autoCorrect = true).stage(c)!!
        assertEquals(1.3f, q.contrast, 1e-6f)
        assertEquals(0f, q.noise, 1e-6f)
    }

    @Test
    fun `only deinterlacers with a CPU reference, and only the networks, are offered`() {
        assertTrue(PictureAdjustment.Deinterlace.BWDIF in BatchSettings.deinterlacers)
        assertTrue(PictureAdjustment.Deinterlace.FILM in BatchSettings.deinterlacers)
        assertFalse(PictureAdjustment.Deinterlace.AUTO in BatchSettings.deinterlacers)
        assertFalse(PictureAdjustment.Deinterlace.OFF in BatchSettings.deinterlacers)
        assertTrue(BatchSettings.interpolations.all { it.isNeural })
    }

    @Test
    fun `the file made sits beside the original, numbered where it exists`() {
        val source = File(temp.root, "Film (1999).avi").apply { writeText("x") }
        val first = BatchSettings.output(source)
        assertEquals(File(temp.root, "Film (1999) (MediaDroyd).mkv"), first)
        first.writeText("y")
        assertEquals(File(temp.root, "Film (1999) (MediaDroyd 2).mkv"), BatchSettings.output(source))
    }

    @Test
    fun `the queue takes videos once each, in the order dropped, and lets a waiting one go`() {
        val q = BatchQueue().added(listOf("/a/x.mkv", "/a/notes.txt", "/a/y.mp4", "/a/x.mkv"))
        assertEquals(listOf("/a/x.mkv", "/a/y.mp4"), q.items.map { it.location })
        val running = q.with(q.items[0].id, BatchQueue.State.Running(0.5f))
        assertEquals(running, running.removed(running.items[0].id))
        val left = running.removed(running.items[1].id)
        assertEquals(listOf("/a/x.mkv"), left.items.map { it.location })
        assertEquals(running.items[1].id, running.next()?.id)
    }

    @Test
    fun `a finished or failed file can be dropped again and runs anew`() {
        val q = BatchQueue().added(listOf("/a/x.mkv"))
        val done = q.with(q.items[0].id, BatchQueue.State.Done("/a/x (MediaDroyd).mkv"))
        assertNull(done.next())
        val again = done.added(listOf("/a/x.mkv"))
        assertEquals(1, again.items.size)
        assertEquals(BatchQueue.State.Waiting, again.items[0].state)
    }

    /** A video of [frames] frames 40 ms apart, mid grey, 8 × 6. */
    private inner class FakeMedia(
        val frames: Int = 10,
        val failStage: Boolean = false,
        val hasFilm: Boolean = true,
    ) : BatchMedia {
        val written = mutableListOf<PrepareFrame>()
        val staged = mutableListOf<PictureAdjustment>()
        var joined: Triple<List<File>, String, File>? = null
        var finished = false

        override fun durationUs(location: String) = frames * 40_000L

        override fun frames(location: String, fromUs: Long, onFrame: (PrepareFrame) -> Boolean) {
            for (i in 0 until frames) {
                val t = i * 40_000L
                if (t < fromUs) continue
                if (!onFrame(PrepareFrame(t, 8, 6, ByteArray(8 * 6 * 4) { 100 }))) return
            }
        }

        override fun steps(recipe: PrepareRecipe): PrepareStepsHandle = object : PrepareStepsHandle {
            override fun enlarge(frame: PrepareFrame) =
                PrepareFrame(frame.timeUs, frame.width * 2, frame.height * 2, ByteArray(frame.width * frame.height * 16))

            override fun between(earlier: PrepareFrame, later: PrepareFrame, timeUs: Long) =
                PrepareFrame(timeUs, earlier.width, earlier.height, earlier.rgba)

            override fun close() {}
        }

        override fun writer(file: File, width: Int, height: Int, frameRate: Float) = object : PrepareWriter {
            override fun write(frame: PrepareFrame) {
                written += frame
                file.writeText("part")
            }

            override fun finish() {
                finished = true
            }

            override fun close() {}
        }

        override fun join(parts: List<File>, location: String, out: File) {
            joined = Triple(parts, location, out)
            out.writeText("film")
        }

        /** Film as a stand-in: of every five pictures the fifth dropped; what is left over let out at the end. */
        override fun film(): BatchFilm? = if (!hasFilm) null else object : BatchFilm {
            val cycle = mutableListOf<PrepareFrame>()

            override fun add(frame: PrepareFrame): List<PrepareFrame> {
                cycle += frame
                if (cycle.size < 5) return emptyList()
                return cycle.take(4).also { cycle.clear() }
            }

            override fun finish(): List<PrepareFrame> = cycle.toList().also { cycle.clear() }
        }

        override fun stage(picture: PictureAdjustment): BatchStage? = if (failStage) null else object : BatchStage {
            override fun process(frame: PrepareFrame): PrepareFrame {
                staged += picture
                return PrepareFrame(frame.timeUs, frame.width, frame.height, ByteArray(frame.rgba.size) { 7 })
            }

            override fun close() {}
        }
    }

    @Test
    fun `a file runs through the stage and the networks into one file, its sound joined in`() {
        val media = FakeMedia()
        val out = File(temp.root, "out.mkv")
        val progress = mutableListOf<Float>()
        BatchRunner(media).convert(
            "/v/film.mkv",
            BatchSettings(denoise = BatchSettings.Denoise.LIGHT, upscaler = realsr),
            out,
        ) { progress += it.fraction }
        assertEquals(10, media.written.size)
        assertTrue(media.written.all { it.width == 16 && it.height == 12 })
        assertEquals(10, media.staged.size)
        assertTrue(media.finished)
        assertEquals("/v/film.mkv", media.joined!!.second)
        assertEquals(out, media.joined!!.third)
        assertTrue(out.isFile)
        assertTrue("parts cleared", media.joined!!.first.none { it.exists() })
        assertTrue(progress.isNotEmpty() && progress.last() == 1f)
    }

    @Test
    fun `smooth motion doubles the pictures`() {
        val media = FakeMedia()
        BatchRunner(media).convert(
            "/v/film.mkv",
            BatchSettings(interpolation = PictureAdjustment.Interpolation.RIFE),
            File(temp.root, "out.mkv"),
        ) {}
        assertEquals(19, media.written.size)
        assertTrue(media.staged.isEmpty())
    }

    @Test
    fun `auto-correct measures before it converts`() {
        val media = FakeMedia()
        BatchRunner(media).convert("/v/film.mkv", BatchSettings(autoCorrect = true), File(temp.root, "o.mkv")) {}
        assertEquals(10, media.staged.size)
        assertTrue(media.staged.first().contrast > 1f)
    }

    @Test
    fun `a stage that cannot run fails the file and leaves nothing behind`() {
        val media = FakeMedia(failStage = true)
        val out = File(temp.root, "out.mkv")
        val e = runCatching {
            BatchRunner(media).convert("/v/film.mkv", BatchSettings(autoCorrect = true), out) {}
        }.exceptionOrNull()
        assertNotNull(e)
        assertFalse(out.exists())
    }

    @Test
    fun `a stop throws away the file under way`() {
        val media = FakeMedia(frames = 100)
        val out = File(temp.root, "out.mkv")
        val runner = BatchRunner(media)
        val e = runCatching {
            runner.convert("/v/film.mkv", BatchSettings(upscaler = realsr), out) { runner.stop() }
        }.exceptionOrNull()
        assertTrue(e is BatchRunner.Stopped)
        assertFalse(out.exists())
        assertNull(media.joined)
    }

    @Test
    fun `film undoes the pulldown before the rest, keeping what is left at the end`() {
        val media = FakeMedia(frames = 12)
        val settings = BatchSettings(deinterlace = PictureAdjustment.Deinterlace.FILM, denoise = BatchSettings.Denoise.LIGHT)
        assertNull("film is not the preparation's deinterlacing", settings.before)
        BatchRunner(media).convert("/v/film.mkv", settings, File(temp.root, "o.mkv")) {}
        // Two cycles of five keep four each; the two left over are kept.
        assertEquals(10, media.written.size)
        assertEquals(10, media.staged.size)
    }

    @Test
    fun `film where the platform has none fails the file`() {
        val media = FakeMedia(hasFilm = false)
        val out = File(temp.root, "o.mkv")
        val e = runCatching {
            BatchRunner(media).convert("/v/film.mkv", BatchSettings(deinterlace = PictureAdjustment.Deinterlace.FILM), out) {}
        }.exceptionOrNull()
        assertTrue(e is PrepareFailed)
        assertFalse(out.exists())
    }

    @Test
    fun `logos and mixed frames looked for, every frame passes where there are none`() {
        val media = FakeMedia()
        val out = File(temp.root, "o.mkv")
        BatchRunner(media).convert("/v/film.mkv", BatchSettings(removeLogos = true, unblend = true), out) {}
        assertEquals(10, media.written.size)
        assertTrue(out.isFile)
    }

    @Test
    fun `after unblending a 25 fps film comes out at its own 24, as long as before`() {
        val media = FakeMedia(frames = 50)
        val out = File(temp.root, "o.mkv")
        BatchRunner(media).convert("/v/film.mkv", BatchSettings(unblend = true), out) {}
        assertEquals(48, media.written.size)
        assertEquals(1_000_000L / 24 + 1, media.written[1].timeUs - media.written[0].timeUs)
        assertTrue(kotlin.math.abs(1_000_000L * 47 / 24 - media.written.last().timeUs) <= 1)
    }

    @Test
    fun `with Film the rate is left to Film`() {
        val media = FakeMedia(frames = 50)
        BatchRunner(media).convert(
            "/v/film.mkv",
            BatchSettings(unblend = true, deinterlace = PictureAdjustment.Deinterlace.FILM),
            File(temp.root, "o.mkv"),
        ) {}
        // Film's stand-in drops one in five; nothing more is dropped.
        assertEquals(40, media.written.size)
    }

    @Test
    fun `the label names the restoring steps first`() {
        assertEquals(
            "Remove logos, Unblend, Auto-correct",
            BatchSettings(removeLogos = true, unblend = true, autoCorrect = true).label,
        )
    }
}
