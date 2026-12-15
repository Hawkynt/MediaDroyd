package com.hawkynt.mediadroyd.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CastCatchUpTest {
    @Test
    fun `close enough behind, the TV plays at its own speed`() {
        val catchUp = CastCatchUp()
        assertNull(catchUp.rate(behindMs = 8_000, receiverRate = 1f))
    }

    @Test
    fun `far behind, the TV plays a little faster`() {
        val catchUp = CastCatchUp()
        assertEquals(CastCatchUp.FASTER, catchUp.rate(behindMs = 9_000, receiverRate = 1f))
    }

    @Test
    fun `it keeps the faster speed it was given`() {
        val catchUp = CastCatchUp()
        catchUp.rate(behindMs = 9_000, receiverRate = 1f)
        assertNull(catchUp.rate(behindMs = 8_000, receiverRate = CastCatchUp.FASTER))
    }

    @Test
    fun `back at the cushion, the TV plays at its own speed again`() {
        val catchUp = CastCatchUp()
        catchUp.rate(behindMs = 9_000, receiverRate = 1f)
        assertEquals(1f, catchUp.rate(behindMs = 6_000, receiverRate = CastCatchUp.FASTER))
        assertNull(catchUp.rate(behindMs = 6_000, receiverRate = 1f))
    }

    @Test
    fun `the receiver dropping the speed close to the cushion ends the catching up`() {
        val catchUp = CastCatchUp()
        catchUp.rate(behindMs = 9_000, receiverRate = 1f)
        assertNull(catchUp.rate(behindMs = 7_000, receiverRate = 1f))
        assertNull(catchUp.rate(behindMs = 7_100, receiverRate = 1f))
    }

    @Test
    fun `still far behind when the receiver dropped the speed, as on play, it is asked again`() {
        val catchUp = CastCatchUp()
        catchUp.rate(behindMs = 9_000, receiverRate = 1f)
        assertEquals(CastCatchUp.FASTER, catchUp.rate(behindMs = 8_800, receiverRate = 1f))
    }

    @Test
    fun `after a stall the TV keeps a larger cushion and is not hurried back into the next`() {
        val catchUp = CastCatchUp()
        catchUp.rate(behindMs = 9_000, receiverRate = 1f)
        catchUp.stalled()
        assertEquals(1f, catchUp.rate(behindMs = 9_000, receiverRate = CastCatchUp.FASTER))
        assertNull(catchUp.rate(behindMs = 12_000, receiverRate = 1f))
        assertEquals(CastCatchUp.FASTER, catchUp.rate(behindMs = 13_000, receiverRate = 1f))
        assertEquals(1f, catchUp.rate(behindMs = 10_000, receiverRate = CastCatchUp.FASTER))
    }

    @Test
    fun `the cushion grows with every stall up to a limit`() {
        val catchUp = CastCatchUp()
        assertEquals(6_000L, catchUp.cushionMs)
        repeat(10) { catchUp.stalled() }
        assertEquals(20_000L, catchUp.cushionMs)
    }

    @Test
    fun `a cushion remembered from earlier casts is where the next one starts, within its bounds`() {
        assertEquals(14_000L, CastCatchUp(rememberedMs = 14_000).cushionMs)
        assertEquals(6_000L, CastCatchUp(rememberedMs = 1_000).cushionMs)
        assertEquals(20_000L, CastCatchUp(rememberedMs = 60_000).cushionMs)
    }

    @Test
    fun `an hour played without a stall takes a second off the cushion, never below the first`() {
        val catchUp = CastCatchUp(rememberedMs = 7_000)
        catchUp.played(3_599_000)
        assertEquals(7_000L, catchUp.cushionMs)
        catchUp.played(1_000)
        assertEquals(6_000L, catchUp.cushionMs)
        catchUp.played(3_600_000)
        assertEquals(6_000L, catchUp.cushionMs)
    }

    @Test
    fun `a stall starts the stall-free hour over`() {
        val catchUp = CastCatchUp()
        catchUp.played(3_000_000)
        catchUp.stalled()
        catchUp.played(3_000_000)
        assertEquals(10_000L, catchUp.cushionMs)
    }
}
