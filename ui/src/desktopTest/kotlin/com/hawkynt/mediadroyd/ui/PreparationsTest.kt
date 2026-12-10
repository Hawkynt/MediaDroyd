package com.hawkynt.mediadroyd.ui

import com.hawkynt.mediadroyd.player.PictureAdjustment
import com.hawkynt.mediadroyd.player.PrepareJob
import com.hawkynt.mediadroyd.player.PreparedCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PreparationsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val heavy = PictureAdjustment(upscaler = PictureAdjustment.Upscaler.REALSR)
    private var modified = 1L
    private var woken = 0

    private fun preparations() = Preparations(
        PreparedCache(folder.newFolder()),
        facts = { if (it == "/gone.mkv") null else 1000L to modified },
        wake = { woken++ },
        extension = "mkv",
        whenRun = "While no film plays",
        clock = { 42 },
    )

    @Test
    fun `asking for a film keeps its job and wakes the platform once`() {
        val p = preparations()
        assertTrue(p.prepare("/a.mkv", "A", heavy))
        assertTrue(p.prepare("/a.mkv", "A", heavy))
        assertEquals(1, woken)
        val job = p.job("/a.mkv", heavy)!!
        assertEquals("A", job.title)
        assertEquals(PrepareJob.State.WAITING, job.state)
        assertEquals(42, job.createdMs)
        assertNull(p.ready("/a.mkv", heavy))
    }

    @Test
    fun `a light picture or an unreachable file is not prepared`() {
        val p = preparations()
        assertFalse(p.prepare("/a.mkv", "A", PictureAdjustment()))
        assertFalse(p.prepare("/gone.mkv", "Gone", heavy))
        assertEquals(0, woken)
    }

    @Test
    fun `a changed file is another job`() {
        val p = preparations()
        val before = p.key("/a.mkv", heavy)
        modified = 2
        assertNotEquals(before, p.key("/a.mkv", heavy))
    }

    @Test
    fun `progress and forgetting`() {
        val p = preparations()
        p.prepare("/a.mkv", "A", heavy)
        val job = p.job("/a.mkv", heavy)!!
        p.progress(job, 0.25f)
        assertEquals(job.key to 0.25f, p.live)
        p.remove(job.key)
        assertNull(p.live)
        assertNull(p.job("/a.mkv", heavy))
    }

    @Test
    fun `sizes as people read them`() {
        assertEquals("350 MB", sizeLabel(350L shl 20))
        assertEquals("1.5 GB", sizeLabel(3L shl 29))
    }
}
