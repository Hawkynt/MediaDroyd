package com.hawkynt.mediadroyd.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchProgressTest {
    private var now = 0L
    private fun frame(t: Long) = PrepareFrame(t, 2, 2, ByteArray(16))

    @Test
    fun `nothing known before the first frame`() {
        val meter = BatchProgress.Meter(durationUs = 10_000_000) { now }
        val p = meter.now()
        assertEquals(0f, p.fraction)
        assertEquals(0, p.framesWritten)
        assertEquals(0f, p.fps)
        assertNull(p.etaMs)
    }

    @Test
    fun `speed is the frames written over the last seconds, the time left from the film still to come`() {
        val meter = BatchProgress.Meter(durationUs = 10_000_000) { now }
        // Two frames written a second, each 40 ms of film: a quarter of the film done after 31 s.
        repeat(62) { i ->
            now = i * 500L
            meter.read(frame(i * 40_000L))
            meter.written(frame(i * 40_000L))
        }
        now = 31_000
        val p = meter.now()
        assertEquals(62, p.framesWritten)
        assertEquals(2f, p.fps, 0.1f)
        assertEquals(0.244f, p.fraction, 0.01f)
        // 31 s for a quarter: about three times that to come.
        assertEquals(96_000.0, p.etaMs!!.toDouble(), 3_000.0)
        assertEquals(31_000L, p.elapsedMs)
    }

    @Test
    fun `the speed follows a change within seconds rather than averaging the whole run`() {
        val meter = BatchProgress.Meter(durationUs = 100_000_000) { now }
        var t = 0L
        // A minute at 1 frame a second, then 10 seconds at 10 a second.
        repeat(60) { now = it * 1000L; meter.written(frame(t)); t += 40_000 }
        repeat(100) { now = 60_000 + it * 100L; meter.written(frame(t)); t += 40_000 }
        assertEquals(10f, meter.now().fps, 1.5f)
    }

    @Test
    fun `the previews are the newest original and converted pictures, handed out at most twice a second`() {
        val meter = BatchProgress.Meter(durationUs = 10_000_000) { now }
        val a = frame(0)
        val b = frame(40_000)
        meter.read(a)
        meter.written(b)
        val p = meter.now()
        assertSame(a, p.original)
        assertSame(b, p.converted)
        assertTrue(meter.due())
        meter.reported()
        now = 200
        assertTrue(!meter.due())
        now = 600
        assertTrue(meter.due())
    }

    @Test
    fun `a film of unknown length has no fraction and no time left, only the speed`() {
        val meter = BatchProgress.Meter(durationUs = 0) { now }
        repeat(10) { now = it * 100L; meter.written(frame(it * 40_000L)) }
        val p = meter.now()
        assertEquals(0f, p.fraction)
        assertNull(p.etaMs)
        assertNotNull(p.fps)
    }
}
