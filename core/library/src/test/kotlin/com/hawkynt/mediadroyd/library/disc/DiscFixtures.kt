package com.hawkynt.mediadroyd.library.disc

import java.io.File
import java.io.RandomAccessFile
import java.util.zip.GZIPInputStream

/**
 * The discs `src/test/make-disc-fixtures.sh` authored — a DVD by dvdauthor and spumux, a Blu-ray by tsMuxer, images
 * of both by mkisofs — unpacked into [root]. The Blu-ray's streams are left out of the repository; they come back as
 * files of their sizes, zeros, which is all a title's layout needs.
 */
object DiscFixtures {

    /** The Blu-ray streams' sizes as tsMuxer wrote them. */
    val blurayStreams = mapOf("00000.m2ts" to 4_829_184L, "00001.m2ts" to 2_469_888L)

    val dvdFiles = listOf(
        "VIDEO_TS.IFO", "VIDEO_TS.BUP", "VTS_01_0.IFO", "VTS_01_0.BUP", "VTS_01_1.VOB",
        "VTS_02_0.IFO", "VTS_02_0.BUP", "VTS_02_1.VOB",
    )

    /** A film folder holding the DVD's `VIDEO_TS`. */
    fun dvdFolder(root: File, name: String = "Test Disc (2026)"): File {
        val videoTs = File(root, "$name/VIDEO_TS").apply { mkdirs() }
        for (file in dvdFiles) File(videoTs, file).writeBytes(gunzip("/disc/dvd/$file.gz"))
        return videoTs.parentFile
    }

    /** A film folder holding the Blu-ray's `BDMV`. */
    fun blurayFolder(root: File, name: String = "Test Blu-ray (2026)"): File {
        val bdmv = File(root, "$name/BDMV").apply { mkdirs() }
        for (file in listOf("index.bdmv", "MovieObject.bdmv", "PLAYLIST/00000.mpls", "PLAYLIST/00001.mpls",
            "CLIPINF/00000.clpi", "CLIPINF/00001.clpi")) {
            File(bdmv, file).apply { parentFile.mkdirs() }.writeBytes(resource("/disc/bd/$file"))
        }
        val stream = File(bdmv, "STREAM").apply { mkdirs() }
        for ((file, size) in blurayStreams) RandomAccessFile(File(stream, file), "rw").use { it.setLength(size) }
        return bdmv.parentFile
    }

    /** An image (`dvd.iso`, `bd.iso`) unpacked to [root] under [name]. */
    fun image(root: File, image: String, name: String = image): File =
        File(root, name).apply { parentFile.mkdirs() }.also { it.writeBytes(gunzip("/disc/$image.gz")) }

    private fun resource(path: String): ByteArray = DiscFixtures::class.java.getResourceAsStream(path)!!.readBytes()

    private fun gunzip(path: String): ByteArray = GZIPInputStream(resource(path).inputStream()).readBytes()
}
