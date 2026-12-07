package com.hawkynt.mediadroyd.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class HandoverEngineTest {
    private val phone = FakePlaybackEngine(length = 3_600_000)
    private val tv = FakePlaybackEngine(
        length = 3_600_000,
        ownTracks = listOf(
            Track("tv-a", Track.Kind.AUDIO, null, null, selected = true),
            Track("tv-t1", Track.Kind.TEXT, "deu", "Deutsch", source = 2),
            Track("tv-t2", Track.Kind.TEXT, "eng", "English", source = 1),
        ),
    )
    private val engine = HandoverEngine(phone)
    private val heard = mutableListOf<String>()
    private val episode = MediaRequest("/shows/e4.mp4", startMs = 0)

    init {
        engine.addListener(object : PlaybackEngine.Listener {
            override fun onPlayingChanged(playing: Boolean) { heard += "playing $playing" }
            override fun onEnded() { heard += "ended" }
            override fun onSeeked(positionMs: Long) { heard += "seeked $positionMs" }
            override fun onSkipped(positionMs: Long) { heard += "skipped $positionMs" }
        })
    }

    private fun playOnPhone(atMs: Long) {
        engine.open(episode)
        phone.advance(0)
        engine.seekTo(atMs)
        phone.advance(0)
        engine.play()
        phone.advance(0)
    }

    @Test
    fun `a skip reaches the active engine as a skip and is told as one`() {
        playOnPhone(10_000)
        engine.handTo(tv)
        tv.advance(0)
        engine.skipTo(62_000)
        assertEquals("skip 62000", tv.commands.last())
        assertEquals("skipped 62000", heard.last())
        engine.seekTo(70_000)
        assertEquals("seeked 70000", heard.last())
    }

    @Test
    fun `everything goes to the phone's engine until it is handed on`() {
        playOnPhone(10_000)
        assertSame(phone, engine.active)
        assertEquals(10_000L, engine.positionMs)
        assertTrue(engine.isPlaying)
        assertTrue("playing true" in heard)
    }

    @Test
    fun `handed to the TV, the video goes on there where it stood, playing, at its speed`() {
        playOnPhone(1_234_000)
        engine.speed = 1.25f
        engine.handTo(tv)
        tv.advance(0)
        assertSame(tv, engine.active)
        assertEquals("open /shows/e4.mp4", tv.commands.first())
        assertEquals(1_234_000L, engine.positionMs)
        assertTrue(engine.isPlaying)
        assertEquals(1.25f, tv.speed)
        // The phone stops: one picture, one sound — on the TV.
        assertFalse(phone.isPlaying)
    }

    @Test
    fun `a paused video stays paused when handed on`() {
        playOnPhone(5_000)
        engine.pause()
        phone.advance(0)
        engine.handTo(tv)
        tv.advance(0)
        assertFalse(engine.isPlaying)
        assertEquals(5_000L, engine.positionMs)
    }

    @Test
    fun `the subtitle file shown on the phone is the one shown on the TV`() {
        engine.open(episode.copy(subtitles = listOf(sub("en"), sub("de"))))
        phone.advance(0)
        // The phone's track of the second file beside the video.
        engine.select(Track.Kind.TEXT, "t2")
        val phoneTracks = phone.tracks.map { if (it.id == "t2") it.copy(source = 2) else it }
        engine.handTo(tv, phoneTracks.first { it.id == "t2" })
        tv.advance(0)
        assertTrue("select TEXT tv-t1" in tv.commands)
    }

    @Test
    fun `the TV's events reach the screens, the phone's no longer`() {
        playOnPhone(3_599_000)
        engine.handTo(tv)
        tv.advance(0)
        heard.clear()
        phone.advance(2_000)
        assertTrue(heard.isEmpty())
        tv.advance(2_000)
        assertTrue("ended" in heard)
    }

    @Test
    fun `handed back, the phone goes on where the TV stood`() {
        playOnPhone(1_000)
        engine.handTo(tv)
        tv.advance(0)
        tv.advance(60_000)
        engine.handTo(phone)
        phone.advance(0)
        assertSame(phone, engine.active)
        assertEquals(61_000L, engine.positionMs)
        assertTrue(engine.isPlaying)
        assertEquals("open /shows/e4.mp4", phone.commands.last { it.startsWith("open") })
    }

    @Test
    fun `nothing open, the next video simply opens on the engine handed to`() {
        engine.handTo(tv)
        assertTrue(tv.commands.none { it.startsWith("open") })
        engine.open(episode)
        assertEquals(listOf("open /shows/e4.mp4"), tv.commands.filter { it.startsWith("open") })
    }

    private fun sub(language: String) =
        MediaRequest.SubtitleFile("/shows/e4.$language.srt", null, language, language, false)
}
