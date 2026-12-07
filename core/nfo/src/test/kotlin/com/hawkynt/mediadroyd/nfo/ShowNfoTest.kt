package com.hawkynt.mediadroyd.nfo

import org.junit.Assert.assertEquals
import org.junit.Test

class ShowNfoTest {

    private val breakingBad = """
        <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
        <tvshow>
          <title>Breaking Bad</title>
          <plot>A high school chemistry teacher diagnosed with inoperable lung cancer turns to manufacturing and selling methamphetamine.</plot>
          <premiered>2008-01-20</premiered>
          <status>Ended</status>
          <mpaa>TV-MA</mpaa>
          <studio>Sony Pictures Television</studio>
          <genre>Crime</genre>
          <genre>Drama</genre>
          <imdbid>tt0903747</imdbid>
        </tvshow>
    """.trimIndent()

    @Test
    fun readsShowFields() {
        val show = parseShowNfo(breakingBad)
        assertEquals("Breaking Bad", show.title)
        assertEquals(2008, show.firstAiredYear)
        assertEquals("Ended", show.status)
        assertEquals("TV-MA", show.mpaa)
        assertEquals(listOf("Crime", "Drama"), show.genres)
        assertEquals("tt0903747", show.imdbId)
    }

    @Test
    fun aByteOrderMarkBeforeTheDeclarationIsReadPast() {
        // Sonic Boom (2014)'s tvshow.nfo, as Jellyfin / Emby write them: UTF-8 with a byte-order mark. Read as nothing,
        // the show lost its title, genres and age — and a household's age limit hid it.
        val show = parseShowNfo(
            "\uFEFF<?xml version=\"1.0\" encoding=\"utf-8\" standalone=\"yes\"?>\n" +
                "<tvshow><title>Sonic Boom</title><mpaa>FSK-6</mpaa><genre>Animation</genre></tvshow>",
        )
        assertEquals("Sonic Boom", show.title)
        assertEquals("FSK-6", show.mpaa)
        assertEquals(6, minAgeOf(show.mpaa))
    }

    @Test
    fun aShowKeepsItsPremieredDateStudiosAndRating() {
        val info = parseShowNfo(
            """
            <tvshow><title>Dark</title><premiered>2017-12-01</premiered><studio>Netflix</studio>
              <ratings><rating name="tmdb" max="10" default="true"><value>8.4</value></rating></ratings>
            </tvshow>
            """.trimIndent(),
        )
        assertEquals("2017-12-01", info.premiered)
        assertEquals(listOf("Netflix"), info.studios)
        assertEquals(8.4, info.rating!!, 1e-9)
    }
}

