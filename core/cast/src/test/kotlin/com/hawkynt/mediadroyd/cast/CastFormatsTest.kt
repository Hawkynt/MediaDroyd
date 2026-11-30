package com.hawkynt.mediadroyd.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CastFormatsTest {
    @Test
    fun `what the Default Media Receiver plays is announced with its type`() {
        assertEquals("video/mp4", CastFormats.contentType("/m/Heat.mp4"))
        assertEquals("video/mp4", CastFormats.contentType("/m/Heat.M4V"))
        assertEquals("video/webm", CastFormats.contentType("smb://nas/a.webm"))
        assertEquals("video/x-matroska", CastFormats.contentType("/m/Coco (2017).mkv"))
        assertEquals("video/mp2t", CastFormats.contentType("/rec/news.ts"))
    }

    @Test
    fun `what it cannot play is not sent`() {
        assertNull(CastFormats.contentType("/m/Garfield Gets Real (2007).avi"))
        assertNull(CastFormats.contentType("/m/old.wmv"))
        assertNull(CastFormats.contentType("/m/noextension"))
    }
}
