package com.hawkynt.mediadroyd.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CastCatchUpTest {
    @Test
    fun `close enough behind, the TV plays at its own speed`() {
        val catchUp = CastCatchUp()
        assertNull(catchUp.rate(behindMs = 4_000, receiverRate = 1f))
    }

    @Test
    fun `far behind, the TV plays a little faster`() {
        val catchUp = CastCatchUp()
        assertEquals(CastCatchUp.FASTER, catchUp.rate(behindMs = 7_000, receiverRate = 1f))
    }

    @Test
    fun `it keeps the faster speed it was given`() {
        val catchUp = CastCatchUp()
        catchUp.rate(behindMs = 7_000, receiverRate = 1f)
        assertNull(catchUp.rate(behindMs = 6_000, receiverRate = CastCatchUp.FASTER))
    }

    @Test
    fun `caught up, the TV plays at its own speed again`() {
        val catchUp = CastCatchUp()
        catchUp.rate(behindMs = 7_000, receiverRate = 1f)
        assertEquals(1f, catchUp.rate(behindMs = 3_000, receiverRate = CastCatchUp.FASTER))
        assertNull(catchUp.rate(behindMs = 3_000, receiverRate = 1f))
    }

    @Test
    fun `the receiver dropping the speed near its own limit ends the catching up`() {
        val catchUp = CastCatchUp()
        catchUp.rate(behindMs = 7_000, receiverRate = 1f)
        assertNull(catchUp.rate(behindMs = 3_800, receiverRate = 1f))
        assertNull(catchUp.rate(behindMs = 3_900, receiverRate = 1f))
    }

    @Test
    fun `still far behind when the receiver dropped the speed, as on play, it is asked again`() {
        val catchUp = CastCatchUp()
        catchUp.rate(behindMs = 7_000, receiverRate = 1f)
        assertEquals(CastCatchUp.FASTER, catchUp.rate(behindMs = 6_500, receiverRate = 1f))
    }

    @Test
    fun `fallen behind again, after a stall, it catches up again`() {
        val catchUp = CastCatchUp()
        catchUp.rate(behindMs = 7_000, receiverRate = 1f)
        catchUp.rate(behindMs = 3_800, receiverRate = 1f)
        assertEquals(CastCatchUp.FASTER, catchUp.rate(behindMs = 8_000, receiverRate = 1f))
    }
}
