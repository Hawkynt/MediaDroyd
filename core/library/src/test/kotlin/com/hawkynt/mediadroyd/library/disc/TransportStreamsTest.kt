package com.hawkynt.mediadroyd.library.disc

import com.hawkynt.mediadroyd.library.LocalFile
import java.io.File
import java.util.zip.GZIPInputStream
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The program map of the test Blu-ray's clip (its first 64 source packets, as tsMuxer wrote them): the streams in the
 * order FFmpeg's `ffprobe` lists them — H.264 `0x1011`, AC-3 `0x1100` and `0x1101`, PGS `0x1200`.
 */
class TransportStreamsTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun programMapInFfmpegsOrder() {
        val head = File(folder.root, "head.m2ts").apply {
            val packed = TransportStreamsTest::class.java.getResourceAsStream("/disc/bd-head.m2ts.gz")!!
            writeBytes(GZIPInputStream(packed).readBytes())
        }
        assertEquals(
            listOf(
                TransportStreams.Entry(0x1011, 0x1b),
                TransportStreams.Entry(0x1100, 0x81),
                TransportStreams.Entry(0x1101, 0x81),
                TransportStreams.Entry(0x1200, 0x90),
            ),
            TransportStreams.program(LocalFile(head), BluRay.PACKET),
        )
    }

    @Test
    fun languagesFollowTheProgramMapInFfmpegsOrder() {
        val program = listOf(
            TransportStreams.Entry(0x1011, 0x1b),
            TransportStreams.Entry(0x1100, 0x83),
            TransportStreams.Entry(0x1101, 0x81),
            TransportStreams.Entry(0x1200, 0x90),
            TransportStreams.Entry(0x1201, 0x90),
        )
        val title = DiscTitle(
            DiscKind.BLU_RAY, 0, 1000, emptyList(), null,
            audio = listOf(DiscStream(0x1101, "ac3", "deu"), DiscStream(0x1100, "truehd", "eng")),
            subtitles = listOf(
                DiscStream(0x1201, "hdmv_pgs_subtitle", "fra"),
                DiscStream(0x1200, "hdmv_pgs_subtitle", "eng"),
            ),
            segments = emptyList(), seekPoints = emptyList(), pieces = emptyList(),
        )
        val a = TransportStreams.Kind.AUDIO
        val s = TransportStreams.Kind.SUBTITLE
        // FFmpeg's streams: the picture, both sounds, both subtitles, then the TrueHD stream's AC-3 core it adds.
        val kinds = listOf(TransportStreams.Kind.OTHER, a, a, s, s, a)
        assertEquals(
            mapOf(1 to "eng", 2 to "deu", 3 to "eng", 4 to "fra"),
            TransportStreams.languages(program, title, kinds),
        )
    }

    @Test
    fun noProgramInZeros() {
        val zeros = File(folder.root, "zeros.m2ts").apply { writeBytes(ByteArray(192 * 10)) }
        assertEquals(emptyList<TransportStreams.Entry>(), TransportStreams.program(LocalFile(zeros), BluRay.PACKET))
    }
}
