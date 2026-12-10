package com.hawkynt.mediadroyd.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PrepareRecipeTest {
    private val realsr = PictureAdjustment(upscaler = PictureAdjustment.Upscaler.REALSR)

    @Test
    fun `a light picture is not worth preparing`() {
        assertNull(PrepareRecipe.of(PictureAdjustment()))
        assertNull(PrepareRecipe.of(PictureAdjustment(upscaler = PictureAdjustment.Upscaler.FSR)))
        assertNull(PrepareRecipe.of(PictureAdjustment(interpolation = PictureAdjustment.Interpolation.MOTION)))
        assertNotNull(PrepareRecipe.why(PictureAdjustment()))
    }

    @Test
    fun `a neural upscaler or in-between network is prepared, four times or twice the pictures`() {
        val up = PrepareRecipe.of(realsr)!!
        assertEquals(4, up.scale)
        assertEquals(1, up.picturesPerFrame)
        val smooth = PrepareRecipe.of(PictureAdjustment(interpolation = PictureAdjustment.Interpolation.DAIN))!!
        assertEquals(1, smooth.scale)
        assertEquals(2, smooth.picturesPerFrame)
        assertNull(smooth.enlarger)
    }

    @Test
    fun `deinterlacing before the network is baked in, both fields doubling the pictures`() {
        val recipe = PrepareRecipe.of(
            realsr.copy(deinterlace = PictureAdjustment.Deinterlace.BWDIF, fieldRate = true),
        )!!
        assertEquals(PictureAdjustment.Deinterlace.BWDIF, recipe.deinterlace)
        assertEquals(2, recipe.picturesPerFrame)
    }

    @Test
    fun `deinterlacing that runs only live keeps the film from being prepared`() {
        val film = realsr.copy(deinterlace = PictureAdjustment.Deinterlace.FILM)
        assertNull(PrepareRecipe.of(film))
        assertNotNull(PrepareRecipe.why(film))
    }

    @Test
    fun `what is baked in is taken out of the live picture, the rest stays`() {
        val picture = realsr.copy(
            deinterlace = PictureAdjustment.Deinterlace.YADIF,
            interpolation = PictureAdjustment.Interpolation.RIFE,
            saturation = 1.3f,
            upscalerStrength = 0.8f,
        )
        val left = PrepareRecipe.of(picture)!!.remaining(picture)
        assertEquals(PictureAdjustment.Deinterlace.OFF, left.deinterlace)
        assertEquals(PictureAdjustment.Interpolation.OFF, left.interpolation)
        assertEquals(PictureAdjustment.Upscaler.STANDARD, left.upscaler)
        assertEquals(1.3f, left.saturation)
    }

    @Test
    fun `another picture is another key`() {
        val a = PrepareRecipe.of(realsr)!!
        val b = PrepareRecipe.of(realsr.copy(interpolation = PictureAdjustment.Interpolation.RIFE))!!
        val c = PrepareRecipe.of(realsr.copy(saturation = 2f))!!
        assertNotEquals(a.key, b.key)
        assertEquals(a.key, c.key)
        assertEquals("RealSR, RIFE", b.label)
    }
}
