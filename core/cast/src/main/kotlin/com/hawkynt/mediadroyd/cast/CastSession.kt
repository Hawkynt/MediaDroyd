package com.hawkynt.mediadroyd.cast

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicLong

/**
 * A Chromecast playing for the app: the Default Media Receiver launched on it (or joined where it runs already), a
 * video loaded into it, and the controls sent to it — over a [Link] to the device, its TLS connection (CastLink). What
 * the receiver reports comes in as [status]: its player's state, where it plays ([positionMs], run on between reports
 * at its playback rate by [clock], monotonic nanoseconds), the rate, the length, the subtitles shown.
 *
 * The messages and their fields are the Cast protocol's (CastV2): the namespaces and the receiver's id `receiver-0`,
 * CONNECT, PING / PONG, GET_STATUS, LAUNCH, LOAD, PLAY, PAUSE, SEEK, SET_PLAYBACK_RATE, EDIT_TRACKS_INFO, STOP and
 * MEDIA_STATUS, as Google's Cast references and pychromecast (MIT) send them; the Default Media Receiver's app id
 * [DEFAULT_MEDIA_RECEIVER] from Google's Android sender reference (CastMediaControlIntent).
 */
class CastSession(
    private val link: Link,
    private val clock: () -> Long = System::nanoTime,
    private val heartbeatMs: Long = HEARTBEAT_MS,
) : AutoCloseable {

    /** The connected socket's streams, its [localAddress], and how to close it. */
    class Link(val input: InputStream, val output: OutputStream, val localAddress: InetAddress, val close: () -> Unit)

    /** The sender address selected by the socket route to the receiver. */
    val localAddress: InetAddress get() = link.localAddress

    /** The receiver's player. */
    enum class State { IDLE, LOADING, BUFFERING, PLAYING, PAUSED, CLOSED }

    /**
     * What the receiver reported last: the media session the controls go to, its player's [state] (and why it is idle,
     * as the receiver says: FINISHED, CANCELLED, INTERRUPTED, ERROR), where it was ([atMs]) at [atNanos] of the clock,
     * the playback rate, the length and the subtitles shown.
     */
    data class Status(
        val mediaSessionId: Long? = null,
        val state: State = State.IDLE,
        val idleReason: String? = null,
        val atMs: Long = 0,
        val atNanos: Long = 0,
        val rate: Float = 1f,
        val durationMs: Long? = null,
        val activeTracks: List<Int> = emptyList(),
        val contentId: String? = null,
    )

    private val sender = "sender-" + java.util.UUID.randomUUID().toString().take(8)
    private val requests = AtomicLong(1)
    private val lock = Object()
    @Volatile private var transport: String? = null
    @Volatile private var running: Boolean = true
    private var receiverApps: List<JsonObject>? = null

    /** What the receiver reported last. */
    @Volatile var status = Status()
        private set

    /** Told each new [status]: the state changed, the video ended, the TV closed the receiver (State.CLOSED). */
    @Volatile var onStatus: (Status) -> Unit = {}

    /** Where the receiver plays now, in milliseconds: its last report run on at its rate while it plays. */
    val positionMs: Long
        get() {
            val s = status
            if (s.state != State.PLAYING) return s.atMs
            return s.atMs + ((clock() - s.atNanos) / 1_000_000.0 * s.rate).toLong()
        }

    /**
     * Opens the session: connects, launches the Default Media Receiver unless it runs already, and connects to its
     * transport; keeps the heartbeat up from then on. Blocks until the receiver is ready.
     */
    fun connect() {
        Thread(::readLoop, "cast-read").apply { isDaemon = true; start() }
        send(RECEIVER_ID, CastMessage.CONNECTION, connectMessage())
        Thread(::heartbeat, "cast-heartbeat").apply { isDaemon = true; start() }
        var apps = askApps()
        if (apps.none { it.appId == DEFAULT_MEDIA_RECEIVER }) {
            request(RECEIVER_ID, CastMessage.RECEIVER, "LAUNCH") { put("appId", DEFAULT_MEDIA_RECEIVER) }
            apps = awaitApps { list -> list.any { it.appId == DEFAULT_MEDIA_RECEIVER } }
        }
        val app = apps.first { it.appId == DEFAULT_MEDIA_RECEIVER }
        val id = app["transportId"]?.jsonPrimitive?.content ?: app["sessionId"]!!.jsonPrimitive.content
        send(id, CastMessage.CONNECTION, connectMessage())
        transport = id
        request(id, CastMessage.MEDIA, "GET_STATUS") {}
    }

    /**
     * Loads [media] and plays it from [startMs] at [speed] — or stands paused there where not [autoplay] —, the
     * subtitle track [subtitle] shown (none where null).
     */
    fun load(media: CastMedia, startMs: Long, speed: Float, subtitle: Int?, autoplay: Boolean = true) {
        request(transportId(), CastMessage.MEDIA, "LOAD") {
            putJsonObject("media") {
                put("contentId", media.url)
                put("contentUrl", media.url)
                put("streamType", if (media.live) "LIVE" else "BUFFERED")
                put("contentType", media.contentType)
                putJsonObject("metadata") {
                    put("metadataType", 0)
                    media.title?.let { put("title", it) }
                    media.subtitle?.let { put("subtitle", it) }
                }
                if (media.live) {
                    put("duration", -1)
                    put("hlsSegmentFormat", "FMP4")
                    put("hlsVideoSegmentFormat", "FMP4")
                } else {
                    media.durationMs?.let { put("duration", it / 1000.0) }
                }
                if (media.subtitles.isNotEmpty()) {
                    putJsonArray("tracks") {
                        for (track in media.subtitles) add(
                            buildJsonObject {
                                put("trackId", track.id)
                                put("type", "TEXT")
                                put("subtype", "SUBTITLES")
                                put("trackContentId", track.url)
                                put("trackContentType", "text/vtt")
                                put("language", track.language)
                                put("name", track.name)
                            },
                        )
                    }
                    // Plain white text, outlined, on no box: as the app's own subtitles look.
                    putJsonObject("textTrackStyle") {
                        put("backgroundColor", "#00000000")
                        put("foregroundColor", "#FFFFFFFF")
                        put("edgeType", "OUTLINE")
                        put("edgeColor", "#000000FF")
                    }
                }
            }
            put("autoplay", autoplay)
            put("currentTime", startMs / 1000.0)
            put("playbackRate", speed.toDouble())
            putJsonArray("activeTrackIds") { subtitle?.let { add(JsonPrimitive(it)) } }
        }
    }

    /** Plays on. */
    fun play() = command("PLAY") {}

    /** Pauses. */
    fun pause() = command("PAUSE") {}

    /** Seeks to [ms], resuming if [autoplay] is set. */
    fun seek(ms: Long, autoplay: Boolean = false) = command("SEEK") {
        put("currentTime", ms / 1000.0)
        if (autoplay) put("resumeState", "PLAYBACK_START")
    }

    /** Plays at [rate]: the chosen speed, with the pitch kept. */
    fun speed(rate: Float) = command("SET_PLAYBACK_RATE") { put("playbackRate", rate.toDouble()) }

    /** Shows the subtitle track [id], none where null. */
    fun subtitle(id: Int?) = command("EDIT_TRACKS_INFO") {
        putJsonArray("activeTrackIds") { id?.let { add(JsonPrimitive(it)) } }
    }

    /** Ends the video on the receiver; the receiver itself stays for the next. */
    fun stopMedia() = command("STOP") {}

    /** Requests the receiver's current state and playhead. */
    fun refreshStatus() = request(transportId(), CastMessage.MEDIA, "GET_STATUS") {}

    /** Waits until a [status] satisfies [what], at most [timeoutMs]; whether one did. */
    fun awaitStatus(timeoutMs: Long = 5_000, what: (Status) -> Boolean): Boolean {
        val until = System.currentTimeMillis() + timeoutMs
        synchronized(lock) {
            while (!what(status)) {
                val left = until - System.currentTimeMillis()
                if (left <= 0) return false
                lock.wait(left)
            }
        }
        return true
    }

    /** Leaves the receiver (playing on, should it be) and closes the connection. */
    override fun close() {
        if (!running) return
        running = false
        transport?.let { runCatching { send(it, CastMessage.CONNECTION, buildJsonObject { put("type", "CLOSE") }) } }
        runCatching { link.close() }
        update(status.copy(state = State.CLOSED))
    }

    private fun connectMessage() = buildJsonObject {
        put("type", "CONNECT")
        putJsonObject("origin") {}
    }

    private fun transportId() = transport ?: error("the receiver is not connected")

    private fun command(type: String, fields: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) {
        val session = status.mediaSessionId ?: return
        request(transportId(), CastMessage.MEDIA, type) {
            put("mediaSessionId", session)
            fields()
        }
    }

    private fun request(
        to: String,
        namespace: String,
        type: String,
        fields: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit,
    ) = send(to, namespace, buildJsonObject {
        put("type", type)
        put("requestId", requests.getAndIncrement())
        fields()
    })

    private fun send(to: String, namespace: String, json: JsonObject) = synchronized(link.output) {
        CastMessage.write(link.output, CastMessage(sender, to, namespace, json.toString()))
    }

    private val JsonObject.appId get() = this["appId"]?.jsonPrimitive?.content

    private fun askApps(): List<JsonObject> {
        synchronized(lock) { receiverApps = null }
        request(RECEIVER_ID, CastMessage.RECEIVER, "GET_STATUS") {}
        return awaitApps { true }
    }

    private fun awaitApps(what: (List<JsonObject>) -> Boolean): List<JsonObject> {
        val until = System.currentTimeMillis() + LAUNCH_TIMEOUT_MS
        synchronized(lock) {
            while (true) {
                receiverApps?.takeIf(what)?.let { return it }
                val left = until - System.currentTimeMillis()
                if (left <= 0 || !running) throw java.io.IOException("the Chromecast did not start its receiver")
                lock.wait(left)
            }
        }
    }

    private fun heartbeat() {
        while (running) {
            runCatching { send(RECEIVER_ID, CastMessage.HEARTBEAT, buildJsonObject { put("type", "PING") }) }
                .onFailure { close() }
            Thread.sleep(heartbeatMs)
        }
    }

    private fun readLoop() {
        while (running) {
            val message = runCatching { CastMessage.read(link.input) }.getOrNull() ?: break
            val json = message.json
                ?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() } ?: continue
            when (json["type"]?.jsonPrimitive?.content) {
                "PING" -> runCatching {
                    send(message.source, CastMessage.HEARTBEAT, buildJsonObject { put("type", "PONG") })
                }
                "RECEIVER_STATUS" -> synchronized(lock) {
                    receiverApps = json["status"]?.jsonObject?.get("applications")?.let { it as? JsonArray }
                        ?.map { it.jsonObject }.orEmpty()
                    lock.notifyAll()
                }
                "MEDIA_STATUS" -> mediaStatus(json)
                // The receiver could not play what it was given: a codec or container it lacks, an address unreached.
                "LOAD_FAILED" -> update(status.copy(state = State.IDLE, idleReason = LOAD_FAILED))
                // The receiver closed its transport: the TV switched to something else.
                "CLOSE" -> if (message.source == transport) break
            }
        }
        if (running) close()
    }

    private fun mediaStatus(json: JsonObject) {
        val entries = json["status"] as? JsonArray ?: return
        val entry = entries.firstOrNull()?.jsonObject
        if (entry == null) {
            update(status.copy(mediaSessionId = null, state = State.IDLE, atMs = positionMs, atNanos = clock(),
                contentId = null))
            return
        }
        fun number(key: String) = entry[key]?.jsonPrimitive?.doubleOrNull
        val state = runCatching { State.valueOf(entry["playerState"]!!.jsonPrimitive.content) }
            .getOrDefault(status.state)
        val media = entry["media"] as? JsonObject
        val mediaSessionId = entry["mediaSessionId"]?.jsonPrimitive?.longOrNull ?: status.mediaSessionId
        update(
            Status(
                mediaSessionId = mediaSessionId,
                state = state,
                idleReason = entry["idleReason"]?.jsonPrimitive?.content,
                atMs = number("currentTime")?.let { (it * 1000).toLong() } ?: positionMs,
                atNanos = clock(),
                rate = number("playbackRate")?.toFloat() ?: status.rate,
                durationMs = media?.get("duration")?.jsonPrimitive?.doubleOrNull
                    ?.takeIf { it >= 0 }?.let { (it * 1000).toLong() }
                    ?: status.durationMs,
                activeTracks = (entry["activeTrackIds"] as? JsonArray)
                    ?.mapNotNull { it.jsonPrimitive.longOrNull?.toInt() } ?: status.activeTracks,
                contentId = media?.get("contentId")?.jsonPrimitive?.content
                    ?: status.contentId.takeIf { mediaSessionId == status.mediaSessionId },
            ),
        )
    }

    private fun update(next: Status) {
        synchronized(lock) {
            status = next
            lock.notifyAll()
        }
        onStatus(next)
    }

    companion object {
        /** The Cast Default Media Receiver (Google's CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID). */
        const val DEFAULT_MEDIA_RECEIVER = "CC1AD845"

        /** [Status.idleReason] where the receiver could not load the video (its LOAD_FAILED). */
        const val LOAD_FAILED = "LOAD_FAILED"

        /** The device itself, as the protocol addresses it. */
        const val RECEIVER_ID = "receiver-0"

        /** A PING this often: the device drops a connection silent for more than a few seconds. */
        private const val HEARTBEAT_MS = 5_000L

        /** How long the receiver may take to start. */
        private const val LAUNCH_TIMEOUT_MS = 20_000L
    }
}
