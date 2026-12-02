package com.hawkynt.mediadroyd.cast

import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CastSessionTest {
    private var fake: FakeChromecast? = null
    private var session: CastSession? = null

    private fun start(
        running: Boolean = false,
        clock: () -> Long = System::nanoTime,
        unreadable: Set<String> = emptySet(),
    ): Pair<FakeChromecast, CastSession> {
        val f = FakeChromecast(running, clock, unreadable = unreadable).also { fake = it }
        val s = CastSession(f.link, clock, heartbeatMs = 20).also { session = it }
        s.connect()
        return f to s
    }

    @After
    fun stop() {
        session?.close()
        fake?.close()
    }

    @Test
    fun `connecting launches the Default Media Receiver and opens its transport`() {
        val (f, _) = start()
        val connect = f.next("CONNECT").first
        assertEquals("receiver-0", connect.destination)
        val launch = f.next("LAUNCH")
        assertEquals("CC1AD845", launch.second["appId"]!!.jsonPrimitive.content)
        // The app's own transport is connected to before anything is sent to it.
        assertEquals("t-1", f.next("CONNECT").first.destination)
    }

    @Test
    fun `a receiver already running is joined, not launched again`() {
        val (f, _) = start(running = true)
        f.next("GET_STATUS")
        assertEquals("t-1", f.next("CONNECT").first.destination)
        assertTrue(f.heard.none { it.second["type"]?.jsonPrimitive?.content == "LAUNCH" })
    }

    @Test
    fun `a video is loaded where it was left, at the speed chosen, with its subtitles`() {
        val (f, s) = start()
        val media = CastMedia(
            url = "http://192.168.1.5:8080/v/1",
            contentType = "video/mp4",
            title = "Episode 4",
            durationMs = 3_600_500,
            subtitles = listOf(CastMedia.Subtitle(1, "http://192.168.1.5:8080/s/1.vtt", "de", "Deutsch")),
        )
        s.load(media, startMs = 91_000, speed = 1.25f, subtitle = 1)
        val (message, load) = f.next("LOAD")
        assertEquals(CastMessage.MEDIA, message.namespace)
        assertEquals("t-1", message.destination)
        assertEquals(91.0, load["currentTime"]!!.jsonPrimitive.double, 0.0)
        assertEquals(1.25, load["playbackRate"]!!.jsonPrimitive.double, 1e-6)
        val m = load["media"]!!.jsonObject
        assertEquals("http://192.168.1.5:8080/v/1", m["contentId"]!!.jsonPrimitive.content)
        assertEquals("BUFFERED", m["streamType"]!!.jsonPrimitive.content)
        val track = m["tracks"]!!.jsonArray.single().jsonObject
        assertEquals("TEXT", track["type"]!!.jsonPrimitive.content)
        assertEquals("SUBTITLES", track["subtype"]!!.jsonPrimitive.content)
        assertEquals("text/vtt", track["trackContentType"]!!.jsonPrimitive.content)
        assertEquals(listOf(1L), load["activeTrackIds"]!!.jsonArray.map { it.jsonPrimitive.long })
        s.awaitStatus { it.mediaSessionId == 7L }
        assertEquals(3_600_500L, s.status.durationMs)
    }

    @Test
    fun `a rendered stream starts behind its live edge at the encoded speed`() {
        val (f, s) = start()
        s.load(CastMedia("http://x/live.m3u8", "application/vnd.apple.mpegurl", live = true), 0, 1f, null)
        val load = f.next("LOAD").second
        val media = load["media"]!!.jsonObject
        assertEquals("LIVE", media["streamType"]!!.jsonPrimitive.content)
        assertEquals("-1", media["duration"]!!.jsonPrimitive.content)
        assertEquals("FMP4", media["hlsSegmentFormat"]!!.jsonPrimitive.content)
        assertEquals("FMP4", media["hlsVideoSegmentFormat"]!!.jsonPrimitive.content)
        assertEquals(0.0, load["currentTime"]!!.jsonPrimitive.double, 0.0)
        assertEquals(1.0, load["playbackRate"]!!.jsonPrimitive.double, 0.0)
    }

    @Test
    fun `the controls reach the media session the receiver named`() {
        val (f, s) = start()
        s.load(CastMedia("http://x/v", "video/mp4"), startMs = 0, speed = 1f, subtitle = null)
        s.awaitStatus { it.mediaSessionId == 7L }
        s.seek(1_234_567)
        val seek = f.next("SEEK").second
        assertEquals(7L, seek["mediaSessionId"]!!.jsonPrimitive.long)
        assertEquals(1234.567, seek["currentTime"]!!.jsonPrimitive.double, 1e-9)
        assertEquals(null, seek["resumeState"])
        s.seek(1_234_567, autoplay = true)
        val resume = f.next("SEEK").second
        assertEquals("PLAYBACK_START", resume["resumeState"]!!.jsonPrimitive.content)
        s.pause()
        f.next("PAUSE")
        s.awaitStatus { it.state == CastSession.State.PAUSED }
        s.speed(1.0038f)
        assertEquals(1.0038, f.next("SET_PLAYBACK_RATE").second["playbackRate"]!!.jsonPrimitive.double, 1e-6)
        s.subtitle(null)
        assertTrue(f.next("EDIT_TRACKS_INFO").second["activeTrackIds"]!!.jsonArray.isEmpty())
        s.play()
        f.next("PLAY")
    }

    @Test
    fun `the position runs on between statuses at the playback rate`() {
        var now = 0L
        val (_, s) = start(clock = { now })
        s.load(CastMedia("http://x/v", "video/mp4"), startMs = 10_000, speed = 2f, subtitle = null)
        s.awaitStatus { it.mediaSessionId == 7L }
        assertEquals(10_000L, s.positionMs)
        now += 1_500_000_000L
        assertEquals(13_000L, s.positionMs)
        s.pause()
        s.awaitStatus { it.state == CastSession.State.PAUSED }
        now += 5_000_000_000L
        assertEquals(13_000L, s.positionMs)
    }

    @Test
    fun `the heartbeat is answered and kept up`() {
        val (f, _) = start()
        f.send("sender", CastMessage.HEARTBEAT, """{"type":"PING"}""")
        assertEquals(CastMessage.HEARTBEAT, f.next("PONG").first.namespace)
        f.next("PING")
    }

    @Test
    fun `a video that ended or was stopped on the TV is told`() {
        var now = 0L
        val (f, s) = start(clock = { now })
        f.durationS = 2.0
        s.load(CastMedia("http://x/v", "video/mp4"), startMs = 0, speed = 1f, subtitle = null)
        s.awaitStatus { it.mediaSessionId == 7L }
        now += 3_000_000_000L
        f.tick()
        s.awaitStatus { it.idleReason == "FINISHED" }
        assertEquals(CastSession.State.IDLE, s.status.state)
    }

    @Test
    fun `a video the receiver cannot load is told`() {
        val (_, s) = start(unreadable = setOf("http://x/broken"))
        s.load(CastMedia("http://x/broken", "video/x-msvideo"), startMs = 0, speed = 1f, subtitle = null)
        assertTrue(s.awaitStatus { it.idleReason == CastSession.LOAD_FAILED })
    }
}
