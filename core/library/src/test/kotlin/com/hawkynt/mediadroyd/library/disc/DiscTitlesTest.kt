package com.hawkynt.mediadroyd.library.disc

import com.hawkynt.mediadroyd.library.Chapters
import com.hawkynt.mediadroyd.library.LocalFile
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The main titles of real discs (`src/test/make-disc-fixtures.sh`). The DVD's expectations are what FFmpeg's
 * `dvdvideo` demuxer (libdvdread and libdvdnav) reads from the same folder: title 1 runs 12.04 s with chapters at
 * 0, 4.2 and 7.8 s, AC-3 `0x80` English, MPEG audio `0x1C0` German, subpicture `0x20` French. The Blu-ray's are what
 * libbluray (FFmpeg's `bluray:` protocol) reads — playlist 0 runs 200.032 s with H.264 `0x1011`, AC-3 `0x1100` and
 * `0x1101`, PGS `0x1200` — and what tsMuxer was told: English, German, French, chapters at 0, 60 and 150 s.
 */
class DiscTitlesTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun dvdFolderPlaysItsLongestTitle() {
        val disc = DiscFixtures.dvdFolder(folder.root)
        val titles = DiscTitles.titles(LocalFile(disc))
        assertEquals(listOf(12_040L, 5_000L), titles.map { it.durationMs })
        val title = DiscTitles.mainTitle(LocalFile(disc))!!
        assertEquals(DiscKind.DVD, title.kind)
        assertEquals(1, title.number)
        assertEquals(listOf(0L, 4_200L, 7_800L), title.chapters.map { it.startMs })
        assertEquals(listOf(4_200L, 7_800L, 12_040L), title.chapters.map { it.endMs })
        assertEquals(
            listOf(DiscStream(0x80, "ac3", "en", 1), DiscStream(0xC0, "mp2", "de", 2)),
            title.audio,
        )
        assertEquals(listOf(DiscStream(0x20, "dvd_subtitle", "fr")), title.subtitles)
        assertEquals(DiscVideo("mpeg2video", 720, 576, 25f, 16f / 9), title.video)
        assertEquals(16, title.palette.size)
    }

    @Test
    fun dvdTitleIsItsCellsBytesEndToEnd() {
        val disc = DiscFixtures.dvdFolder(folder.root)
        val file = DiscTitles.file(LocalFile(disc))!!
        val vob = File(disc, "VIDEO_TS/VTS_01_1.VOB").readBytes()
        // One program chain whose cells fill the title set's only VOB.
        assertEquals(vob.size.toLong(), file.length())
        assertArrayEquals(vob, file.open().readBytes())
        assertArrayEquals(vob.copyOfRange(100_000, vob.size), file.open(100_000).readBytes())
        assertEquals(disc.path, file.path)
        // A DVD stream is a program stream from its first byte: a pack header.
        assertArrayEquals(byteArrayOf(0, 0, 1, 0xBA.toByte()), vob.copyOf(4))
    }

    @Test
    fun dvdSeekPointsFollowTheCells() {
        val title = DiscTitles.mainTitle(LocalFile(DiscFixtures.dvdFolder(folder.root)))!!
        assertEquals(0L, title.seekPoints.first().timeMs)
        assertEquals(0L, title.seekPoints.first().position)
        assertEquals(title.seekPoints.sortedBy { it.timeMs }, title.seekPoints)
        assertEquals(title.seekPoints.sortedBy { it.position }, title.seekPoints)
        assertEquals(listOf(0L, 4_200L, 7_800L), title.pieces.map { it.timeMs })
        assertEquals(title.pieces[1], title.pieceAt(title.pieces[1].position + 5))
        assertTrue(title.seekPoint(5_000).timeMs <= 5_000)
    }

    @Test
    fun dvdImageReadsAsTheFolderDoes() {
        val iso = DiscFixtures.image(folder.root, "dvd.iso", "Test Disc (2026).iso")
        val fromImage = DiscTitles.mainTitle(LocalFile(iso))!!
        val fromFolder = DiscTitles.mainTitle(LocalFile(DiscFixtures.dvdFolder(folder.root)))!!
        assertEquals(fromFolder.durationMs, fromImage.durationMs)
        assertEquals(fromFolder.chapters, fromImage.chapters)
        assertEquals(fromFolder.audio, fromImage.audio)
        val vob = File(folder.root, "Test Disc (2026)/VIDEO_TS/VTS_01_1.VOB").readBytes()
        assertArrayEquals(vob, DiscTitles.file(LocalFile(iso))!!.open().readBytes())
    }

    @Test
    fun blurayFolderPlaysItsLongestPlaylist() {
        val disc = DiscFixtures.blurayFolder(folder.root)
        val titles = DiscTitles.titles(LocalFile(disc))
        assertEquals(listOf(0, 1), titles.map { it.number })
        val title = DiscTitles.mainTitle(LocalFile(disc))!!
        assertEquals(DiscKind.BLU_RAY, title.kind)
        assertEquals(0, title.number)
        // In 600 s, out 800 s on the clip's clock: 200 s.
        assertEquals(200_000L, title.durationMs)
        assertEquals(listOf(0L, 60_000L, 150_000L), title.chapters.map { it.startMs })
        assertEquals(
            listOf(DiscStream(0x1100, "ac3", "eng", 2), DiscStream(0x1101, "ac3", "deu", 2)),
            title.audio,
        )
        assertEquals(listOf(DiscStream(0x1200, "hdmv_pgs_subtitle", "fra")), title.subtitles)
        assertEquals("h264", title.video?.codec)
        // The whole clip, in source packets.
        assertEquals(DiscFixtures.blurayStreams.getValue("00000.m2ts"), title.length)
        assertEquals(0L, title.length % BluRay.PACKET)
        assertTrue(title.seekPoints.size > 2)
        assertEquals(title.seekPoints.sortedBy { it.position }, title.seekPoints)
    }

    @Test
    fun blurayPlaylistOfTwoClipsCutsTheSecondAtItsEntryPoint() {
        val disc = DiscFixtures.blurayFolder(folder.root)
        val playlist = File(disc, "BDMV/PLAYLIST/00000.mpls")
        // The disc's own play item twice: clip 00000 from 600 s to 700 s, then clip 00001 from 600 s to 603 s.
        val real = playlist.readBytes()
        val item = real.copyOfRange(0x44, 0x44 + 2 + 0x70)
        fun item(clip: String, inTicks: Long, outTicks: Long) = item.copyOf().also {
            clip.toByteArray().copyInto(it, 2)
            int(inTicks).copyInto(it, 2 + 12)
            int(outTicks).copyInto(it, 2 + 16)
        }
        val items = item("00000", 27_000_000, 31_500_000) + item("00001", 27_000_000, 27_135_000)
        val list = int(items.size + 6L) + byteArrayOf(0, 0, 0, 2, 0, 0) + items
        val marks = int(2 * 14 + 2L) + byteArrayOf(0, 2) +
            byteArrayOf(0, 1, 0, 0) + int(27_000_000) + byteArrayOf(-1, -1, 0, 0, 0, 0) +
            byteArrayOf(0, 1, 0, 1) + int(27_045_000) + byteArrayOf(-1, -1, 0, 0, 0, 0)
        val header = real.copyOf(0x3a)
        int(0x3aL).copyInto(header, 8)
        int(0x3aL + list.size).copyInto(header, 12)
        int(0).copyInto(header, 16)
        playlist.writeBytes(header + list + marks)

        val title = DiscTitles.titles(LocalFile(disc)).first { it.number == 0 }
        assertEquals(103_000L, title.durationMs)
        assertEquals(listOf(0L, 101_000L), title.chapters.map { it.startMs })
        assertEquals(listOf("00000.m2ts", "00001.m2ts"), title.segments.map { it.file!!.name })
        // The first item from the clip's start; the second, joined not seamlessly, from its entry point before 600 s.
        assertEquals(0L, title.segments[0].offset)
        assertEquals(0L, title.segments.sumOf { it.length } % BluRay.PACKET)
        assertEquals(listOf(0L, 100_000L), title.pieces.map { it.timeMs })
        assertEquals(title.segments[0].length, title.pieces[1].position)
    }

    private fun int(value: Long) = byteArrayOf(
        (value shr 24).toByte(), (value shr 16).toByte(), (value shr 8).toByte(), value.toByte(),
    )

    @Test
    fun blurayImageReadsAsTheFolderDoes() {
        val iso = DiscFixtures.image(folder.root, "bd.iso")
        val title = DiscTitles.mainTitle(LocalFile(iso))!!
        assertEquals(200_000L, title.durationMs)
        assertEquals(listOf(0L, 60_000L, 150_000L), title.chapters.map { it.startMs })
        assertEquals(listOf("eng", "deu"), title.audio.map { it.language })
    }

    @Test
    fun chaptersOfADiscAreItsMainTitles() {
        val disc = DiscFixtures.dvdFolder(folder.root)
        assertEquals(listOf(0L, 4_200L, 7_800L), Chapters.read(LocalFile(disc)).map { it.startMs })
        assertEquals(listOf(0L, 4_200L, 7_800L), Chapters.read(DiscTitles.file(LocalFile(disc))!!).map { it.startMs })
    }

    @Test
    fun resolvesDiscLocationsToTheirTitleAndLeavesTheRest() {
        val disc = DiscFixtures.dvdFolder(folder.root)
        val resolved = DiscTitles.resolve(disc.path) { null }
        assertTrue(resolved is DiscTitleFile)
        assertEquals(disc.path, resolved!!.path)
        val video = File(folder.root, "film.mkv").apply { writeBytes(ByteArray(10)) }
        assertNull(DiscTitles.resolve(video.path) { null })
        val other = File(folder.root, "Empty").apply { mkdirs() }
        assertNull(DiscTitles.resolve(other.path) { null })
        assertNotNull(DiscTitles.resolve("smb://nas/film.mkv") { LocalFile(video) })
    }

    @Test
    fun aDataImageIsNoDisc() {
        val iso = File(folder.root, "data.iso").apply { writeBytes(ByteArray(64 * 1024)) }
        assertNull(DiscTitles.mainTitle(LocalFile(iso)))
        assertNull(DiscImage.open(LocalFile(iso)))
    }

    @Test
    fun streamsAreNamedByTheIdsFfmpegGivesThem() {
        val dvd = DiscTitles.mainTitle(LocalFile(DiscFixtures.dvdFolder(folder.root)))!!
        assertEquals(listOf("en", "de", "fr", null), listOf(0x80, 0x1C0, 0x20, 0x1E0).map(dvd::languageOf))
        val bluray = DiscTitles.mainTitle(LocalFile(DiscFixtures.blurayFolder(folder.root)))!!
        assertEquals(listOf("eng", "deu", "fra", null), listOf(0x1100, 0x1101, 0x1200, 0x1011).map(bluray::languageOf))
    }
}
