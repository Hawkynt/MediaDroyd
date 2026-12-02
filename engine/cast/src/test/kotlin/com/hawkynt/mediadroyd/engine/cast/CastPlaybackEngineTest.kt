package com.hawkynt.mediadroyd.engine.cast

import com.hawkynt.mediadroyd.cast.CastServer
import com.hawkynt.mediadroyd.cast.CastSession
import com.hawkynt.mediadroyd.cast.FakeChromecast
import com.hawkynt.mediadroyd.engine.MediaRequest
import com.hawkynt.mediadroyd.engine.PlaybackEngine
import com.hawkynt.mediadroyd.engine.PlaybackState
import com.hawkynt.mediadroyd.engine.Track
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.URL

class CastPlaybackEngineTest {
    @Volatile private var now = 0L
    private val clock = { now }
    private val localAddress = InetAddress.getByName("127.0.0.2")
    private val fake = FakeChromecast(clock = clock, durationS = 120.0, localAddress = localAddress)
    private val video = ByteArray(4096) { it.toByte() }
    private val vtt = "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nHallo\n".toByteArray()
    private val events = java.util.concurrent.CopyOnWriteArrayList<String>()

    private var loadTimeoutMs = 15_000L

    private val engine by lazy(::createEngine)

    private fun createEngine() = CastPlaybackEngine(
        connect = { CastSession(fake.link, clock, heartbeatMs = 20).also { it.connect() } },
        video = { path ->
            if (path.startsWith("/missing")) null else CastServer.Source(video.size.toLong(), "video/mp4") {
                ByteArrayInputStream(video, it.toInt(), video.size - it.toInt())
            }
        },
        subtitle = { CastServer.Source(vtt.size.toLong(), "text/vtt") { ByteArrayInputStream(vtt) } },
        describe = { "Episode 4" },
        loadTimeoutMs = loadTimeoutMs,
    ).also {
        it.addListener(object : PlaybackEngine.Listener {
            override fun onPlayingChanged(playing: Boolean) { events += "playing $playing" }
            override fun onStateChanged(state: PlaybackState) { events += "state $state" }
            override fun onEnded() { events += "ended" }
            override fun onSeeked(positionMs: Long) { events += "seeked $positionMs" }
            override fun onError(code: String) { events += "error $code" }
        })
    }

    private val episode = MediaRequest(
        "/shows/dexter/s02e04.mp4",
        subtitles = listOf(MediaRequest.SubtitleFile("/shows/dexter/s02e04.de.srt", null, "de", "Deutsch", false)),
        startMs = 91_000,
    )

    @After
    fun stop() {
        engine.close()
        fake.close()
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val until = System.currentTimeMillis() + 5_000
        while (!condition()) {
            if (System.currentTimeMillis() > until) fail("waited in vain for $what; heard $events")
            Thread.sleep(2)
        }
    }

    @Test
    fun `nothing open, it is idle, still and empty`() {
        assertNull(engine.openedPath)
        assertEquals(PlaybackState.IDLE, engine.state)
        assertFalse(engine.isPlaying)
        assertTrue(engine.tracks.isEmpty())
    }

    @Test
    fun `a video is played on the TV from where it was left, its subtitles offered`() {
        engine.speed = 1.25f
        engine.open(episode)
        assertEquals(episode.path, engine.openedPath)
        val load = fake.next("LOAD").second
        assertEquals(91.0, load["currentTime"]!!.jsonPrimitive.double, 0.0)
        assertEquals(1.25, load["playbackRate"]!!.jsonPrimitive.double, 1e-6)
        val media = load["media"]!!.jsonObject
        // The file itself, fetched from the phone's server.
        val videoUrl = URL(media["contentId"]!!.jsonPrimitive.content)
        assertEquals(localAddress.hostAddress, videoUrl.host)
        assertTrue(videoUrl.readBytes().contentEquals(video))
        val track = media["tracks"]!!.jsonArray.single().jsonObject
        val subtitleUrl = URL(track["trackContentId"]!!.jsonPrimitive.content)
        assertEquals(localAddress.hostAddress, subtitleUrl.host)
        assertEquals(String(vtt), subtitleUrl.readText())
        assertEquals("Episode 4", media["metadata"]!!.jsonObject["title"]!!.jsonPrimitive.content)
        waitFor("playing") { engine.isPlaying && engine.state == PlaybackState.READY }
        assertEquals(91_000L, engine.positionMs)
        assertEquals(120_000L, engine.durationMs)
        val text = engine.tracks.single { it.kind == Track.Kind.TEXT }
        assertEquals("de", text.language)
        assertEquals(1, text.source)
    }

