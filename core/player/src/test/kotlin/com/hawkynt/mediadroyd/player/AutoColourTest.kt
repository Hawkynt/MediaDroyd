package com.hawkynt.mediadroyd.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.pow

class AutoColourTest {
    /** A 64 × 36 frame: a grey ramp across, each grey g turned into [r], [g], [b] by the channel's share. */
    private fun ramp(from: Int, to: Int, r: Float = 1f, g: Float = 1f, b: Float = 1f): PrepareFrame {
        val w = 64
        val h = 36
        val rgba = ByteArray(w * h * 4)
        for (y in 0 until h) for (x in 0 until w) {
            val v = from + (to - from) * x / (w - 1)
            val i = (y * w + x) * 4
            rgba[i] = (v * r).toInt().coerceIn(0, 255).toByte()
            rgba[i + 1] = (v * g).toInt().coerceIn(0, 255).toByte()
            rgba[i + 2] = (v * b).toInt().coerceIn(0, 255).toByte()
            rgba[i + 3] = -1
        }
        return PrepareFrame(0, w, h, rgba)
    }

    /** Where the stage's last pass takes level [v] (0..1) with [c]'s brightness, contrast and gamma. */
    private fun shown(v: Float, c: AutoColour.Correction): Float {
        val u = c.applyTo(PictureAdjustment()).shaderUniforms()
        return ((v - 0.5f) * u.contrast + 0.5f + u.brightness).coerceIn(0f, 1f).pow(u.inverseGamma)
    }

    @Test
    fun `a picture already using the whole range is left as it is`() {
        val c = AutoColour.measure(listOf(ramp(0, 255)))
        assertEquals(1f, c.contrast, 0.02f)
        assertEquals(0f, c.brightness, 0.02f)
        assertEquals(1f, c.gamma, 0.02f)
        assertEquals(ColourBalance.D65_KELVIN, c.temperature, 60f)
        assertEquals(0f, c.tint, 0.05f)
    }

    @Test
    fun `a washed-out picture is stretched towards the whole range, gently`() {
        val c = AutoColour.measure(listOf(ramp(70, 180)))
        assertTrue("contrast ${c.contrast}", c.contrast > 1.3f && c.contrast <= AutoColour.MOST_CONTRAST)
        val dark = shown(70 / 255f, c)
        val light = shown(180 / 255f, c)
        assertTrue("darkest now $dark", dark < 0.2f)
        assertTrue("lightest now $light", light > 0.8f)
    }

    @Test
    fun `a dark picture keeps its blacks and has its middle lifted a little`() {
        val c = AutoColour.measure(listOf(ramp(0, 80)))
        assertTrue("gamma ${c.gamma}", c.gamma > 1f && c.gamma <= AutoColour.MOST_GAMMA)
        assertTrue(shown(0f, c) < 0.03f)
    }

    @Test
    fun `a yellow cast is turned colder, partly, and its grey comes out nearer neutral`() {
        val c = AutoColour.measure(listOf(ramp(30, 230, r = 1f, g = 0.96f, b = 0.78f)))
        assertTrue("temperature ${c.temperature}", c.temperature > ColourBalance.D65_KELVIN + 300)
        assertTrue(c.temperature <= ColourBalance.D65_KELVIN + AutoColour.MOST_KELVIN)
        val m = ColourBalance.whiteMatrix(c.temperature, c.tint)
        val grey = floatArrayOf(1f, 0.96f, 0.78f).map { (it * 0.5f).pow(2.4f) }
        val out = FloatArray(3) { r -> m[r * 3] * grey[0] + m[r * 3 + 1] * grey[1] + m[r * 3 + 2] * grey[2] }
        val before = (grey.max() - grey.min()) / grey.average().toFloat()
        val after = (out.max() - out.min()) / out.average().toFloat()
        assertTrue("cast $before → $after", after < before * 0.75f)
    }

    @Test
    fun `a neutral grey picture gets no colour correction`() {
        val c = AutoColour.measure(listOf(ramp(20, 235)))
        assertTrue(abs(c.temperature - ColourBalance.D65_KELVIN) < 60f && abs(c.tint) < 0.05f)
    }

    @Test
    fun `black frames alone change nothing`() {
        assertEquals(AutoColour.Correction.None, AutoColour.measure(listOf(ramp(0, 2))))
        assertEquals(AutoColour.Correction.None, AutoColour.measure(emptyList()))
    }

    @Test
    fun `a scene lit warm on purpose is only nudged, never turned cold`() {
        // Firelight: red and orange over dark brown, its mid-tones far from grey.
        val c = AutoColour.measure(listOf(ramp(10, 200, r = 1f, g = 0.55f, b = 0.3f)))
        assertTrue("temperature ${c.temperature}", c.temperature <= ColourBalance.D65_KELVIN + AutoColour.MOST_KELVIN)
        assertTrue("tint ${c.tint}", kotlin.math.abs(c.tint) <= AutoColour.MOST_TINT)
    }

    @Test
    fun `a night scene keeps its darkness`() {
        // Dark but with a real middle: blacks to a mid grey.
        val c = AutoColour.measure(listOf(ramp(0, 150)))
        assertEquals(1f, c.gamma, 0.01f)
    }
}
