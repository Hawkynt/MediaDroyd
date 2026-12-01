package com.hawkynt.mediadroyd.cast

import org.junit.Assert.assertEquals
import org.junit.Test

class CastPictureProfileTest {
    @Test
    fun `the Ultra can carry sixty frames per second at full HD`() {
        assertEquals(CastPictureProfile.FULL_HD, CastPictureProfile.forModel("Chromecast Ultra"))
    }

    @Test
    fun `older and unrecognized models use a lower encoder load`() {
        assertEquals(CastPictureProfile.HD, CastPictureProfile.forModel("Chromecast"))
        assertEquals(CastPictureProfile.HD_30, CastPictureProfile.forModel("Google Nest Hub Max"))
        assertEquals(CastPictureProfile.HD_30, CastPictureProfile.forModel(null))
    }
}