    @Test
    fun `opened without playing, it stands paused where it starts`() {
        engine.open(episode.copy(startMs = 1_000), autoPlay = false)
        assertEquals("false", fake.next("LOAD").second["autoplay"]!!.jsonPrimitive.content)
        waitFor("ready") { engine.state == PlaybackState.READY }
        assertFalse(engine.isPlaying)
        assertEquals(1_000L, engine.positionMs)
    }

    @Test
    fun `told to play before the TV has even connected, it plays once loaded`() {
        // As the player opens each video: paused, then play at once.
        engine.open(episode, autoPlay = false)
        engine.play()
        waitFor("playing") { engine.isPlaying && fake.state == "PLAYING" }
    }

    @Test
    fun `pause, play, a seek and the speed reach the TV, and are heard`() {
        engine.open(episode.copy(startMs = 0))
        waitFor("playing") { engine.isPlaying }
        engine.pause()
        fake.next("PAUSE")
        waitFor("paused") { !engine.isPlaying && events.last() == "playing false" }
        engine.seekTo(30_000)
        assertEquals(30.0, fake.next("SEEK").second["currentTime"]!!.jsonPrimitive.double, 1e-9)
        assertTrue("seeked 30000" in events)
        assertEquals(30_000L, engine.positionMs)
        engine.speed = 1.0038f
        assertEquals(1.0038, fake.next("SET_PLAYBACK_RATE").second["playbackRate"]!!.jsonPrimitive.double, 1e-6)
        assertEquals(1.0038f, engine.speed, 1e-6f)
        engine.play()
        fake.next("PLAY")
        waitFor("playing again") { engine.isPlaying }
        now += 2_000_000_000L
        assertEquals(32_007.0, engine.positionMs.toDouble(), 2.0)
    }

    @Test
    fun `subtitles are switched on the TV`() {
        engine.open(episode)
        waitFor("playing") { engine.isPlaying }
        engine.subtitlesOn = false
        assertTrue(fake.next("EDIT_TRACKS_INFO").second["activeTrackIds"]!!.jsonArray.isEmpty())
        assertFalse(engine.subtitlesOn)
        val id = engine.tracks.single { it.kind == Track.Kind.TEXT }.id
        engine.select(Track.Kind.TEXT, id)
        assertEquals(1L, fake.next("EDIT_TRACKS_INFO").second["activeTrackIds"]!!.jsonArray.single().jsonPrimitive.long)
        assertTrue(engine.subtitlesOn)
    }

    @Test
    fun `played to its end on the TV, it ends`() {
        engine.open(episode.copy(startMs = 119_000))
        waitFor("playing") { engine.isPlaying }
        now += 2_000_000_000L
        fake.tick()
        waitFor("the end") { "ended" in events && engine.state == PlaybackState.ENDED && !engine.isPlaying }
    }

    @Test
    fun `what the phone cannot serve or the TV cannot play is told, and nothing plays`() {
        engine.open(MediaRequest("/missing/file.avi"))
        waitFor("the error") { events.any { it.startsWith("error") } }
        assertFalse(engine.isPlaying)
        assertEquals(PlaybackState.IDLE, engine.state)
    }

    @Test
    fun `a receiver that stays silent after load cannot leave playback buffering forever`() {
        loadTimeoutMs = 250
        fake.ignoreLoads = true
        engine.open(episode)
        fake.next("LOAD")
        waitFor("the load timeout") { "error cast:timeout" in events }
        assertEquals(PlaybackState.IDLE, engine.state)
        assertEquals(episode.startMs, engine.positionMs)
        assertTrue(engine.playRequested)
    }

    @Test
    fun `closed, the TV stops and it is idle again`() {
        engine.open(episode)
        waitFor("playing") { engine.isPlaying }
        engine.close()
        fake.next("STOP")
        assertEquals(PlaybackState.IDLE, engine.state)
        assertFalse(engine.isPlaying)
    }
}
