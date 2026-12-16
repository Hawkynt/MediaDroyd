package com.hawkynt.mediadroyd.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AacLeadInTest {
    @Test
    fun `the click is a single loud frame in silence, in every channel`() {
        val click = AacLeadIn.click(channels = 2)
        assertEquals(AacLeadIn.FRAMES * 2, click.size)
        val loud = click.indices.filter { click[it].toInt() != 0 }
        assertEquals(listOf(AacLeadIn.CLICK_AT * 2, AacLeadIn.CLICK_AT * 2 + 1), loud)
    }

    @Test
    fun `given the click came back 2048 samples late, the lead-in is 2048`() {
        val decoded = ShortArray(AacLeadIn.FRAMES * 2)
        val at = AacLeadIn.CLICK_AT + 2048
        // Smeared by the codec: a softer ring either side of the peak, and the peak a little lower than sent.
        for ((offset, value) in listOf(-2 to 900, -1 to -4_000, 0 to 15_000, 1 to -6_000, 2 to 1_200)) {
            decoded[(at + offset) * 2] = value.toShort()
            decoded[(at + offset) * 2 + 1] = value.toShort()
        }
        assertEquals(2048, AacLeadIn.of(decoded, channels = 2))
    }

    @Test
    fun `a click heard in one channel only still counts`() {
        val decoded = ShortArray(AacLeadIn.FRAMES * 2)
        decoded[(AacLeadIn.CLICK_AT + 1024) * 2 + 1] = (-12_000).toShort()
        assertEquals(1024, AacLeadIn.of(decoded, channels = 2))
    }

    @Test
    fun `silence back, or a click earlier than sent, is no measurement`() {
        assertNull(AacLeadIn.of(ShortArray(AacLeadIn.FRAMES * 2), channels = 2))
        val early = ShortArray(AacLeadIn.FRAMES * 2)
        early[(AacLeadIn.CLICK_AT - 10) * 2] = 15_000
        assertNull(AacLeadIn.of(early, channels = 2))
    }

    @Test
    fun `the lead-in in microseconds at the stream's rate`() {
        assertEquals(42_667L, AacLeadIn.micros(2048, 48_000))
        assertEquals(0L, AacLeadIn.micros(0, 48_000))
    }
}
