package com.hawkynt.mediadroyd.engine.desktop

import com.hawkynt.mediadroyd.engine.Track
import com.hawkynt.mediadroyd.library.LocalFile
import com.hawkynt.mediadroyd.library.disc.DiscTitles
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.GZIPInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * A ripped disc on the desktop: its main title read by FFmpeg through the title's stream, its length and its streams'
 * languages from the disc's own tables. The test discs are :core:library's (src/test/make-disc-fixtures.sh); what
 * FFmpeg's `dvdvideo` and `bluray` readers make of them is expected.
 */
class DiscReadTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val fixtures = File(requireNotNull(System.getProperty("discFixtures")))

    private fun gunzip(name: String): ByteArray = GZIPInputStream(File(fixtures, name).inputStream()).readBytes()

    private fun dvd(): File {
        val videoTs = File(folder.root, "Test Disc (2026)/VIDEO_TS").apply { mkdirs() }
        File(fixtures, "dvd").listFiles()!!.forEach {
            File(videoTs, it.name.removeSuffix(".gz")).writeBytes(gunzip("dvd/${it.name}"))
        }
        return videoTs.parentFile
    }

    // The Blu-ray's first clip holds its head (the stream's program map and first packets), the rest zeros.
    private fun bluray(): File {
        val bdmv = File(folder.root, "Test Blu-ray (2026)/BDMV")
        File(fixtures, "bd").walkTopDown().filter { it.isFile }.forEach {
            val target = File(bdmv, it.relativeTo(File(fixtures, "bd")).path).apply { parentFile.mkdirs() }
            target.writeBytes(it.readBytes())
        }
        val stream = File(bdmv, "STREAM").apply { mkdirs() }
        File(stream, "00000.m2ts").writeBytes(gunzip("bd-head.m2ts.gz"))
        for ((name, size) in mapOf("00000.m2ts" to 4_829_184L, "00001.m2ts" to 2_469_888L)) {
            RandomAccessFile(File(stream, name), "rw").use { it.setLength(size) }
        }
        return bdmv.parentFile
    }

    @Test
    fun `a DVD's main title plays with the disc's length and languages`() {
        val disc = dvd()
        val title = need(DiscTitles.resolve(disc.path) { null })
        MediaReader(disc.path, title).use { reader ->
            assertEquals(12_040L, reader.durationMs)
            assertEquals(720, reader.width)
            assertEquals(576, reader.height)
            val sound = reader.tracks.filter { it.kind == Track.Kind.AUDIO }
            assertEquals(listOf("en", "de"), sound.map { it.language })
            assertEquals(listOf("fr"), reader.tracks.filter { it.kind == Track.Kind.TEXT }.map { it.language })
            val pictures = generateSequence { reader.read() }.filterIsInstance<MediaReader.Picture>().take(10).toList()
            assertEquals(10, pictures.size)
        }
        val facts = need(MediaProbe.read(disc.path, DiscTitles.file(LocalFile(disc))))
        assertEquals(12_040L, facts.durationMs)
        val named = facts.streams.filter { it.kind != MediaProbe.Kind.VIDEO }
        assertEquals(listOf("en", "de", "fr"), named.map { it.language })
    }

    @Test
    fun `a Blu-ray's main title names its streams by the playlist`() {
        val disc = bluray()
        val facts = need(MediaProbe.read(disc.path, DiscTitles.resolve(disc.path) { null }))
        assertEquals(200_000L, facts.durationMs)
        val named = facts.streams.filter { it.kind != MediaProbe.Kind.VIDEO }
        assertTrue(named.isNotEmpty())
        assertEquals(listOf("eng", "deu", "fra"), named.map { it.language })
    }

    private fun <T : Any> need(value: T?): T = requireNotNull(value)
}
