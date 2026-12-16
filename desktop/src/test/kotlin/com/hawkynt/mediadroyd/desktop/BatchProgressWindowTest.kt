package com.hawkynt.mediadroyd.desktop

import org.junit.Assert.assertEquals
import org.junit.Test

class BatchProgressWindowTest {
    @Test
    fun `times read as minutes and seconds, with hours once there are any`() {
        assertEquals("0:00", duration(0))
        assertEquals("2:03", duration(123_456))
        assertEquals("44:00", duration(2_640_000))
        assertEquals("1:14:55", duration(4_495_000))
    }
}
