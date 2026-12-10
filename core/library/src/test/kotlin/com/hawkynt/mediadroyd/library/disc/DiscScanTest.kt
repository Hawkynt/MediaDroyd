package com.hawkynt.mediadroyd.library.disc

import com.hawkynt.mediadroyd.library.LibraryScanner
import com.hawkynt.mediadroyd.library.MediaFiles
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Ripped discs in a library: each folder or image one movie, played by its own location, none of its files a film. */
class DiscScanTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val movies get() = File(folder.root, "Movies").apply { mkdirs() }

    @Test
    fun aDvdFolderIsOneMovieNamedByItsFolder() {
        val disc = DiscFixtures.dvdFolder(movies, "Heat (1995)")
        File(disc, "folder.jpg").writeBytes(ByteArray(4))

        val movie = LibraryScanner.scan(movies).movies.single()
        assertEquals("Heat" to 1995, movie.title to movie.year)
        assertEquals(disc.path, movie.videoPath)
        assertEquals(disc.path, movie.path)
        assertEquals(File(disc, "folder.jpg").path, movie.posterPath)
        assertEquals(listOf(disc.path), movie.parts)
        assertEquals(DiscFixtures.dvdFiles.sumOf { File(disc, "VIDEO_TS/$it").length() }, movie.sizeBytes)
    }

    @Test
    fun aBlurayFolderIsOneMovieAndKodisIndexNfoNamesIt() {
        val disc = DiscFixtures.blurayFolder(movies, "heat.1995.bluray")
        File(disc, "BDMV/index.nfo").writeText("<movie><title>Heat</title><year>1995</year><plot>LA.</plot></movie>")

        val movie = LibraryScanner.scan(movies).movies.single()
        assertEquals("Heat" to 1995, movie.title to movie.year)
        assertEquals("LA.", movie.plot)
        assertEquals(disc.path, movie.videoPath)
    }

    @Test
    fun theDvdsOwnNfoNamesIt() {
        val disc = DiscFixtures.dvdFolder(movies, "HEAT_DISC_1")
        File(disc, "VIDEO_TS/VIDEO_TS.nfo").writeText("<movie><title>Heat</title><year>1995</year></movie>")
        assertEquals("Heat", LibraryScanner.scan(movies).movies.single().title)
    }

    @Test
    fun discFoldersBesideOtherFilmsAndAtTheRoot() {
        DiscFixtures.dvdFolder(movies, "Heat (1995)")
        File(movies, "Ronin (1998).mkv").writeBytes(ByteArray(4))
        val atRoot = DiscFixtures.dvdFolder(folder.root, "Collateral (2004)")

        assertEquals(
            listOf("Heat", "Ronin"),
            LibraryScanner.scan(movies).movies.map { it.title },
        )
        assertEquals(atRoot.path, LibraryScanner.scan(atRoot).movies.single().videoPath)
    }

    @Test
    fun anImageIsAMovieLikeAnyVideo() {
        assertTrue(MediaFiles.isVideo("Heat (1995).ISO"))
        val iso = DiscFixtures.image(movies, "dvd.iso", "Heat (1995).iso")
        File(movies, "Heat (1995)-poster.jpg").writeBytes(ByteArray(4))

        val movie = LibraryScanner.scan(movies).movies.single()
        assertEquals("Heat" to 1995, movie.title to movie.year)
        assertEquals(iso.path, movie.videoPath)
    }
}
