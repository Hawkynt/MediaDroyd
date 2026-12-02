package com.hawkynt.mediadroyd.cast

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * A Chromecast as far as the tests need one: answers GET_STATUS and LAUNCH on the receiver namespace, LOAD and the
 * media commands on the app's transport, each with the status a real one sends, and notes every message ([heard]).
 * Its player's time runs on [clock] (nanoseconds) while it plays, at the playback rate, to the end of a video
 * [durationS] long — then it reports FINISHED. A video whose address is among [unreadable] fails to load. Talk to it
 * through [link].
 */
class FakeChromecast(
    running: Boolean = false,
    private val clock: () -> Long = System::nanoTime,
    @Volatile var durationS: Double = 3600.5,
    val unreadable: Set<String> = emptySet(),
    localAddress: java.net.InetAddress = java.net.InetAddress.getLoopbackAddress(),
) : AutoCloseable {
    private val down = BytePipe()
    private val up = BytePipe()
    private val toSession = down.input
    private val fromFake = down.output
    private val fromSession = up.output
    private val intoFake = up.input

    /**
     * The other end of the fake, for CastSession. Closed by the session, only its own side closes — what it wrote
     * last still reaches the fake, as over a real connection.
     */
    val link = CastSession.Link(toSession, fromSession, localAddress) {
        runCatching { fromSession.close() }
        runCatching { toSession.close() }
    }

    /** Every message the session sent, in order. */
    val heard = LinkedBlockingQueue<Pair<CastMessage, JsonObject>>()

    // Every type heard, kept for the failure message.
    private val log = java.util.concurrent.CopyOnWriteArrayList<String>()

    @Volatile var launched = running
    @Volatile var state = "IDLE"
        private set
    @Volatile var rate = 1.0
    @Volatile var tracks = listOf<Long>()

    // Nothing loaded yet: a receiver then reports no media session at all.
    @Volatile var loaded = false
    @Volatile var ignoreLoads = false
    @Volatile private var baseS = 0.0
    @Volatile private var baseNanos = 0L
    @Volatile private var lastTo = "sender"

    /** Where its player stands now, in seconds. */
    val time: Double
        get() = if (state == "PLAYING") {
            minOf(durationS, baseS + (clock() - baseNanos) / 1e9 * rate)
        } else {
            baseS
        }

    private fun setTime(seconds: Double) {
        baseS = seconds
        baseNanos = clock()
    }

    private fun turn(next: String) {
        setTime(time)
        state = next
    }

    private val thread = Thread {
        while (true) {
            val m = runCatching { CastMessage.read(intoFake) }.getOrNull() ?: break
            val json = Json.parseToJsonElement(m.json ?: "{}").jsonObject
            heard += m to json
            log += json["type"]?.jsonPrimitive?.content ?: "?"
            lastTo = m.source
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
                "LOAD" -> if (!ignoreLoads) load(m.source, id, json)
                "PAUSE" -> {
                    turn("PAUSED")
                    mediaStatus(m.source, id)
                }
                "PLAY" -> {
                    turn("PLAYING")
                    mediaStatus(m.source, id)
                }
                "SEEK" -> {
                    setTime(json["currentTime"]!!.jsonPrimitive.double)
                    mediaStatus(m.source, id)
                }
                "SET_PLAYBACK_RATE" -> {
                    setTime(time)
                    rate = json["playbackRate"]!!.jsonPrimitive.double
                    mediaStatus(m.source, id)
                }
                "EDIT_TRACKS_INFO" -> {
                    tracks = json["activeTrackIds"]!!.jsonArray.map { it.jsonPrimitive.long }
                    mediaStatus(m.source, id)
                }
                "STOP" -> {
                    turn("IDLE")
                    mediaStatus(m.source, id, idle = "CANCELLED")
                }
            }
        }
    }.apply {
        isDaemon = true
        start()
    }

    private fun load(to: String, id: Long, json: JsonObject) {
        val url = json["media"]!!.jsonObject["contentId"]!!.jsonPrimitive.content
        if (url in unreadable) {
            send(to, CastMessage.MEDIA, """{"type":"LOAD_FAILED","requestId":$id}""", from = "t-1")
            return
        }
        rate = json["playbackRate"]?.jsonPrimitive?.double ?: 1.0
        tracks = json["activeTrackIds"]?.jsonArray?.map { it.jsonPrimitive.long }.orEmpty()
        state = if (json["autoplay"]?.jsonPrimitive?.content == "false") "PAUSED" else "PLAYING"
        setTime(json["currentTime"]?.jsonPrimitive?.double ?: 0.0)
        loaded = true
        mediaStatus(to, id)
    }

    /**
     * Sends [json] on [namespace] to [to], as from [from]. Into a connection the session has closed it is lost, as a
     * real receiver's reply would be — the fake goes on reading what the session sent before.
     */
    fun send(to: String, namespace: String, json: String, from: String = "receiver-0") {
        runCatching { synchronized(fromFake) { CastMessage.write(fromFake, CastMessage(from, to, namespace, json)) } }
    }

    private fun receiverStatus(to: String, id: Long) {
        val apps = if (launched) {
            """[{"appId":"CC1AD845","displayName":"Default Media Receiver",""" +
                """"sessionId":"s-1","transportId":"t-1"}]"""
        } else {
            "[]"
        }
        send(to, CastMessage.RECEIVER, """{"type":"RECEIVER_STATUS","requestId":$id,"status":{"applications":$apps}}""")
    }

    /** Reports the player's status, unasked where [id] is 0; IDLE for [idle]'s reason where given. */
    fun mediaStatus(to: String = lastTo, id: Long = 0, idle: String? = null) {
        if (!loaded) {
            send(to, CastMessage.MEDIA, """{"type":"MEDIA_STATUS","requestId":$id,"status":[]}""", from = "t-1")
            return
        }
        send(
            to, CastMessage.MEDIA,
            """{"type":"MEDIA_STATUS","requestId":$id,"status":[{"mediaSessionId":7,"playerState":"$state",""" +
                (idle?.let { """"idleReason":"$it",""" } ?: "") +
                """"currentTime":$time,"playbackRate":$rate,"activeTrackIds":$tracks,""" +
                """"media":{"duration":$durationS}}]}""",
            from = "t-1",
        )
    }

    /** Ends the video where its time has run out, as a receiver tells it: IDLE, FINISHED. */
    fun tick() {
        if (state == "PLAYING" && time >= durationS) {
            turn("IDLE")
            mediaStatus(idle = "FINISHED")
        }
    }

    /** The next message the session sent of [type], skipping heartbeats and the like. */
    fun next(type: String): Pair<CastMessage, JsonObject> {
        while (true) {
            val m = heard.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("no $type; heard $log")
            if (m.second["type"]?.jsonPrimitive?.content == type) return m
        }
    }

    override fun close() {
        runCatching { fromFake.close() }
        runCatching { intoFake.close() }
    }
}
