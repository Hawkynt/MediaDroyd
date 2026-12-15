package com.hawkynt.mediadroyd.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Casting must never reach into a mirrored screen's playback, nor a mirrored screen into the cast. */
class CastScreensTest {
    private val rendered = CastScreens.renderedName("Schlafzimmer")
    private val mirrors = listOf("Cast Receiver", "Smart View", "Samsung Q60 Series (55)", "HDMI", "Overlay #1")

    @Test
    fun `only the app's own cast display counts as the rendered cast`() {
        assertTrue(CastScreens.isRendered(rendered))
        mirrors.forEach { assertFalse(it, CastScreens.isRendered(it)) }
    }

    @Test
    fun `without casting the second screen is the mirrored one, never the app's own cast display`() {
        assertEquals(1, CastScreens.pick(listOf(rendered, "Smart View"), casting = false))
        assertNull(CastScreens.pick(listOf(rendered), casting = false))
    }

    @Test
    fun `while casting the picture goes to the app's own cast display, never to a mirrored one`() {
        assertEquals(1, CastScreens.pick(listOf("Cast Receiver", rendered), casting = true))
        assertNull(CastScreens.pick(listOf("Cast Receiver", "Smart View"), casting = true))
    }

    @Test
    fun `only Google Home's 1080p screen cast is held to the frame rate it really carries`() {
        assertEquals(30_000f / 1001, CastScreens.mirrorStreamLimitHz("Cast Receiver", 1920, 1080, 60f))
        assertNull(CastScreens.mirrorStreamLimitHz("Cast Receiver", 1280, 720, 60f))
        assertNull(CastScreens.mirrorStreamLimitHz("Smart View", 1920, 1080, 60f))
        assertNull(CastScreens.mirrorStreamLimitHz("HDMI", 1920, 1080, 60f))
        assertNull(CastScreens.mirrorStreamLimitHz(rendered, 1920, 1080, 60f))
    }

    @Test
    fun `the corner pixel that keeps the cast's frames coming is drawn on the app's own cast display alone`() {
        assertTrue(CastScreens.keepFramesComing(rendered))
        mirrors.forEach { assertFalse(it, CastScreens.keepFramesComing(it)) }
    }
}
