package com.hawkynt.mediadroyd.engine.cast

import com.hawkynt.mediadroyd.cast.CastMedia
import com.hawkynt.mediadroyd.cast.CastServer
import com.hawkynt.mediadroyd.cast.CastSession
import com.hawkynt.mediadroyd.engine.MediaRequest
import com.hawkynt.mediadroyd.engine.PlaybackEngine
import com.hawkynt.mediadroyd.engine.PlaybackState
import com.hawkynt.mediadroyd.engine.PlaybackTuning
import com.hawkynt.mediadroyd.engine.Track
import com.hawkynt.mediadroyd.engine.VideoOutput
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Plays on a Chromecast (README "Screens and TV"): [video] and the WebVTT files from [subtitle] are served on the
 * local address of the session [connect] opens (once, on first use). The Default Media Receiver loads them over
 * that connection's network and decodes and times every frame itself.
 * Play, pause, seeks, the speed and the subtitles are sent to it; what it reports comes back as the engine's state and
 * events, told through [deliver] (the screens' thread). Nothing of the picture is on the phone: [videoOutput] is kept
 * but unused. Every message goes out on a thread of its own, never the caller's — Android allows no network on its
 * main thread. A receiver must finish loading within [loadTimeoutMs].
 */
class CastPlaybackEngine(
    private val connect: () -> CastSession,
    private val video: (path: String) -> CastServer.Source?,
    private val subtitle: (MediaRequest.SubtitleFile) -> CastServer.Source?,
    private val describe: (path: String) -> String? = { null },
    private val deliver: (() -> Unit) -> Unit = { it() },
    override val tuning: PlaybackTuning = PlaybackTuning.Mutable(),
    private val loadTimeoutMs: Long = 15_000,
) : PlaybackEngine {

    private val worker = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "cast-engine").apply { isDaemon = true } }
        .apply { removeOnCancelPolicy = true }
    private val listeners = CopyOnWriteArrayList<PlaybackEngine.Listener>()
    private class Receiver(val session: CastSession, val server: CastServer)

    @Volatile private var receiver: Receiver? = null
    private var served = emptyList<String>()
    @Volatile private var textTracks = emptyList<Track>()
    @Volatile private var shownText: Int? = null

    // Where it stands while the receiver has not yet said: the start asked for, a seek not yet taken.
    @Volatile private var pendingMs: Long? = null
    @Volatile private var loaded = false
    private var loadAttempt: Any? = null
    private var loadDeadline: ScheduledFuture<*>? = null

    // Whether the household wants it to play: told before the receiver has loaded the video, it is applied then.
    @Volatile private var wantPlay = false
    @Volatile private var playing = false
    @Volatile private var current = PlaybackState.IDLE

    override var openedPath: String? = null
        private set

    override val state: PlaybackState get() = current

    override val isPlaying: Boolean get() = playing

    /** Whether playback should continue after a failed handoff, even if the receiver never started. */
    val playRequested: Boolean get() = wantPlay

    override val positionMs: Long
        get() = pendingMs ?: receiver?.takeIf { loaded }?.session?.positionMs ?: 0

    override val durationMs: Long get() = receiver?.takeIf { loaded }?.session?.status?.durationMs ?: 0

    override var videoOutput: VideoOutput? = null

    override var speed: Float = 1f
        set(value) {
            field = value
            if (loaded) send { it.speed(value) }
        }

    override var volume: Float = 1f

    override val tracks: List<Track>
        get() = textTracks.mapIndexed { i, t -> t.copy(selected = shownText == i + 1) }

    override var subtitlesOn: Boolean
        get() = shownText != null
        set(value) {
            val id = if (value) (shownText ?: 1).takeIf { it <= textTracks.size } else null
            shownText = id
            if (loaded) send { it.subtitle(id) }
        }

    override var secondSubtitle: String? = null

    @Synchronized
    override fun open(request: MediaRequest, autoPlay: Boolean) {
        clearLoad()
        val attempt = Any().also { loadAttempt = it }
        forgetServed()
        openedPath = request.path
        loaded = false
        wantPlay = autoPlay
        pendingMs = request.startMs
        textTracks = request.subtitles.mapIndexed { i, s ->
            Track("cast-text-${i + 1}", Track.Kind.TEXT, s.language, s.label, source = i + 1)
        }
        shownText = if (textTracks.isNotEmpty()) 1 else null
        setState(PlaybackState.BUFFERING)
        val shown = shownText
        val rate = speed
        worker.execute {
            val source = runCatching { video(request.path) }.getOrNull()
            if (source == null) {
                failLoad(attempt, "cast:unreadable")
                return@execute
            }
            val subtitleSources = request.subtitles.map { runCatching { subtitle(it) }.getOrNull() }
            val title = describe(request.path)
            val connected = runCatching { receiver ?: connectReceiver() }.getOrElse {
                failLoad(attempt, "cast:unreachable")
                return@execute
            }
            val media = synchronized(this) {
                if (!expectLoad(attempt)) return@execute
                val url = connected.server.serve(source)
                val subtitles = subtitleSources.mapIndexedNotNull { i, track ->
                    track?.let {
                        val file = request.subtitles[i]
                        CastMedia.Subtitle(i + 1, connected.server.serve(it), file.language ?: "und", file.label)
                    }
                }
                served = listOf(url) + subtitles.map { it.url }
                CastMedia(url, source.contentType, title = title, subtitles = subtitles)
            }
            runCatching { connected.session.load(media, request.startMs, rate, shown, wantPlay) }
                .onFailure { failLoad(attempt, "cast:lost") }
        }
    }

    override fun play() {
        wantPlay = true
        if (loaded) send { it.play() }
    }

    override fun pause() {
        wantPlay = false
        if (loaded) send { it.pause() }
    }

    override fun seekTo(positionMs: Long) = seek(positionMs, skip = false)

    override fun skipTo(positionMs: Long) = seek(positionMs, skip = true)

    private fun seek(positionMs: Long, skip: Boolean) {
        pendingMs = positionMs
        tell { if (skip) it.onSkipped(positionMs) else it.onSeeked(positionMs) }
        send { it.seek(positionMs) }
    }

    override fun select(kind: Track.Kind, id: String?) {
        if (kind != Track.Kind.TEXT) return
        val index = textTracks.indexOfFirst { it.id == id }.takeIf { it >= 0 }?.plus(1)
        shownText = index
        send { it.subtitle(index) }
        tell { it.onTracksChanged(tracks) }
    }

    override fun addListener(listener: PlaybackEngine.Listener) {
        listeners += listener
    }

    override fun removeListener(listener: PlaybackEngine.Listener) {
        listeners -= listener
    }

    /** Stops the video on the TV and leaves it; idle again. */
    // One at a time with what the receiver reports (onStatus, fail): closing is the last word.
    @Synchronized
    override fun close() {
        clearLoad()
        val connected = receiver
        forgetServed()
        receiver = null
        if (connected != null) {
            val s = connected.session
            // What the receiver says from now on is about a video no longer open here.
            s.onStatus = {}
            connected.server.close()
            worker.execute {
                runCatching { s.stopMedia() }
                s.close()
            }
        }
        worker.shutdown()
        openedPath = null
        loaded = false
        pendingMs = null
        setPlaying(false)
        setState(PlaybackState.IDLE)
    }

    private fun connectReceiver(): Receiver {
        val session = connect()
        try {
            return synchronized(this) {
                check(!worker.isShutdown)
                Receiver(session, CastServer(session.localAddress)).also {
                    session.onStatus = ::onStatus
                    receiver = it
                }
            }
        } catch (failure: Exception) {
            session.close()
            throw failure
        }
    }

    @Synchronized
    private fun onStatus(status: CastSession.Status) {
        if (openedPath == null || current == PlaybackState.IDLE) return
        if (loadAttempt != null && loadDeadline == null && status.state != CastSession.State.CLOSED) return
        val ready = status.state == CastSession.State.PLAYING || status.state == CastSession.State.PAUSED
        if (!loaded && status.mediaSessionId != null && ready) {
            loaded = true
            // Play or pause asked for while it loaded: the receiver brought in line.
            if (wantPlay && status.state == CastSession.State.PAUSED) send { it.play() }
            if (!wantPlay && status.state == CastSession.State.PLAYING) send { it.pause() }
        }
        // The receiver says where it stands now: a start or seek asked for is taken.
        if (loaded) pendingMs = null
        when (status.state) {
            CastSession.State.PLAYING -> {
                clearLoad()
                setPlaying(true)
                setState(PlaybackState.READY)
            }
            CastSession.State.PAUSED -> {
                clearLoad()
                setPlaying(false)
                setState(PlaybackState.READY)
            }
            CastSession.State.BUFFERING, CastSession.State.LOADING -> setState(PlaybackState.BUFFERING)
            CastSession.State.IDLE -> when (status.idleReason) {
                "FINISHED" -> if (current != PlaybackState.ENDED) {
                    setPlaying(false)
                    setState(PlaybackState.ENDED)
                    tell { it.onEnded() }
                }
                CastSession.LOAD_FAILED, "ERROR" -> fail("cast:load")
                else -> Unit
            }
            CastSession.State.CLOSED -> if (openedPath != null) fail("cast:closed")
        }
    }

    @Synchronized
    private fun fail(code: String) {
        if (openedPath == null || current == PlaybackState.IDLE) return
        clearLoad()
        pendingMs = positionMs
        loaded = false
        setPlaying(false)
        setState(PlaybackState.IDLE)
        tell { it.onError(code) }
    }

    @Synchronized
    private fun expectLoad(attempt: Any): Boolean {
        if (loadAttempt !== attempt) return false
        loadDeadline = worker.schedule({ failLoad(attempt, "cast:timeout") }, loadTimeoutMs, TimeUnit.MILLISECONDS)
        return true
    }

    @Synchronized
    private fun failLoad(attempt: Any, code: String) {
        if (loadAttempt === attempt) fail(code)
    }

    private fun clearLoad() {
        loadDeadline?.cancel(false)
        loadDeadline = null
        loadAttempt = null
    }

    private fun send(what: (CastSession) -> Unit) {
        val s = receiver?.session ?: return
        if (worker.isShutdown) return
        worker.execute { runCatching { what(s) } }
    }

    private fun setPlaying(value: Boolean) {
        if (playing == value) return
        playing = value
        tell { it.onPlayingChanged(value) }
    }

    private fun setState(value: PlaybackState) {
        if (current == value) return
        current = value
        tell { it.onStateChanged(value) }
    }

    private fun tell(what: (PlaybackEngine.Listener) -> Unit) = deliver { listeners.forEach(what) }

    private fun forgetServed() {
        receiver?.server?.let { server -> served.forEach(server::forget) }
        served = emptyList()
    }
}
