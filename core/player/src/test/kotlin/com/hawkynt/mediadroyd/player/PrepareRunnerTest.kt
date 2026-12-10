package com.hawkynt.mediadroyd.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PrepareRunnerTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val recipe = PrepareRecipe.of(PictureAdjustment(interpolation = PictureAdjustment.Interpolation.RIFE))!!

    /** A video of [frames] frames at 25 a second; parts written as one line per picture, joined by concatenation. */
    private inner class Media(val frames: Int) : PrepareMedia {
        val starts = mutableListOf<Long>()
        var opened = 0
        var closed = 0

        override fun durationUs(location: String) = frames * 40_000L

        override fun frames(location: String, fromUs: Long, onFrame: (PrepareFrame) -> Boolean) {
            starts += fromUs
            // From the "key frame" a second before where it was asked.
            val first = ((fromUs - 1_000_000) / 40_000).coerceAtLeast(0).toInt()
            for (i in first until frames) {
                if (!onFrame(PrepareFrame(i * 40_000L, 10, 10, ByteArray(400)))) return
            }
        }

        override fun steps(recipe: PrepareRecipe): PrepareStepsHandle {
            opened++
            return object : PrepareStepsHandle {
                override fun enlarge(frame: PrepareFrame) = frame
                override fun between(earlier: PrepareFrame, later: PrepareFrame, timeUs: Long) =
                    PrepareFrame(timeUs, earlier.width, earlier.height, earlier.rgba)
                override fun close() {
                    closed++
                }
            }
        }

        override fun writer(file: File, width: Int, height: Int, frameRate: Float) = object : PrepareWriter {
            val lines = StringBuilder()
            override fun write(frame: PrepareFrame) {
                lines.append(frame.timeUs).append('\n')
            }
            override fun finish() = file.writeText(lines.toString())
            override fun close() {}
        }

        override fun join(parts: List<File>, location: String, out: File) {
            out.writeText(parts.joinToString("") { it.readText() })
        }
    }

    private val calm = PrepareConditions.Device(charging = true, inUse = false, hot = false, freeBytes = 1L shl 40)

    private fun job(cache: PreparedCache, chunkUs: Long = 1_000_000) = PrepareJob(
        key = "k", location = "/films/a.mkv", title = "A", recipe = recipe, durationUs = 0, chunkUs = chunkUs,
    ).also(cache::save)

    @Test
    fun `a film rendered part by part, every picture once and in order, then joined`() {
        val cache = PreparedCache(folder.newFolder())
        job(cache)
        val media = Media(frames = 60)
        val outcome = PrepareRunner(cache, media, { calm }).run()
        assertEquals(PrepareRunner.Outcome.Done, outcome)
        val ready = cache.ready("k")!!
        val times = ready.readLines().map { it.toLong() }
        // 60 frames with an in-between after each but the last.
        assertEquals((0 until 119).map { it * 20_000L }, times)
        assertEquals(3, cache.job("k")!!.chunks)
        assertEquals(listOf(0L, 750_000L, 1_750_000L), media.starts)
        assertEquals(1, media.closed)
        // The parts are gone once joined.
        assertEquals(listOf("job.properties", "prepared.mkv"), cache.folder("k").list()!!.sorted())
    }

    @Test
    fun `a device taken into use stops the part, which renders again next time`() {
        val cache = PreparedCache(folder.newFolder())
        job(cache)
        var now = 0L
        var device = calm
        var frames = 0
        val media = object : PrepareMedia by Media(60) {
            override fun frames(location: String, fromUs: Long, onFrame: (PrepareFrame) -> Boolean) =
                Media(60).frames(location, fromUs) {
                    frames++
                    now += 500
                    if (frames == 40) device = calm.copy(inUse = true)
                    onFrame(it)
                }
        }
        val runner = PrepareRunner(cache, media, { device }, clock = { now })
        assertEquals(PrepareRunner.Outcome.Paused(PrepareConditions.Pause.IN_USE), runner.run())
        val stopped = cache.job("k")!!
        assertEquals(1, stopped.chunksDone)
        assertEquals(PrepareJob.State.WAITING, stopped.state)
        assertTrue(cache.folder("k").list()!!.none { it.endsWith(".new") })

        device = calm
        assertEquals(PrepareRunner.Outcome.Done, runner.run())
        val times = cache.ready("k")!!.readLines().map { it.toLong() }
        assertEquals((0 until 119).map { it * 20_000L }, times)
    }

    @Test
    fun `no charger, heat or too little room keep it waiting before it starts`() {
        val cache = PreparedCache(folder.newFolder())
        job(cache)
        val media = Media(60)
        assertEquals(
            PrepareRunner.Outcome.Paused(PrepareConditions.Pause.NOT_CHARGING),
            PrepareRunner(cache, media, { calm.copy(charging = false) }).run(),
        )
        assertEquals(
            PrepareRunner.Outcome.Paused(PrepareConditions.Pause.HOT),
            PrepareRunner(cache, media, { calm.copy(hot = true) }).run(),
        )
        assertEquals(
            PrepareRunner.Outcome.Paused(PrepareConditions.Pause.NO_SPACE),
            PrepareRunner(cache, media, { calm.copy(freeBytes = 1000) }).run(),
        )
        assertNull(cache.ready("k"))
    }

    @Test
    fun `networks that cannot run here fail the film and the next one is taken`() {
        val cache = PreparedCache(folder.newFolder())
        job(cache)
        val media = object : PrepareMedia by Media(10) {
            override fun steps(recipe: PrepareRecipe): PrepareStepsHandle? = null
        }
        assertEquals(PrepareRunner.Outcome.Done, PrepareRunner(cache, media, { calm }).run())
        val failed = cache.job("k")!!
        assertEquals(PrepareJob.State.FAILED, failed.state)
        assertTrue(failed.message!!.isNotEmpty())
    }

    @Test
    fun `a stop from outside ends the run`() {
        val cache = PreparedCache(folder.newFolder())
        job(cache)
        lateinit var runner: PrepareRunner
        val media = object : PrepareMedia by Media(60) {
            override fun frames(location: String, fromUs: Long, onFrame: (PrepareFrame) -> Boolean) =
                Media(60).frames(location, fromUs) {
                    runner.stop()
                    onFrame(it)
                }
        }
        runner = PrepareRunner(cache, media, { calm })
        assertEquals(PrepareRunner.Outcome.Stopped, runner.run())
        assertEquals(0, cache.job("k")!!.chunksDone)
    }

    @Test
    fun `the cache keeps jobs, knows their space and forgets them`() {
        val dir = folder.newFolder()
        val cache = PreparedCache(dir)
        val a = PrepareJob("a", "/a.mkv", "A", recipe, 125_000_000, createdMs = 2)
        val b = PrepareJob("b", "/b.mkv", "B", recipe, 0, createdMs = 1, state = PrepareJob.State.READY)
        cache.save(a)
        cache.save(b)
        assertEquals(listOf("b", "a"), cache.jobs().map { it.key })
        assertEquals(a, cache.job("a"))
        assertEquals(3, a.chunks)
        assertNull(cache.ready("b"))
        cache.output(b).writeBytes(ByteArray(1000))
        assertEquals(cache.output(b), cache.ready("b"))
        assertTrue(cache.usedBytes() >= 1000)
        cache.remove("b")
        assertEquals(listOf("a"), cache.jobs().map { it.key })
        cache.clear()
        assertTrue(cache.jobs().isEmpty())
    }

    @Test
    fun `the key follows the file and the recipe`() {
        val other = PrepareRecipe.of(PictureAdjustment(interpolation = PictureAdjustment.Interpolation.DAIN))!!
        val key = PreparedCache.key("/a.mkv", 10, 20, recipe)
        assertEquals(20, key.length)
        assertEquals(key, PreparedCache.key("/a.mkv", 10, 20, recipe))
        assertNotEquals(key, PreparedCache.key("/a.mkv", 11, 20, recipe))
        assertNotEquals(key, PreparedCache.key("/a.mkv", 10, 20, other))
    }

    @Test
    fun `the space a film needs grows with the size and the pictures`() {
        val sd = PrepareConditions.estimateBytes(3_600_000_000, 720, 576, 25f, recipe)
        val big = PrepareConditions.estimateBytes(
            3_600_000_000, 720, 576, 25f,
            PrepareRecipe.of(PictureAdjustment(upscaler = PictureAdjustment.Upscaler.REALSR))!!,
        )
        assertTrue(big > sd)
        assertEquals(80_000_000, PrepareConditions.bitrate(7680, 4320, 120f))
    }
}
