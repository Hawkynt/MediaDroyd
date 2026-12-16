package com.hawkynt.mediadroyd.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CastLipSyncTest {
    private val ms = 1_000_000L
    private val refreshNs = 16_666_667L
    private val frameNs = 41_708_333L

    /** Within a microsecond: the clocks are counted in ns, the stamps in µs. */
    private fun assertNear(expected: Long, actual: Long?) = assertEquals(expected.toDouble(), actual!!.toDouble(), 1.0)

    /**
     * A film at 24 frames a second released from 0 on, its sound heard [heardAfterNs] after each frame's release; the
     * stage drawing every refresh what was released [drawnLagNs] before the system took the picture, and the system
     * composing it [composedAfterNs] later. Returns each composed picture's stamp, in µs.
     */
    private fun play(
        sync: CastLipSync,
        refreshes: Int,
        heardAfterNs: Long = 70 * ms,
        drawnLagNs: Long = 60 * ms,
        composedAfterNs: Long = 4 * ms,
        startNs: Long = 1_000 * ms,
        drawnAfterComposing: Boolean = false,
    ): List<Pair<Long, Long>> {
        val stamps = mutableListOf<Pair<Long, Long>>()
        var released = 0
        for (k in 0 until refreshes) {
            val now = startNs + k * refreshNs
            while (released * frameNs <= now + 50 * ms) {
                sync.released(released * frameNs, released * frameNs / 1000)
                released++
            }
            sync.heard(now, (now - heardAfterNs) / 1000)
            val latch = now
            sync.drawn(latch, latch - drawnLagNs)
            // Drawn and taken only after this composition, yet known by the time its picture is stamped.
            if (drawnAfterComposing) sync.drawn(latch + composedAfterNs + 4 * ms, latch - 30 * ms)
            val composed = (latch + composedAfterNs) / 1000
            stamps += composed to sync.stamp(composed)
        }
        return stamps
    }

    @Test
    fun `given each picture shows the film a little earlier than its sound, its stamp moves to its sound's`() {
        val sync = CastLipSync()
        val (composed, stamp) = play(sync, refreshes = 300).last()
        // Shown: 60 ms before the latch; heard 70 ms after release: due 10 ms after the latch, 6 ms after composing.
        assertNear(6_000L, stamp - composed)
        assertNear(6_000L, sync.correctionUs)
    }

    @Test
    fun `the picture counted is the one the system took, not one drawn after it`() {
        val sync = CastLipSync()
        play(sync, refreshes = 300, drawnAfterComposing = true)
        assertNear(6_000L, sync.correctionUs)
    }

    @Test
    fun `the sound delay chosen moves the picture earlier by as much`() {
        val sync = CastLipSync(soundDelayUs = { 20_000L })
        play(sync, refreshes = 300)
        assertNear(-14_000L, sync.correctionUs)
    }

    @Test
    fun `nothing is corrected before enough pictures were matched to their sound`() {
        val sync = CastLipSync()
        val stamps = play(sync, refreshes = 3)
        stamps.forEach { (composed, stamp) -> assertEquals(composed, stamp) }
        assertNull(sync.correctionUs)
    }

    @Test
    fun `while paused the sound stands still and the correction is kept as it was`() {
        val sync = CastLipSync()
        play(sync, refreshes = 300)
        val paused = 1_000 * ms + 300 * refreshNs
        val heldPts = (paused - 70 * ms) / 1000
        repeat(200) { k ->
            val now = paused + k * refreshNs
            sync.heard(now, heldPts)
            sync.drawn(now, paused - 60 * ms)
            sync.stamp((now + 4 * ms) / 1000)
        }
        assertNear(6_000L, sync.correctionUs)
    }

    @Test
    fun `a change in the lag is followed gradually, never in one jump`() {
        val sync = CastLipSync()
        play(sync, refreshes = 300)
        val later = play(sync, refreshes = 2, heardAfterNs = 100 * ms, startNs = 1_000 * ms + 300 * refreshNs)
        val step = later.last().let { (composed, stamp) -> stamp - composed } - 6_000L
        assert(step in -1..CastLipSync.STEP_US + 1) { "moved $step µs at once" }
        play(sync, refreshes = 600, heardAfterNs = 100 * ms, startNs = 1_000 * ms + 302 * refreshNs)
        assertNear(36_000L, sync.correctionUs)
    }

    @Test
    fun `a film at speed is looked up by its own pace`() {
        val sync = CastLipSync()
        var released = 0
        val speed = 1.75
        for (k in 0 until 300) {
            val now = 1_000 * ms + k * refreshNs
            while (released * frameNs / speed <= now + 50 * ms) {
                sync.released((released * frameNs / speed).toLong(), released * frameNs / 1000)
                released++
            }
            // Heard 70 ms of the phone's time after release, at 1.75 film seconds a second.
            sync.heard(now, ((now - 70 * ms) * speed / 1000).toLong())
            sync.drawn(now, now - 60 * ms)
            sync.stamp((now + 4 * ms) / 1000)
        }
        assertEquals(6_000.0, sync.correctionUs!!.toDouble(), 50.0)
    }
}
