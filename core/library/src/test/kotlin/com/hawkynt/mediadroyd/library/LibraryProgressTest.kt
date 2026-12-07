package com.hawkynt.mediadroyd.library

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The app opens on the kept scan and the live one streams in over it, title by title. */
class LibraryProgressTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun file(path: String) = File(folder.root, path).apply {
        parentFile.mkdirs()
        writeText("x")
    }

    private fun library() {
        file("Movies/Heat (1995)/Heat (1995).mkv")
        file("Movies/Up (2009)/Up (2009).mkv")
        file("Movies/Cars (2006).mkv")
        file("Movies/Brave (2012).mkv")
        file("Shows/Dark/Season 01/S01E01.mkv")
        file("Shows/Dark/Season 01/S01E02.mkv")
    }

    @Test
    fun aScanTellsWhatItHasFoundSoFarAndEndsWithTheWholeLibrary() {
        library()
        val reports = ArrayList<Library>()

        val whole = LibraryScanner.scan(folder.root, progressEveryMs = 0) { reports += it }

        assertTrue("a report per title found: ${reports.size}", reports.size >= 4)
        val sizes = reports.map { it.items.size }
        assertEquals("never shrinks", sizes.sorted(), sizes)
        val paths = whole.items.map { it.path }.toSet()
        reports.forEach { report -> assertTrue(report.items.all { it.path in paths }) }
        assertEquals(LibraryScanner.scan(folder.root), whole)
    }

    @Test
    fun reportsComeNoOftenerThanAsked() {
        library()
        var now = 0L
        val reports = ArrayList<Library>()

        LibraryScanner.scan(LocalFile(folder.root), progressEveryMs = 250, clock = { now.also { now += 100 } }) {
            reports += it
        }

        assertTrue("spaced out: ${reports.size}", reports.size in 1..2)
    }

    private fun movie(title: String) = Movie(title = title, path = "/m/$title.mkv", videoPath = "/m/$title.mkv")

    @Test
    fun theTitlesFoundSoFarReplaceTheirKeptCopyAndTheRestOfTheKeptScanStays() {
        val kept = Library(listOf(movie("Heat"), movie("Up")), emptyList())
        val soFar = Library(listOf(movie("Heat").copy(year = 1995), movie("Cars")), emptyList())

        val shown = kept.overlay(soFar)

        assertEquals(listOf("Cars", "Heat", "Up"), shown.movies.map { it.title })
        assertEquals(1995, shown.movies.single { it.title == "Heat" }.year)
    }

    @Test
    fun aShowFoundAgainIsTheFreshOneNotBothMixed() {
        val episode = { n: Int -> Episode(number = n, videoPath = "/s/Dark/S01E0$n.mkv") }
        val keptShow = Show(title = "Dark", path = "/s/Dark", seasons = listOf(Season(1, listOf(episode(1)))))
        val freshShow = keptShow.copy(minAge = 12, seasons = listOf(Season(1, listOf(episode(1), episode(2)))))

        val shown = Library(emptyList(), listOf(keptShow)).overlay(Library(emptyList(), listOf(freshShow)))

        assertEquals(listOf(freshShow), shown.shows)
    }
}
