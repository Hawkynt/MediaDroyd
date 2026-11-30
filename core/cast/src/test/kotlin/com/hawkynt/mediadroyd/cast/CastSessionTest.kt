package com.hawkynt.mediadroyd.cast

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class CastSessionTest {

    /**
     * A Chromecast as far as the tests need one: answers GET_STATUS and LAUNCH on the receiver namespace, LOAD and
     * the media commands on the app's transport, each with the status a real one sends, and notes every message.
     */
    private inner class FakeChromecast(private val running: Boolean = false) {
        val toSession = PipedInputStream(1 shl 16)
        private val fromFake = PipedOutputStream(toSession)
        val fromSession = PipedOutputStream()
        private val intoFake = PipedInputStream(fromSession, 1 shl 16)
        val heard = LinkedBlockingQueue<Pair<CastMessage, JsonObject>>()
        @Volatile var launched = running
        @Volatile var state = "IDLE"
        @Volatile var time = 0.0
        @Volatile var rate = 1.0
        @Volatile var tracks = listOf<Long>()
        // Nothing loaded yet: a receiver then reports no media session at all.
        @Volatile var loaded = false

        private val thread = Thread {
            while (true) {
                val m = runCatching { CastMessage.read(intoFake) }.getOrNull() ?: break
                val json = Json.parseToJsonElement(m.json ?: "{}").jsonObject
                heard += m to json
                val id = json["requestId"]?.jsonPrimitive?.long ?: 0
                when (json["type"]?.jsonPrimitive?.content) {
                    "PING" -> send(m.source, m.namespace, """{"type":"PONG"}""")
                    "GET_STATUS" -> if (m.namespace == CastMessage.RECEIVER) {
                        receiverStatus(m.source, id)
                    } else {
                        mediaStatus(m.source, id)
                    }
                    "LAUNCH" -> {
                        launched = true
                        receiverStatus(m.source, id)
                    }
                    "LOAD" -> {
                        time = json["currentTime"]?.jsonPrimitive?.double ?: 0.0
                        rate = json["playbackRate"]?.jsonPrimitive?.double ?: 1.0
                        tracks = json["activeTrackIds"]?.jsonArray?.map { it.jsonPrimitive.long }.orEmpty()
                        state = "PLAYING"
                        loaded = true
                        mediaStatus(m.source, id)
                    }
                    "PAUSE" -> { state = "PAUSED"; mediaStatus(m.source, id) }
                    "PLAY" -> { state = "PLAYING"; mediaStatus(m.source, id) }
                    "SEEK" -> { time = json["currentTime"]!!.jsonPrimitive.double; mediaStatus(m.source, id) }
                    "SET_PLAYBACK_RATE" -> {
                        rate = json["playbackRate"]!!.jsonPrimitive.double
                        mediaStatus(m.source, id)
                    }
                    "EDIT_TRACKS_INFO" -> {
                        tracks = json["activeTrackIds"]!!.jsonArray.map { it.jsonPrimitive.long }
                        mediaStatus(m.source, id)
                    }
                    "STOP" -> { state = "IDLE"; mediaStatus(m.source, id, idle = "CANCELLED") }
                }
            }
        }.apply { isDaemon = true; start() }

        fun send(to: String, namespace: String, json: String, from: String = "receiver-0") =
            synchronized(fromFake) { CastMessage.write(fromFake, CastMessage(from, to, namespace, json)) }

        private fun receiverStatus(to: String, id: Long) {
            val apps = if (launched) {
                """[{"appId":"CC1AD845","displayName":"Default Media Receiver",""" +
                    """"sessionId":"s-1","transportId":"t-1"}]"""
            } else {
                "[]"
            }
            val json = """{"type":"RECEIVER_STATUS","requestId":$id,"status":{"applications":$apps}}"""
            send(to, CastMessage.RECEIVER, json)
        }

        fun mediaStatus(to: String, id: Long, idle: String? = null) = if (!loaded) {
            send(to, CastMessage.MEDIA, """{"type":"MEDIA_STATUS","requestId":$id,"status":[]}""", from = "t-1")
        } else send(
            to, CastMessage.MEDIA,
            """{"type":"MEDIA_STATUS","requestId":$id,"status":[{"mediaSessionId":7,"playerState":"$state",""" +
                (idle?.let { """"idleReason":"$it",""" } ?: "") +
                """"currentTime":$time,"playbackRate":$rate,"activeTrackIds":$tracks,"media":{"duration":3600.5}}]}""",
            from = "t-1",
        )

        /** The next message the session sent of [type], skipping heartbeats and the like. */
        fun next(type: String): Pair<CastMessage, JsonObject> {
            while (true) {
                val m = heard.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("no $type")
                if (m.second["type"]?.jsonPrimitive?.content == type) return m
            }
        }

        fun close() {
            runCatching { fromFake.close() }
            runCatching { intoFake.close() }
        }
    }

    private var fake: FakeChromecast? = null
    private var session: CastSession? = null

    private fun start(
        running: Boolean = false,
        clock: () -> Long = System::nanoTime,
    ): Pair<FakeChromecast, CastSession> {
        val f = FakeChromecast(running).also { fake = it }
        val s = CastSession(CastSession.Link(f.toSession, f.fromSession) {}, clock, heartbeatMs = 20)
            .also { session = it }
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
    fun `the controls reach the media session the receiver named`() {
        val (f, s) = start()
        s.load(CastMedia("http://x/v", "video/mp4"), startMs = 0, speed = 1f, subtitle = null)
        s.awaitStatus { it.mediaSessionId == 7L }
        s.seek(1_234_567)
        val seek = f.next("SEEK").second
        assertEquals(7L, seek["mediaSessionId"]!!.jsonPrimitive.long)
        assertEquals(1234.567, seek["currentTime"]!!.jsonPrimitive.double, 1e-9)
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
        val (f, s) = start(clock = { now })
        s.load(CastMedia("http://x/v", "video/mp4"), startMs = 10_000, speed = 2f, subtitle = null)
        s.awaitStatus { it.mediaSessionId == 7L }
        assertEquals(10_000L, s.positionMs)
        now += 1_500_000_000L
        assertEquals(13_000L, s.positionMs)
        f.state = "PAUSED"
        f.mediaStatus("sender", 0)
        s.awaitStatus { it.state == CastSession.State.PAUSED }
        now += 5_000_000_000L
        assertEquals(10_000L, s.positionMs)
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
        val (f, s) = start()
        s.load(CastMedia("http://x/v", "video/mp4"), startMs = 0, speed = 1f, subtitle = null)
        s.awaitStatus { it.mediaSessionId == 7L }
        f.state = "IDLE"
        f.mediaStatus("sender", 0, idle = "FINISHED")
        s.awaitStatus { it.idleReason == "FINISHED" }
        assertEquals(CastSession.State.IDLE, s.status.state)
    }
}
