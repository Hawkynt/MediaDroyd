package com.hawkynt.mediadroyd.engine

import java.util.concurrent.CopyOnWriteArrayList

/**
 * The engine the screens hold while the picture may move to another screen — a Chromecast (README "Screens and TV"):
 * everything goes to the [active] engine, the phone's own ([local]) to begin with; [handTo] hands the video open to
 * another — where it stood, playing or paused, at its speed, with the subtitle file shown — and from then on the
 * screens hear that one's events alone. The queue, binge mode, resume and the skips go on above it unchanged. The
 * picture output and the tuning stay the phone's: a Chromecast takes neither.
 */
class HandoverEngine(private val local: PlaybackEngine) : PlaybackEngine {

    private val listeners = CopyOnWriteArrayList<PlaybackEngine.Listener>()
    private var request: MediaRequest? = null

    // Hears the active engine and tells the screens.
    private val relay = object : PlaybackEngine.Listener {
        override fun onPlayingChanged(playing: Boolean) = listeners.forEach { it.onPlayingChanged(playing) }
        override fun onEnded() = listeners.forEach { it.onEnded() }
        override fun onStateChanged(state: PlaybackState) = listeners.forEach { it.onStateChanged(state) }
        override fun onSeeked(positionMs: Long) = listeners.forEach { it.onSeeked(positionMs) }
        override fun onSkipped(positionMs: Long) = listeners.forEach { it.onSkipped(positionMs) }
        override fun onFirstFrame() = listeners.forEach { it.onFirstFrame() }
        override fun onDecoder(kind: Track.Kind, name: String) = listeners.forEach { it.onDecoder(kind, name) }
        override fun onTracksChanged(tracks: List<Track>) = listeners.forEach { it.onTracksChanged(tracks) }
        override fun onVideoSize(width: Int, height: Int, pixelAspect: Float) =
            listeners.forEach { it.onVideoSize(width, height, pixelAspect) }
        override fun onError(code: String) = listeners.forEach { it.onError(code) }
    }

    /** The engine playing now. */
    var active: PlaybackEngine = local
        private set

    init {
        local.addListener(relay)
    }

    /**
     * Hands the video open to [target]: opened there where it stands now, playing on if it played, at the same speed,
     * the subtitle file [shown] (the track the screens show, by default the active engine's) picked there too — the
     * same file beside the video, else the same language; the engine left is paused and heard no more. With nothing
     * open, the next video simply opens on [target].
     */
    fun handTo(
        target: PlaybackEngine,
        shown: Track? = active.tracks.firstOrNull { it.kind == Track.Kind.TEXT && it.selected },
    ) {
        if (target === active) return
        val from = active
        val open = request?.takeIf { from.openedPath != null }
        val positionMs = from.positionMs
        val playing = from.isPlaying
        val subtitles = from.subtitlesOn
        from.removeListener(relay)
        if (open != null) from.pause()
        target.addListener(relay)
        active = target
        target.speed = from.speed
        if (open == null) return
        target.open(open.copy(startMs = positionMs), autoPlay = playing)
        val text = Tracks.of(target.tracks, Track.Kind.TEXT)
        val match = shown?.let { s ->
            text.firstOrNull { s.source > 0 && it.source == s.source } ?: text.firstOrNull { it.language == s.language }
        }
        when {
            !subtitles -> target.subtitlesOn = false
            match != null -> target.select(Track.Kind.TEXT, match.id)
        }
    }

    override val tuning: PlaybackTuning get() = local.tuning

    override fun open(request: MediaRequest, autoPlay: Boolean) {
        this.request = request
        active.open(request, autoPlay)
    }

    override fun play() = active.play()

    override fun pause() = active.pause()

    override fun seekTo(positionMs: Long) = active.seekTo(positionMs)

    override fun skipTo(positionMs: Long) = active.skipTo(positionMs)

    override val openedPath: String? get() = active.openedPath

    override val positionMs: Long get() = active.positionMs

    override val durationMs: Long get() = active.durationMs

    override val isPlaying: Boolean get() = active.isPlaying

    override val state: PlaybackState get() = active.state

    override var videoOutput: VideoOutput?
        get() = local.videoOutput
        set(value) {
            local.videoOutput = value
        }

    override val frameRate: Float get() = active.frameRate

    override val videoFormat: VideoFormat? get() = active.videoFormat

    override val report: PlaybackReport? get() = active.report

    override var speed: Float
        get() = active.speed
        set(value) {
            active.speed = value
        }

    override var volume: Float
        get() = active.volume
        set(value) {
            active.volume = value
        }

    override val tracks: List<Track> get() = active.tracks

    override fun select(kind: Track.Kind, id: String?) = active.select(kind, id)

    override var subtitlesOn: Boolean
        get() = active.subtitlesOn
        set(value) {
            active.subtitlesOn = value
        }

    override var secondSubtitle: String?
        get() = active.secondSubtitle
        set(value) {
            active.secondSubtitle = value
        }

    override fun addListener(listener: PlaybackEngine.Listener) {
        listeners += listener
    }

    override fun removeListener(listener: PlaybackEngine.Listener) {
        listeners -= listener
    }

    /** Closes the phone's engine and the one handed to. */
    override fun close() {
        if (active !== local) active.close()
        local.close()
    }
}
