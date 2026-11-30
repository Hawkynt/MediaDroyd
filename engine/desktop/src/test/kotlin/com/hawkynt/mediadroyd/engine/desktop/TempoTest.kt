package com.hawkynt.mediadroyd.engine.desktop

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

class TempoTest {

    /** [seconds] of a [hz] tone as 16-bit stereo PCM at the reader's rate. */
    private fun tone(hz: Double, seconds: Double): ByteArray {
        val frames = (MediaReader.SAMPLE_RATE * seconds).toInt()
        val buffer = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        repeat(frames) { i ->
            val v = (sin(2 * PI * hz * i / MediaReader.SAMPLE_RATE) * 12_000).toInt().toShort()
            buffer.putShort(v).putShort(v)
        }
        return buffer.array()
    }

    /** The tone's pitch, from how often the left channel crosses zero upwards. */
    private fun pitch(pcm: ByteArray): Double {
        val buffer = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        val frames = pcm.size / 4
        var crossings = 0
        var last = buffer.getShort(0)
        for (i in 1 until frames) {
            val v = buffer.getShort(i * 4)
            if (last < 0 && v >= 0) crossings++
            last = v
        }
        return crossings * MediaReader.SAMPLE_RATE.toDouble() / frames
    }

    private fun stretch(tempo: Tempo, pcm: ByteArray): ByteArray {
        val chunk = 4 * 1024
        val out = java.io.ByteArrayOutputStream()
        for (at in pcm.indices step chunk) out.write(tempo.process(pcm.copyOfRange(at, minOf(pcm.size, at + chunk))))
        return out.toByteArray()
    }

    @Test
    fun `at normal speed the sound passes as it is`() {
        val pcm = tone(440.0, 0.5)
        Tempo().use { assertArrayEquals(pcm, stretch(it, pcm)) }
    }

    @Test
    fun `twice as fast takes half the time and keeps the pitch`() {
        val pcm = tone(440.0, 2.0)
        val out = Tempo().use {
            it.speed = 2f
            stretch(it, pcm)
        }
        assertEquals(1.0, out.size / 4.0 / MediaReader.SAMPLE_RATE, 0.1)
        assertEquals(440.0, pitch(out), 15.0)
    }

    @Test
    fun `slower takes longer and keeps the pitch`() {
        val pcm = tone(440.0, 1.0)
        val out = Tempo().use {
            it.speed = 0.5f
            stretch(it, pcm)
        }
        assertEquals(2.0, out.size / 4.0 / MediaReader.SAMPLE_RATE, 0.15)
        assertEquals(440.0, pitch(out), 15.0)
    }

    @Test
    fun `the tempo reaches FFmpeg as a fraction of whole numbers, which reads the same in every locale`() {
        assertEquals("tempo=2000000/1000000", Tempo.tempoArgument(2.0))
        assertEquals("tempo=500000/1000000", Tempo.tempoArgument(0.5))
        assertEquals("tempo=1333333/1000000", Tempo.tempoArgument(1.3333333))
        assertEquals(false, Tempo.tempoArgument(1.25).contains('.') || Tempo.tempoArgument(1.25).contains(','))
    }

    /** The largest step between two samples of the left channel: a smooth tone's own, or a gap's click. */
    private fun largestStep(pcm: ByteArray): Int {
        val buffer = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        return (1 until pcm.size / 4).maxOf { kotlin.math.abs(buffer.getShort(it * 4) - buffer.getShort((it - 1) * 4)) }
    }

    /** [pcm] at 1.005, then [pcm] again after the speed went to [to] by [change]. */
    private fun changed(pcm: ByteArray, to: Float, change: (Tempo, Float) -> Unit): ByteArray = Tempo().use {
        it.speed = 1.005f
        val first = stretch(it, pcm)
        change(it, to)
        first + stretch(it, pcm)
    }

    @Test
    fun `a small change taken in on the fly loses none of the sound the filter holds back, and clicks nowhere`() {
        val pcm = tone(440.0, 2.0)
        // The 440 Hz tone's own largest step between samples: anything above it is a gap.
        val smooth = largestStep(Tempo().use { it.speed = 1.005f; stretch(it, pcm + pcm) })
        // What the filter holds back at any moment (handed out with later calls).
        val held = 2 / 1.005 - Tempo().use { it.speed = 1.005f; stretch(it, pcm) }.size / 4.0 / MediaReader.SAMPLE_RATE
        val glided = changed(pcm, 1.004f) { tempo, to -> tempo.glide(to) }
        val missing = 2 / 1.005 + 2 / 1.004 - glided.size / 4.0 / MediaReader.SAMPLE_RATE
        // Only what it still holds at the end is missing; started afresh, what it held at the change would be too.
        assertEquals(held, missing, 0.003)
        assertEquals(smooth, largestStep(glided))
        assertTrue(largestStep(changed(pcm, 1.004f) { tempo, to -> tempo.speed = to }) > smooth * 3)
    }

    @Test
    fun `back to normal speed by a small change the filter keeps running, so what it held does not click away`() {
        val pcm = tone(440.0, 2.0)
        val smooth = largestStep(Tempo().use { it.speed = 1.005f; stretch(it, pcm + pcm) })
        assertEquals(smooth, largestStep(changed(pcm, 1f) { tempo, to -> tempo.glide(to) }))
    }
}
