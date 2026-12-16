package com.hawkynt.mediadroyd.desktop

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ClosingDeadlineTest {

    @Test
    fun `given shutting down hangs, the app is ended once the deadline passes`() {
        val ended = CountDownLatch(1)
        val deadline = ClosingDeadline.start(afterMs = 50) { ended.countDown() }
        assertTrue(deadline.isDaemon)
        assertTrue(ended.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun `before the deadline nothing is ended`() {
        val ended = CountDownLatch(1)
        val deadline = ClosingDeadline.start(afterMs = 10_000) { ended.countDown() }
        assertFalse(ended.await(100, TimeUnit.MILLISECONDS))
        deadline.interrupt()
    }
}
