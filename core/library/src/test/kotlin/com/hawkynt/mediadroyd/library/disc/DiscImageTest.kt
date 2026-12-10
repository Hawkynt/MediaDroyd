package com.hawkynt.mediadroyd.library.disc

import com.hawkynt.mediadroyd.library.LocalFile
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Disc images read as folders. The listings expected are 7-Zip's (`7z l`) and cdrtools' `isoinfo` of the same
 * images; the bytes are the files the images were made from.
 */
class DiscImageTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun names(root: com.hawkynt.mediadroyd.library.FsFile, prefix: String = ""): List<String> =
        root.listFiles().orEmpty().flatMap { child ->
            val name = prefix + child.name
            if (child.isDirectory) listOf("$name/") + names(child, "$name/") else listOf("$name ${child.length()}")
        }.sorted()

    @Test
    fun dvdImageThroughItsUdf() {
        val root = DiscImage.open(LocalFile(DiscFixtures.image(folder.root, "dvd.iso")))!!
        assertEquals(
            listOf(
                "AUDIO_TS/", "VIDEO_TS/", "VIDEO_TS/VIDEO_TS.BUP 6144", "VIDEO_TS/VIDEO_TS.IFO 6144",
                "VIDEO_TS/VTS_01_0.BUP 12288", "VIDEO_TS/VTS_01_0.IFO 12288", "VIDEO_TS/VTS_01_1.VOB 485376",
                "VIDEO_TS/VTS_02_0.BUP 12288", "VIDEO_TS/VTS_02_0.IFO 12288", "VIDEO_TS/VTS_02_1.VOB 165888",
            ),
            names(root),
        )
        val disc = DiscFixtures.dvdFolder(folder.root)
        val inImage = root.child("VIDEO_TS").child("VTS_01_0.IFO")
        assertArrayEquals(File(disc, "VIDEO_TS/VTS_01_0.IFO").readBytes(), inImage.open().readBytes())
        assertArrayEquals(
            File(disc, "VIDEO_TS/VTS_01_1.VOB").readBytes().copyOfRange(4097, 485376),
            root.child("VIDEO_TS").child("vts_01_1.vob").open(4097).readBytes(),
        )
    }

    @Test
    fun blurayImageThroughItsUdf() {
        val root = DiscImage.open(LocalFile(DiscFixtures.image(folder.root, "bd.iso")))!!
        assertEquals(
            listOf(
                "BDMV/", "BDMV/CLIPINF/", "BDMV/CLIPINF/00000.clpi 1072", "BDMV/CLIPINF/00001.clpi 372",
                "BDMV/MovieObject.bdmv 290", "BDMV/PLAYLIST/", "BDMV/PLAYLIST/00000.mpls 230",
                "BDMV/PLAYLIST/00001.mpls 170", "BDMV/STREAM/", "BDMV/STREAM/00000.m2ts 4829184",
                "BDMV/STREAM/00001.m2ts 2469888", "BDMV/index.bdmv 120",
            ),
            names(root),
        )
    }

    @Test
    fun udf250WithAMetadataPartition() {
        val image = File(folder.root, "meta.iso").apply { writeBytes(UdfImageBuilder.build()) }
        val root = DiscImage.open(LocalFile(image))!!
        assertEquals(
            listOf(
                "BDMV/", "BDMV/STREAM/", "BDMV/STREAM/00000.m2ts ${UdfImageBuilder.stream.size}",
                "BDMV/index.bdmv 120",
            ),
            names(root),
        )
        val bdmv = root.child("BDMV")
        assertArrayEquals(UdfImageBuilder.index, bdmv.child("index.bdmv").open().readBytes())
        val stream = bdmv.child("STREAM").child("00000.m2ts")
        assertArrayEquals(UdfImageBuilder.stream, stream.open().readBytes())
        val expected = UdfImageBuilder.stream
        assertArrayEquals(expected.copyOfRange(4000, expected.size), stream.open(4000).readBytes())
    }

    @Test
    fun iso9660WithJolietNamesWhereThereIsNoUdf() {
        val root = DiscImage.open(LocalFile(DiscFixtures.image(folder.root, "joliet.iso")))!!
        assertEquals(listOf("Film Folder/", "Film Folder/A long name.txt 12", "data.bin 5000"), names(root))
        val text = root.child("Film Folder").child("A long name.txt").open().readBytes().decodeToString()
        assertEquals("hello joliet", text)
        assertTrue(root.child("data.bin").open().readBytes().all { it == 'z'.code.toByte() })
    }
}
