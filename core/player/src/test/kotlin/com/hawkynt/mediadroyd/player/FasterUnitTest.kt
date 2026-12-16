package com.hawkynt.mediadroyd.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FasterUnitTest {
    private var now = 0L

    private inner class Unit(val name: String, val ms: Long, val fails: Boolean = false) : AutoCloseable {
        var closed = false
        var runs = 0

        fun run(x: Int): String? {
            runs++
            now += ms
            return if (fails) null else "$name:$x"
        }

        override fun close() {
            closed = true
        }
    }

    @Test
    fun `the first run goes to both, the faster one is kept and the other closed`() {
        val gpu = Unit("gpu", 3400)
        val cpu = Unit("cpu", 2200)
        val pick = FasterUnit(listOf(gpu, cpu)) { now }
        assertEquals("cpu:1", pick.run { it.run(1) })
        assertTrue(gpu.closed)
        assertEquals("cpu:2", pick.run { it.run(2) })
        assertEquals(1, gpu.runs)
        assertEquals(2, cpu.runs)
        assertEquals(cpu, pick.chosen)
    }

    @Test
    fun `a unit that fails is never kept`() {
        val gpu = Unit("gpu", 100, fails = true)
        val cpu = Unit("cpu", 2200)
        val pick = FasterUnit(listOf(gpu, cpu)) { now }
        assertEquals("cpu:1", pick.run { it.run(1) })
        assertTrue(gpu.closed)
    }

    @Test
    fun `a single unit is used as it is`() {
        val cpu = Unit("cpu", 10)
        val pick = FasterUnit(listOf(cpu)) { now }
        assertEquals("cpu:1", pick.run { it.run(1) })
        assertEquals(1, cpu.runs)
    }

    @Test
    fun `where every unit fails the run fails and nothing is kept`() {
        val pick = FasterUnit(listOf(Unit("a", 1, true), Unit("b", 1, true))) { now }
        assertNull(pick.run { it.run(1) })
        assertNull(pick.chosen)
    }

    @Test
    fun `closing closes whatever is still open`() {
        val gpu = Unit("gpu", 1)
        val cpu = Unit("cpu", 2)
        FasterUnit(listOf(gpu, cpu)) { now }.close()
        assertTrue(gpu.closed && cpu.closed)
    }
}
