package com.hawkynt.mediadroyd.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WebVttTest {

    @Test
    fun `SubRip becomes WebVTT, its times with a full stop`() {
        val srt = "\uFEFF1\r\n00:00:01,000 --> 00:00:02,500\r\nHallo\r\nWelt\r\n\r\n" +
            "2\r\n01:02:03,040 --> 01:02:04,000\r\n<i>Tschüss</i>\r\n"
        assertEquals(
            "WEBVTT\n\n1\n00:00:01.000 --> 00:00:02.500\nHallo\nWelt\n\n" +
                "2\n01:02:03.040 --> 01:02:04.000\n<i>Tschüss</i>\n",
            WebVtt.from("e4.de.srt", srt),
        )
    }

    @Test
    fun `WebVTT stays as it is`() {
        val vtt = "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nHallo\n"
        assertEquals(vtt, WebVtt.from("e4.en.VTT", vtt))
    }

    @Test
    fun `ASS keeps its lines and their times, not their looks, drawings or comments`() {
        val ass = """
            [Script Info]
            Title: Test

            [V4+ Styles]
            Format: Name, Fontname, Fontsize
            Style: Default,Arial,20

            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:05.20,0:00:07.00,Default,,0,0,0,,{\an8\b1}Oben, fett,\Nund weiter
            Comment: 0,0:00:06.00,0:00:07.00,Default,,0,0,0,,nicht zu sehen
            Dialogue: 0,0:00:03.00,0:00:04.00,Sign,,0,0,0,,{\p1}m 0 0 l 100 0 100 100{\p0}
            Dialogue: 0,1:00:00.05,1:00:01.00,Default,,0,0,0,,Erst\hdann
        """.trimIndent()
        assertEquals(
            "WEBVTT\n\n00:00:05.200 --> 00:00:07.000\nOben, fett,\nund weiter\n\n" +
                "01:00:00.050 --> 01:00:01.000\nErst dann\n",
            WebVtt.from("e4.ass", ass),
        )
    }

    @Test
    fun `what it does not know is no subtitle for the TV`() {
        assertNull(WebVtt.from("e4.sub", "{1}{2}Hallo"))
    }
}
