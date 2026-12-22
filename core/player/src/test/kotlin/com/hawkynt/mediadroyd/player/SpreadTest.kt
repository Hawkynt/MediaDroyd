package com.hawkynt.mediadroyd.player

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.atomic.AtomicIntegerArray

class SpreadTest {
    @Test
    fun `shared across threads, every pixel is worked on once, small jobs on the calling thread alone`() {
        for (count in listOf(0, 1, 1_023, 50_000, 64_001)) {
            val seen = AtomicIntegerArray(count)
            Spread.across(4).over(count) { from, to -> for (i in from until to) seen.incrementAndGet(i) }
            for (i in 0 until count) assertEquals("pixel $i of $count", 1, seen.get(i))
        }
        val caller = Thread.currentThread()
        var elsewhere = false
        Spread.across(4).over(Spread.LEAST - 1) { _, _ -> if (Thread.currentThread() !== caller) elsewhere = true }
        assertEquals(false, elsewhere)
    }
}
