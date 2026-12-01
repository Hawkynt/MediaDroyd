package com.hawkynt.mediadroyd.cast

import org.junit.Assert.assertEquals
import org.junit.Test

class CastLivePositionTest {
    @Test
    fun `receiver time maps to the movie frame being watched even after a speed change`() {
        val position = CastLivePosition()
        position.mark(0, 60_000, 1.75f)
        position.mark(1_000, 61_750, 1.75f)
        position.mark(2_000, 63_500, 1f)

        assertEquals(60_875L, position.at(500))
        assertEquals(62_625L, position.at(1_500))
        assertEquals(63_750L, position.at(2_250))
    }

    @Test
    fun `a restarted live stream maps from zero at the new seek target`() {
        val position = CastLivePosition()
        assertEquals(null, position.at(3_000))
        position.mark(0, 500_000, 2f)
        assertEquals(500_000L, position.at(0))
    }
}
