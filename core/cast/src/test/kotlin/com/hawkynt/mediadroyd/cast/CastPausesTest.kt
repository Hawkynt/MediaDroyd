package com.hawkynt.mediadroyd.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CastPausesTest {
    @Test
    fun `the film plays up to the pause and stands from it`() {
        val pauses = CastPauses()
        pauses.pause(10_000)
        assertTrue(pauses.playingAt(9_000))
        assertFalse(pauses.playingAt(10_000))
        assertFalse(pauses.playingAt(50_000))
    }

    @Test
    fun `the film plays again from the resume on`() {
        val pauses = CastPauses()
        pauses.pause(10_000)
        pauses.resume(40_000)
        assertFalse(pauses.playingAt(39_999))
        assertTrue(pauses.playingAt(40_000))
        assertTrue(pauses.playingAt(9_999))
    }

    @Test
    fun `every pause is remembered while its segments may still arrive`() {
        val pauses = CastPauses()
        pauses.pause(10_000)
        pauses.resume(20_000)
        pauses.pause(25_000)
        pauses.resume(30_000)
        assertFalse(pauses.playingAt(15_000))
        assertTrue(pauses.playingAt(22_000))
        assertFalse(pauses.playingAt(27_000))
    }

    @Test
    fun `played time leaves the paused stretches out`() {
        val pauses = CastPauses()
        assertEquals(5_000L, pauses.playedUs(0, 5_000))
        pauses.pause(10_000)
        assertEquals(2_000L, pauses.playedUs(8_000, 60_000))
        pauses.resume(40_000)
        assertEquals(7_000L, pauses.playedUs(8_000, 45_000))
        assertEquals(3_000L, pauses.playedUs(42_000, 45_000))
    }

    @Test
    fun `a second pause or resume in a row changes nothing`() {
        val pauses = CastPauses()
        pauses.pause(10_000)
        pauses.pause(12_000)
        pauses.resume(20_000)
        pauses.resume(22_000)
        assertFalse(pauses.playingAt(11_000))
        assertTrue(pauses.playingAt(21_000))
        assertEquals(1_000L, pauses.playedUs(9_000, 20_000))
    }
}
