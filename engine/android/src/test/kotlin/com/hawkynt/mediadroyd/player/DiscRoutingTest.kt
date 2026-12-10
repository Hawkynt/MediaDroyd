package com.hawkynt.mediadroyd.player

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.text.CueDecoder
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import com.hawkynt.mediadroyd.library.LocalFile
import com.hawkynt.mediadroyd.library.disc.DiscTitleFile
import com.hawkynt.mediadroyd.library.disc.DiscTitles
import java.io.File
import java.util.zip.GZIPInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A ripped DVD on Android: the test disc :core:library's tests read (dvdauthor and spumux, its
 * src/test/make-disc-fixtures.sh) through DiscExtractors as the player reads it. What FFmpeg's `dvdvideo` demuxer
 * reads from the same disc is expected: the picture, AC-3 English (`0x80`), MPEG audio German (`0x1C0`), a French
 * subpicture (`0x20`) shown from 1 s, the title 12.04 s long. Under Robolectric, so it runs with the screenshots'
 * tier (-Pscreenshots).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@androidx.annotation.OptIn(UnstableApi::class)
class DiscRoutingTest {

    @get:Rule
    val folder = TemporaryFolder()

    private class Track(val type: Int) : TrackOutput {
        var format: Format? = null
        val times = mutableListOf<Long>()
        val samples = mutableListOf<ByteArray>()
        private var pending = ByteArray(0)

        override fun format(format: Format) {
            this.format = format
        }

        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
            val bytes = ByteArray(length)
            val read = input.read(bytes, 0, length)
            if (read == C.RESULT_END_OF_INPUT) return read
            pending += bytes.copyOf(read)
            return read
        }

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            val bytes = ByteArray(length)
            data.readBytes(bytes, 0, length)
            pending += bytes
        }

        override fun sampleMetadata(
            timeUs: Long,
            flags: Int,
            size: Int,
            offset: Int,
            cryptoData: TrackOutput.CryptoData?,
        ) {
            val end = pending.size - offset
            times += timeUs
            samples += pending.copyOfRange(end - size, end)
            pending = pending.copyOfRange(end, pending.size)
        }
    }

    private fun dvd(): File {
        val videoTs = File(folder.root, "Test Disc (2026)/VIDEO_TS").apply { mkdirs() }
        for (name in listOf("VIDEO_TS.IFO", "VTS_01_0.IFO", "VTS_01_1.VOB", "VTS_02_0.IFO", "VTS_02_1.VOB")) {
            val packed = File(System.getProperty("discFixtures"), "dvd/$name.gz")
            File(videoTs, name).writeBytes(GZIPInputStream(packed.inputStream()).readBytes())
        }
        return videoTs.parentFile!!
    }

    private class Read(val tracks: Map<Int, Track>, val seekMap: SeekMap?, val ended: Boolean)

    private fun extract(disc: File): Read {
        val file = DiscTitles.resolve(disc.path) { null } as DiscTitleFile
        val uri = android.net.Uri.fromFile(disc)
        val extractor: Extractor = checkNotNull(
            DiscExtractors.of(uri, { file }, TeletextSubtitles.parsers(DefaultSubtitleParserFactory())),
        )
        val bytes = file.open().readBytes()
        val tracks = linkedMapOf<Int, Track>()
        var seekMap: SeekMap? = null
        var ended = false
        extractor.init(object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput = tracks.getOrPut(id) { Track(type) }
            override fun endTracks() {
                ended = true
            }
            override fun seekMap(map: SeekMap) {
                seekMap = map
            }
        })
        var position = 0
        val reader = DataReader { buffer, offset, length ->
            if (position >= bytes.size) return@DataReader C.RESULT_END_OF_INPUT
            val n = minOf(length, bytes.size - position)
            System.arraycopy(bytes, position, buffer, offset, n)
            position += n
            n
        }
        val input = DefaultExtractorInput(reader, 0, bytes.size.toLong())
        while (extractor.read(input, PositionHolder()) == Extractor.RESULT_CONTINUE) Unit
        return Read(tracks, seekMap, ended)
    }

    @Test
    fun `each sound and subpicture of the disc is a track with its language`() {
        val read = extract(dvd())
        assertTrue(read.ended)
        val formats = read.tracks.mapValues { it.value.format }
        assertEquals(MimeTypes.VIDEO_MPEG2, formats[0xE0]?.sampleMimeType)
        assertEquals(MimeTypes.AUDIO_AC3, formats[0x80]?.sampleMimeType)
        assertEquals("en", formats[0x80]?.language)
        assertEquals(MimeTypes.AUDIO_MPEG_L2, formats[0xC0]?.sampleMimeType)
        assertEquals("de", formats[0xC0]?.language)
        assertEquals(MimeTypes.APPLICATION_MEDIA3_CUES, formats[0x20]?.sampleMimeType)
        assertEquals(MimeTypes.APPLICATION_VOBSUB, formats[0x20]?.codecs)
        assertEquals("fr", formats[0x20]?.language)
    }

    @Test
    fun `time runs from the title's start, the subpicture shown a second in`() {
        val read = extract(dvd())
        assertEquals(12_040_000L, read.seekMap!!.durationUs)
        val video = read.tracks.getValue(0xE0)
        assertTrue(video.times.isNotEmpty())
        assertTrue("first picture at ${video.times.min()}", video.times.min() in 0..100_000)
        assertTrue("last picture at ${video.times.max()}", video.times.max() in 11_800_000..12_100_000)
        // The sound may begin a few milliseconds before the VOBU's first picture, as it is muxed.
        val sound = read.tracks.getValue(0x80).times
        assertTrue("first sound at ${sound.min()}", sound.min() in -100_000..200_000)
        val subtitle = read.tracks.getValue(0x20)
        val cues = subtitle.samples.zip(subtitle.times).map { (data, time) ->
            CueDecoder().decode(time, data, 0, data.size)
        }.filter { it.cues.isNotEmpty() }
        assertNotNull(cues.firstOrNull())
        assertTrue("shown at ${cues.first().startTimeUs}", cues.first().startTimeUs in 900_000..1_100_000)
        assertTrue(cues.first().cues.single().bitmap != null)
    }

    @Test
    fun `seeking goes to a cell or time map entry at or before the time`() {
        val read = extract(dvd())
        val points = read.seekMap!!.getSeekPoints(5_000_000)
        assertTrue(points.first.timeUs <= 5_000_000)
        assertEquals(0L, points.first.position % 2048)
    }
}
