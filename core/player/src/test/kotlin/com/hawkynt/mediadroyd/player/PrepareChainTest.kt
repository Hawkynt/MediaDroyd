package com.hawkynt.mediadroyd.player

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class PrepareChainTest {
    private fun frame(timeUs: Long, value: Int, w: Int = 12, h: Int = 12) =
        PrepareFrame(timeUs, w, h, ByteArray(w * h * 4) { if (it % 4 == 3) -1 else value.toByte() })

    /** Enlarges by repeating each pixel, makes in-betweens as the average: what the networks stand for here. */
    private class Fake(val scale: Int) : PrepareSteps {
        val betweens = mutableListOf<Long>()

        override fun enlarge(frame: PrepareFrame): PrepareFrame {
            val w = frame.width * scale
            val h = frame.height * scale
            val out = ByteArray(w * h * 4)
            for (y in 0 until h) for (x in 0 until w) for (c in 0 until 4) {
                out[(y * w + x) * 4 + c] = frame.rgba[((y / scale) * frame.width + x / scale) * 4 + c]
            }
            return PrepareFrame(frame.timeUs, w, h, out)
        }

        override fun between(earlier: PrepareFrame, later: PrepareFrame, timeUs: Long): PrepareFrame {
            betweens += timeUs
            val out = ByteArray(earlier.rgba.size) {
                (((earlier.rgba[it].toInt() and 0xFF) + (later.rgba[it].toInt() and 0xFF)) / 2).toByte()
            }
            return PrepareFrame(timeUs, earlier.width, earlier.height, out)
        }
    }

    private fun recipe(
        deinterlace: PictureAdjustment.Deinterlace = PictureAdjustment.Deinterlace.OFF,
        fieldRate: Boolean = false,
        interpolation: PictureAdjustment.Interpolation = PictureAdjustment.Interpolation.OFF,
        enlarger: NeuralEnlarging.Choice? = null,
        strength: Float = 1f,
    ) = PrepareRecipe(deinterlace, fieldRate, interpolation, enlarger, strength)

    private val realsr = NeuralEnlarging.choice(PictureAdjustment(upscaler = PictureAdjustment.Upscaler.REALSR))

    @Test
    fun `every frame enlarged by the network, in order, at its own time`() {
        val out = mutableListOf<PrepareFrame>()
        val chain = PrepareChain(recipe(enlarger = realsr), Fake(4), out::add)
        listOf(0L, 40_000L, 80_000L).forEach { chain.push(frame(it, 100)) }
        chain.finish()
        assertEquals(listOf(0L, 40_000L, 80_000L), out.map { it.timeUs })
        assertEquals(48, out[0].width)
        assertEquals(100, out[0].rgba[0].toInt())
    }

    @Test
    fun `an in-between halfway between each frame and the next, the last frame alone`() {
        val out = mutableListOf<PrepareFrame>()
        val fake = Fake(1)
        val chain = PrepareChain(recipe(interpolation = PictureAdjustment.Interpolation.RIFE), fake, out::add)
        chain.push(frame(0, 0))
        chain.push(frame(40_000, 100))
        chain.push(frame(80_000, 200))
        chain.finish()
        assertEquals(listOf(0L, 20_000L, 40_000L, 60_000L, 80_000L), out.map { it.timeUs })
        assertEquals(50, out[1].rgba[0].toInt() and 0xFF)
        assertEquals(150, out[3].rgba[0].toInt() and 0xFF)
    }

    @Test
    fun `both fields each a picture of their own, the second half a frame later`() {
        val out = mutableListOf<PrepareFrame>()
        val chain = PrepareChain(
            recipe(deinterlace = PictureAdjustment.Deinterlace.BWDIF, fieldRate = true),
            Fake(1),
            out::add,
        )
        listOf(0L, 40_000L, 80_000L).forEach { chain.push(frame(it, 77)) }
        chain.finish()
        assertEquals(listOf(0L, 20_000L, 40_000L, 60_000L, 80_000L, 100_000L), out.map { it.timeUs })
        // A flat picture stays flat whichever field is rebuilt.
        out.forEach { f -> assertTrue((0 until 144).all { f.rgba[it * 4].toInt() == 77 }) }
    }

    @Test
    fun `the temporal methods rebuild the same field as the CPU reference`() {
        val w = 12
        val h = 12
        val frames = (0 until 3).map { t ->
            PrepareFrame(t * 40_000L, w, h, ByteArray(w * h * 4) { ((it * 7 + t * 31) % 251).toByte() })
        }
        val out = mutableListOf<PrepareFrame>()
        val chain = PrepareChain(recipe(deinterlace = PictureAdjustment.Deinterlace.YADIF), Fake(1), out::add)
        frames.forEach(chain::push)
        chain.finish()
        fun plane(f: PrepareFrame, c: Int) =
            Deinterlacer.Plane(w, h, IntArray(w * h) { f.rgba[it * 4 + c].toInt() and 0xFF })
        val expected = Deinterlacer.deinterlace(
            Deinterlacer.Method.YADIF, plane(frames[0], 1), plane(frames[1], 1), plane(frames[2], 1), false, true,
        )
        assertArrayEquals(expected.pixels, IntArray(w * h) { out[1].rgba[it * 4 + 1].toInt() and 0xFF })
    }

    @Test
    fun `bob keeps one field and fills the other from the lines around it`() {
        val w = 12
        val h = 12
        // Even rows 0, odd rows 200: the top field first keeps the even rows.
        val combed = PrepareFrame(0, w, h, ByteArray(w * h * 4) { if ((it / 4 / w) % 2 == 0) 0 else 200.toByte() })
        val out = mutableListOf<PrepareFrame>()
        val chain = PrepareChain(recipe(deinterlace = PictureAdjustment.Deinterlace.BOB), Fake(1), out::add)
        chain.push(combed)
        chain.finish()
        assertEquals(0, out.single().rgba[(1 * w) * 4].toInt() and 0xFF)
    }

    @Test
    fun `under full strength the network shares the picture with plain scaling`() {
        val out = mutableListOf<PrepareFrame>()
        val steps = object : PrepareSteps {
            override fun enlarge(frame: PrepareFrame) =
                PrepareFrame(frame.timeUs, frame.width * 4, frame.height * 4, ByteArray(frame.width * frame.height * 64))
            override fun between(earlier: PrepareFrame, later: PrepareFrame, timeUs: Long) = earlier
        }
        val chain = PrepareChain(recipe(enlarger = realsr, strength = 0.25f), steps, out::add)
        chain.push(frame(0, 200))
        chain.finish()
        // A quarter of black, three quarters of the flat 200.
        assertEquals(150, out.single().rgba[0].toInt() and 0xFF)
    }

    @Test(expected = PrepareFailed::class)
    fun `a network failing stops the preparation`() {
        val failing = object : PrepareSteps {
            override fun enlarge(frame: PrepareFrame): PrepareFrame? = null
            override fun between(earlier: PrepareFrame, later: PrepareFrame, timeUs: Long): PrepareFrame? = null
        }
        PrepareChain(recipe(enlarger = realsr), failing) {}.push(frame(0, 1))
    }

    @Test
    fun `a network's RGB answer becomes an opaque frame`() {
        val rgb = ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4, 5, 6))
        val f = PrepareFrame.fromRgb(5, 2, 1, rgb)
        assertArrayEquals(byteArrayOf(1, 2, 3, -1, 4, 5, 6, -1), f.rgba)
    }
}
