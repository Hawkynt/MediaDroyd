package com.hawkynt.mediadroyd.engine.desktop

import com.hawkynt.mediadroyd.engine.MediaRequest
import com.hawkynt.mediadroyd.engine.PlaybackEngine
import com.hawkynt.mediadroyd.engine.PlaybackReport
import com.hawkynt.mediadroyd.engine.PlaybackState
import com.hawkynt.mediadroyd.engine.PlaybackTuning
import com.hawkynt.mediadroyd.engine.Track
import com.hawkynt.mediadroyd.engine.VideoFormat
import com.hawkynt.mediadroyd.engine.VideoOutput
import com.hawkynt.mediadroyd.library.FsFile
import com.hawkynt.mediadroyd.player.AssFrame
import com.hawkynt.mediadroyd.player.AssPicture
import com.hawkynt.mediadroyd.player.AssTrack
import com.hawkynt.mediadroyd.player.FileLoudness
import com.hawkynt.mediadroyd.player.LibAss
import com.hawkynt.mediadroyd.player.LoudnessChain
import com.hawkynt.mediadroyd.player.PictureCrop
import com.hawkynt.mediadroyd.player.PlaybackMath
import com.hawkynt.mediadroyd.player.SubtitleLook
import org.bytedeco.ffmpeg.global.avutil
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingDeque

/**
 * The desktop playback engine: a [MediaReader] on a thread of its own decodes ahead — the sound into the
 * [AudioSink], which paces it (with the sound set later, through [HeldSound] as far as that delay), the pictures into
 * a short queue — and the clock is the sound's: the time the reader started from plus what the sink has played (wall
 * time where the file has no sound). [picture] hands out the latest picture due by that clock, for the window to draw
 * at its next refresh, and [moment] that picture with the ones around it for the stage. With [film] on, the pictures
 * go through Film on their way to the queue.
 * ASS/SSA subtitles — the file's own streams and files beside it — are drawn by libass where the native library
 * carries it ([subtitlePicture]: styles, positions, karaoke, signs, the file's attached fonts); everything else, and
 * ASS without it, as lines of text ([subtitle]). Its one picture output is the window's stage ([StageOutput]), which
 * takes the moment due at each refresh.
 */
class DesktopPlaybackEngine(
    override val tuning: PlaybackTuning,
    /** The file behind a network source's location (SourceFiles.resolve); null for a local path FFmpeg opens. */
    private val files: (String) -> FsFile? = { null },
    private val sinkFactory: () -> AudioSink = { JavaSoundSink() },
) : PlaybackEngine {

    // Only the video's own picture is worth a graphics chip's decoder: not the cover art of a sound file beside it.
    private fun readerOf(
        location: String,
        decoders: List<HardwareDecoding.Device> = emptyList(),
        readAhead: Boolean = false,
    ) = MediaReader(location, files(location), decoders, readAhead = readAhead)

    private val listeners = CopyOnWriteArrayList<PlaybackEngine.Listener>()
    // As many as picturesAhead allows: a few, more while the sound is set sooner than the picture.
    private val pictures = LinkedBlockingDeque<MediaReader.Picture>()
    private val lock = Object()

    @Volatile private var reader: MediaReader? = null

    /**
     * What every picture goes through as it is decoded, ahead of its showing, before it is queued (the station logo
     * found by itself, LiveLogoRemoval); null: nothing.
     */
    @Volatile var pictureFilter: ((MediaReader.Picture) -> MediaReader.Picture)? = null
    @Volatile private var sink: AudioSink? = null
    @Volatile private var thread: Thread? = null
    @Volatile private var running = false
    @Volatile private var playing = false
    @Volatile private var ended = false
    @Volatile private var pendingSeekMs: Long? = null
    // A seek the reader has taken in: the position until the first picture or sound from there (or the end) arrives.
    @Volatile private var settlingMs: Long? = null
    @Volatile private var pendingAudio: String? = null
    @Volatile private var soundFiles: List<String> = emptyList()
    // What was opened last, for the report's files.
    @Volatile private var openedRequest: MediaRequest? = null
    @Volatile private var selectedSound: String? = null
    @Volatile private var pendingSpeed: Float? = null
    // Where the clock started (a position, at that much played) and at what pace: swapped whole, as the reader
    // thread moves it on while the window's reads it.
    @Volatile private var clock = Clock(0, 0, 1f)
    @Volatile private var hasSound = false
    @Volatile private var pictureGapMs = 40L
    @Volatile private var pictureBytes = 1
    @Volatile private var wallStartNs = 0L
    @Volatile private var wallPausedMs = 0L
    @Volatile private var shown: MediaReader.Picture? = null
    @Volatile private var shownBefore: MediaReader.Picture? = null
    @Volatile private var shownEarlier: MediaReader.Picture? = null

    // The pictures shown before [shownEarlier], newest first (Moment.older).
    @Volatile private var shownOlder: List<MediaReader.Picture> = emptyList()
    @Volatile private var filmChanged = false
    // The subtitle track to read from the file next: a track id, "" for none of the file's own.
    @Volatile private var pendingText: String? = null
    @Volatile private var sidecars: List<Sidecar> = emptyList()
    @Volatile private var selectedText: String? = null
    @Volatile private var fonts: List<Pair<String, ByteArray>> = emptyList()
    @Volatile private var ass: AssTrack? = null
    @Volatile private var assShown = false
    private val cues = java.util.concurrent.CopyOnWriteArrayList<MediaReader.Cue>()

    // The subtitle track shown second, at the top (secondSubtitle): the same, for it.
    @Volatile private var pendingSecond: String? = null
    @Volatile private var secondText: String? = null
    @Volatile private var secondAss: AssTrack? = null
    @Volatile private var secondAssShown = false
    private val secondCues = java.util.concurrent.CopyOnWriteArrayList<MediaReader.Cue>()

    override var openedPath: String? = null
        private set

    /** The window's stage, which takes the pictures by [moment] at each refresh of the screen it shows on. */
    class StageOutput : VideoOutput

    @Volatile override var state: PlaybackState = PlaybackState.IDLE
        private set

    // A change of state, told. [from]: only from that state; [settled]: only with no seek waiting — checked under
    // the lock a seek is asked under, so the reader's thread cannot call a seek done that is still to come.
    private fun moveTo(
        next: PlaybackState,
        from: PlaybackState? = null,
        settled: Boolean = false,
        also: () -> Unit = {},
    ) {
        synchronized(lock) {
            also()
            if (state == next || (from != null && state != from) || (settled && pendingSeekMs != null)) return
            state = next
        }
        listeners.forEach { it.onStateChanged(next) }
    }

    override var videoOutput: VideoOutput? = null
        set(value) {
            require(value == null || value is StageOutput) { "the desktop engine shows its pictures on a StageOutput" }
            field = value
            framed = false
        }

    // The first picture since the last open or new output has been handed out (onFirstFrame).
    @Volatile private var framed = false

    override fun open(request: MediaRequest, autoPlay: Boolean) {
        stop()
        moveTo(PlaybackState.BUFFERING)
        val opened = try {
            // Read ahead once for everyone: the analysis taps the film's sound from it (SharedReads, #535).
            // A film rendered ahead (#456) read in its place: its picture with the networks baked in, its sound and
            // subtitles copied from it.
            readerOf(request.prepared ?: request.path, HardwareDecoding.candidates(softwareDecoding), readAhead = true)
                .also { SharedReads.put(request.path, it) }
        } catch (failed: Exception) {
            moveTo(PlaybackState.IDLE)
            throw failed
        }
        opened.keepPlanes = keepPlanes
        reader = opened
        openedPath = request.path
        hasSound = opened.tracks.any { it.kind == Track.Kind.AUDIO }
        soundFiles = request.audio
        openedRequest = request
        selectedSound = opened.tracks.firstOrNull { it.kind == Track.Kind.AUDIO && it.selected }?.id
        // The household's audio language (Settings), where the file has a sound in it — as Media3 picks it on the phone.
        preferredSound(opened.tracks, request.audioLanguage)?.takeIf { it.id != selectedSound }?.let {
            opened.selectAudio(it.id.toInt())
            selectedSound = it.id
        }
        // Subtitle files beside the video, read whole now: they are small.
        sidecars = request.subtitles.mapIndexedNotNull { i, file ->
            runCatching {
                readerOf(file.path).use { r ->
                    val own = r.tracks.first { it.kind == Track.Kind.TEXT }
                    val index = own.id.toInt()
                    r.selectText(index)
                    val read = generateSequence { r.read() }.toList()
                    Sidecar(
                        Track(
                            "sidecar:$i", Track.Kind.TEXT, file.language, file.label, source = i + 1,
                            format = own.format,
                        ),
                        read.filterIsInstance<MediaReader.Cue>(),
                        r.assHeader(index),
                        read.filterIsInstance<MediaReader.AssEvent>(),
                    )
                }
            }.getOrNull()
        }
        selectedText = null
        secondText = null
        secondAss?.close()
        secondAss = null
        secondCues.clear()
        // The fonts the file carries, for its ASS subtitles and those beside it.
        fonts = if (libass) opened.fonts else emptyList()
        cues.clear()
        sink = sinkFactory().also { if (hasSound || soundFiles.isNotEmpty()) it.open(MediaReader.SAMPLE_RATE, 2) }
        sink?.volume = volume
        clock = Clock(0, 0, 1f)
        settlingMs = null
        ended = false
        shown = null
        shownBefore = null
        shownEarlier = null
        shownOlder = emptyList()
        filmChanged = true
        pictures.clear()
        if (request.startMs > 0) {
            opened.seek(request.startMs)
            clock = Clock(request.startMs, 0, 1f)
        }
        wallStartNs = System.nanoTime()
        wallPausedMs = 0
        // The speed carries over from the video before: the new reader's filter takes it in at once.
        pendingSpeed = speed.takeIf { it != 1f }
        running = true
        thread = Thread({ readLoop(opened) }, "mediadroyd-reader").apply {
            isDaemon = true
            start()
        }
        framed = false
        moveTo(PlaybackState.READY)
        val chip = opened.hardware?.let { " (${it.ffmpegName})" }.orEmpty()
        val decoders = listOfNotNull(
            opened.videoDecoder?.let { Track.Kind.VIDEO to it + chip },
            opened.audioDecoder?.let { Track.Kind.AUDIO to it },
        )
        listeners.forEach {
            it.onTracksChanged(tracks)
            it.onVideoSize(opened.width, opened.height, opened.pixelAspect)
            for ((kind, name) in decoders) it.onDecoder(kind, name)
        }
        if (autoPlay) play() else pause()
    }

    private fun readLoop(source: MediaReader) {
        // A sound file beside the video, when one is picked: read alongside, whichever of the two is behind.
        var soundSource: MediaReader? = null
        var pictureMs = Long.MIN_VALUE
        var soundMs = Long.MIN_VALUE
        val tempo = Tempo()
        var voiced = ShortArray(0)
        val pulldown = Film()
        // The household's sound settings, on the sound as it goes to the output (after Tempo).
        val chain = LoudnessChain(MediaReader.SAMPLE_RATE, 2)
        var loudness = fileLoudness(source, null)
        var samples = ShortArray(0)
        val held = HeldSound()
        try {
            while (running) {
                held.feed(sink)
                if (filmChanged) {
                    filmChanged = false
                    pulldown.reset()
                }
                pendingSpeed?.let { value ->
                    pendingSpeed = null
                    if (pendingSeekMs == null && settlingMs == null && Clock.nudge(tempo.speed, value)) {
                        // A nudge that keeps the picture even (Even frames): the sound goes on through it, the clock
                        // on from where it stands at the new pace — no seek, nothing shown twice or left out. The
                        // sound already queued at the old pace moves it by that much times the change: a millisecond.
                        val played = played()
                        val at = clock.at(played)
                        tempo.glide(value)
                        clock = Clock(at, played, value)
                    } else {
                        // The clock starts again from here at the new rate, the sound held back by the filter dropped.
                        val at = positionMs
                        tempo.speed = value
                        if (pendingSeekMs == null) pendingSeekMs = at
                    }
                }
                takeSeek()?.let { target ->
                    // The pictures from before go first, so none of them is taken by the clock at its new time.
                    pictures.clear()
                    shown = null
                    shownBefore = null
                    shownEarlier = null
                    shownOlder = emptyList()
                    tempo.reset()
                    source.seek(target)
                    soundSource?.seek(target)
                    pictureMs = Long.MIN_VALUE
                    soundMs = Long.MIN_VALUE
                    held.clear()
                    pulldown.reset()
                    if (selectedText?.startsWith("sidecar:") == false) cues.clear()
                    if (secondText?.startsWith("sidecar:") == false) secondCues.clear()
                    sink?.flush()
                    clock = Clock(target, 0, tempo.speed)
                    wallStartNs = System.nanoTime()
                    wallPausedMs = 0
                    ended = false
                }
                pendingText?.let { id ->
                    pendingText = null
                    source.selectText(id.takeIf { it.isNotEmpty() })
                    // A stream of the file itself: read again from here so its lines arrive; a file beside it
                    // brought all of its lines along when it was picked.
                    if (id.isNotEmpty()) {
                        cues.clear()
                        pendingSeekMs = positionMs
                    }
                }
                pendingSecond?.let { id ->
                    pendingSecond = null
                    source.selectSecondText(id.takeIf { it.isNotEmpty() })
                    if (id.isNotEmpty()) {
                        secondCues.clear()
                        pendingSeekMs = positionMs
                    }
                }
                pendingAudio?.let { id ->
                    pendingAudio = null
                    val at = positionMs
                    soundSource?.close()
                    soundSource = null
                    val file = id.removePrefix(SOUND_FILE).toIntOrNull()?.takeIf { id.startsWith(SOUND_FILE) }
                    if (file != null) {
                        source.selectAudio(-1)
                        soundSource = runCatching { readerOf(soundFiles[file]) }.getOrNull()
                    } else {
                        source.selectAudio(id.toInt())
                    }
                    hasSound = soundSource != null || file == null
                    selectedSound = id
                    loudness = fileLoudness(source, soundSource)
                    listeners.forEach { it.onTracksChanged(tracks) }
                    pendingSeekMs = at
                }
                if (!playing && pictures.size >= picturesAhead(pictureBytes)) {
                    Thread.sleep(5)
                    continue
                }
                val sound = soundSource
                val item = if (sound != null && soundMs <= pictureMs) {
                    // Only its sound: a cover picture in the file (an MP3's art) is no part of the video.
                    generateSequence { sound.read() }.firstOrNull { it is MediaReader.Sound }
                        ?.also { soundMs = (it as MediaReader.Sound).ptsMs }
                        ?: source.read().also { soundMs = Long.MAX_VALUE }
                } else {
                    source.read()
                }
                when (item) {
                    null -> {
                        settle()
                        if (!ended) {
                            ended = true
                            // With the sound set sooner than the picture, the last pictures are due after the
                            // sound's end: silence keeps its clock going until then.
                            val sooner = -soundDelayMs()
                            if (sooner > 0) held.add(ByteArray(sooner * MediaReader.SAMPLE_RATE / 1000 * 4))
                            waitForEnd()
                        }
                        Thread.sleep(10)
                    }
                    is MediaReader.Picture -> {
                        if (item.ptsMs > pictureMs && pictureMs != Long.MIN_VALUE) pictureGapMs = item.ptsMs - pictureMs
                        pictureMs = item.ptsMs
                        pictureBytes = item.rgba.size
                        for (decoded in if (film) pulldown.add(item) else listOf(item)) {
                            val picture = pictureFilter?.let { runCatching { it(decoded) }.getOrDefault(decoded) }
                                ?: decoded
                            while (running && pendingSeekMs == null) {
                                if (pictures.size < picturesAhead(picture.rgba.size)) {
                                    pictures.offerLast(picture)
                                    settle()
                                    break
                                }
                                held.feed(sink)
                                Thread.sleep(5)
                            }
                        }
                    }
                    is MediaReader.Sound -> {
                        // Surround placed around the head as it is read from here on, on headphones (#453).
                        source.placeSurround = tuning.headphones
                        // Spoken subtitles at the film's own time, before the speed (VoiceOver, #531).
                        tuning.voiceOver?.let { over ->
                            val count = item.pcm.size / 2
                            if (voiced.size < count) voiced = ShortArray(count)
                            val view = ByteBuffer.wrap(item.pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                            view.get(voiced, 0, count)
                            over.mix(voiced, 0, count / 2, 2, MediaReader.SAMPLE_RATE, item.ptsMs)
                            view.clear()
                            view.put(voiced, 0, count)
                        }
                        val pcm = tempo.process(item.pcm)
                        if (pcm.isNotEmpty()) {
                            val t = tuning
                            val eqBands = t.equalizerBandsDb
                            val equalized = t.equalizerPreampDb != 0f || eqBands.any { it != 0f }
                            // Crossfeed for stereo on headphones; surround the reader placed already is left.
                            val crossfeed = t.headphones && !item.binaural
                            if (t.loudnessDb != 0f || t.nightMode || t.normalizeLoudness || t.voiceBoostDb != 0f ||
                                equalized || crossfeed
                            ) {
                                val count = pcm.size / 2
                                if (samples.size < count) samples = ShortArray(count)
                                val view = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                                view.get(samples, 0, count)
                                chain.process(
                                    samples, 0, count / 2, t.loudnessDb, t.nightMode, t.normalizeLoudness, loudness,
                                    t.voiceBoostDb, t.equalizerPreampDb, eqBands, crossfeed,
                                )
                                view.clear()
                                view.put(samples, 0, count)
                            }
                            // The sound set later is due that much after the pictures read with it: held here as far as
                            // that, so the reader goes on to them though the output is full.
                            held.add(pcm)
                            settle()
                            val limit = soundDelayMs().coerceAtLeast(0).toLong() * MediaReader.SAMPLE_RATE / 1000 * 4
                            while (running && pendingSeekMs == null) {
                                held.feed(sink)
                                if (held.bytes <= limit) break
                                Thread.sleep(2)
                            }
                        }
                    }
                    is MediaReader.Cue -> if (item.second) secondCues += item else cues += item
                    is MediaReader.AssEvent -> (if (item.second) secondAss else ass)
                        ?.event(item.data.toByteArray(), item.startMs, item.durationMs)
                }
            }
        } catch (_: InterruptedException) {
        } finally {
            soundSource?.close()
            tempo.close()
        }
    }

    /** The seek asked for, if any, taken in: from now until [settle] the position is its target. */
    private fun takeSeek(): Long? = synchronized(lock) {
        pendingSeekMs?.also {
            settlingMs = it
            pendingSeekMs = null
        }
    }

    /** The first picture or sound from a seek's target has arrived (or the end): the clock runs from there. */
    private fun settle() {
        if (settlingMs == null) return
        wallStartNs = System.nanoTime()
        wallPausedMs = 0
        settlingMs = null
        moveTo(PlaybackState.READY, from = PlaybackState.BUFFERING, settled = true)
    }

    /** Which file and sound track play, and its ReplayGain, for even loudness. */
    private fun fileLoudness(source: MediaReader, soundFile: MediaReader?): FileLoudness =
        FileLoudness("$openedPath#$selectedSound", runCatching { (soundFile ?: source).replayGain?.gainDb }.getOrNull())

    /** The lip-sync delay (positive: the sound later), where there is sound to delay, within Android's range. */
    private fun soundDelayMs(): Int = if (hasSound) {
        tuning.audioDelayMs.coerceIn(-PlaybackMath.AUDIO_DELAY_LIMIT_MS, PlaybackMath.AUDIO_DELAY_LIMIT_MS)
    } else {
        0
    }

    /**
     * Sound decoded but not yet given to the output, in order: what [feed] cannot hand over without waiting. The reader
     * holds up to the sound's positive delay here, on top of what the output itself holds.
     */
    private class HeldSound {
        private val queue = ArrayDeque<ByteArray>()
        private var offset = 0

        /** How many bytes are held. */
        var bytes = 0L
            private set

        fun add(pcm: ByteArray) {
            if (pcm.isEmpty()) return
            queue.addLast(pcm)
            bytes += pcm.size
        }

        /** Hands [sink] as much as it takes now without waiting, whole frames only; without one, drops it all. */
        fun feed(sink: AudioSink?) {
            if (sink == null) return clear()
            while (queue.isNotEmpty()) {
                val first = queue.first()
                val room = sink.available() / FRAME_BYTES * FRAME_BYTES
                if (room <= 0) return
                val count = minOf(room, first.size - offset)
                sink.write(if (offset == 0 && count == first.size) first else first.copyOfRange(offset, offset + count))
                offset += count
                bytes -= count
                if (offset == first.size) {
                    queue.removeFirst()
                    offset = 0
                }
            }
        }

        fun clear() {
            queue.clear()
            offset = 0
            bytes = 0
        }

        private companion object {
            /** 16-bit stereo. */
            const val FRAME_BYTES = 4
        }
    }

    /**
     * How many pictures may wait to be shown: a few, and while the sound is set sooner than the picture as many more
     * as that delay covers — within [PICTURE_BYTES_AHEAD], so a large picture cannot fill the memory.
     */
    private fun picturesAhead(bytes: Int): Int {
        val sooner = (-soundDelayMs()).coerceAtLeast(0)
        if (sooner == 0) return PICTURES_AHEAD
        val more = (sooner + pictureGapMs - 1) / pictureGapMs
        val fit = PICTURE_BYTES_AHEAD / bytes.coerceAtLeast(1)
        return maxOf(PICTURES_AHEAD.toLong(), minOf(PICTURES_AHEAD + more, fit)).toInt()
    }

    // Once the file is read to its end, the end is heard when the last picture is due.
    private fun waitForEnd() {
        Thread {
            while (running && ended && pendingSeekMs == null) {
                if (pictures.isEmpty() && (durationMs == 0L || positionMs >= durationMs - 50)) {
                    if (playing) {
                        playing = false
                        listeners.forEach { it.onPlayingChanged(false) }
                        moveTo(PlaybackState.ENDED)
                        listeners.forEach { it.onEnded() }
                    }
                    return@Thread
                }
                Thread.sleep(20)
            }
        }.apply { isDaemon = true }.start()
    }

    /**
     * The picture due now by the clock (the latest one not later than it), or null before the first. Paused after a
     * seek, the first picture from there shows at once though the clock stands just short of it — a frame step's.
     * The audio delay moves the clock the pictures follow against the sound.
     */
    fun picture(): MediaReader.Picture? = moment()?.shown

    /**
     * The moment due now by the clock: the latest picture not later than it (paused after a seek, the first from
     * there), the one shown before it, the two after it decoded already, and how far the clock is between it and the
     * next; null before the first. [aheadMs]: how far ahead of the clock the moment is seen — half the screen's
     * refresh (RefreshPeriod), as Android's stage shows a picture due within half a refresh at that refresh, so a
     * picture is on the screen as near its time as the refreshes allow rather than up to a whole one late.
     * [refreshNs]: the screen's refresh, for the share of a frame's time one lasts (Moment.refreshShare).
     */
    @Synchronized
    fun moment(aheadMs: Long = 0, refreshNs: Long = 0): Moment? {
        val now = positionMs + soundDelayMs() + aheadMs
        while (true) {
            val next = pictures.peekFirst() ?: break
            if (next.ptsMs > now) break
            val taken = pictures.pollFirst() ?: break
            if (shown != null) {
                shownOlder = (listOfNotNull(shownEarlier) + shownOlder).take(Moment.OLDER)
                shownEarlier = shownBefore
                shownBefore = shown
            }
            shown = taken
        }
        if (shown == null && !playing && pendingSeekMs == null) shown = pictures.pollFirst()
        val current = shown ?: return null
        if (!framed && videoOutput != null) {
            framed = true
            listeners.forEach { it.onFirstFrame() }
        }
        val ahead = pictures.iterator()
        val next = if (ahead.hasNext()) ahead.next() else null
        val after = if (ahead.hasNext()) ahead.next() else null
        return Moment(
            current, shownBefore, next, after, Moment.phase(current, next, now), shownEarlier, shownOlder,
            Moment.refreshShare(current, next, refreshNs, speed),
        )
    }

    /**
     * Film (3:2 or 2:2 pulldown undone, see Film) on the pictures decoded from now on; those queued already stay as they
     * are.
     */
    @Volatile var film: Boolean = false
        set(value) {
            if (value == field) return
            field = value
            filmChanged = true
        }

    /**
     * Software decoding first, as Android's setting puts it: from the next video on, no graphics chip's decoder is
     * tried (HardwareDecoding) — for a video a chip's decoder plays with errors.
     */
    @Volatile var softwareDecoding: Boolean = false

    /** The graphics chip's decoder the picture is decoded on (HardwareDecoding), null for software. */
    val hardwareDecoder: HardwareDecoding.Device? get() = reader?.hardware

    /**
     * Whether the pictures decoded from now on carry their 4:2:0 planes (MediaReader.keepPlanes), for the stage's
     * chroma upscaling.
     */
    @Volatile var keepPlanes: Boolean = false
        set(value) {
            field = value
            reader?.keepPlanes = value
        }

    override fun play() {
        if (reader == null || playing) return
        if (ended && pictures.isEmpty()) seekTo(0)
        playing = true
        sink?.resume()
        wallStartNs = System.nanoTime() - wallPausedMs * 1_000_000
        listeners.forEach { it.onPlayingChanged(true) }
    }

    override fun pause() {
        if (!playing) return
        playing = false
        sink?.pause()
        wallPausedMs = (System.nanoTime() - wallStartNs) / 1_000_000
        listeners.forEach { it.onPlayingChanged(false) }
    }

    override fun seekTo(positionMs: Long) = seek(positionMs, skip = false)

    override fun skipTo(positionMs: Long) = seek(positionMs, skip = true)

    private fun seek(positionMs: Long, skip: Boolean) {
        if (reader == null) return
        val target = positionMs.coerceIn(0, durationMs.takeIf { it > 0 } ?: Long.MAX_VALUE)
        moveTo(PlaybackState.BUFFERING) { pendingSeekMs = target }
        listeners.forEach { if (skip) it.onSkipped(target) else it.onSeeked(target) }
    }

    /**
     * Where it plays: from the moment [seekTo] returns, its target until the first picture or sound from there arrives;
     * else the sound's clock (the wall's where the file has no sound) from where the reader started.
     */
    override val positionMs: Long
        get() {
            (pendingSeekMs ?: settlingMs)?.let { return it }
            return clock.at(played())
        }

    /** How much has played since the clock last started from 0: the sound's, or the wall's where there is none. */
    private fun played(): Long = if (hasSound) {
        sink?.playedMs() ?: 0
    } else if (playing) {
        (System.nanoTime() - wallStartNs) / 1_000_000
    } else {
        wallPausedMs
    }

    /** The pace the clock runs at now, for the tests. */
    internal val clockPace: Float get() = clock.speed

    /** The clock: [baseMs] when [playedFromMs] had played, on from there at [speed]. */
    private class Clock(val baseMs: Long, val playedFromMs: Long, val speed: Float) {
        fun at(played: Long): Long = baseMs + Math.round((played - playedFromMs) * speed.toDouble())

        companion object {
            /** Whether going [from] one speed [to] another is a nudge the clock carries on through (≤ 1 %). */
            fun nudge(from: Float, to: Float): Boolean = from > 0f && kotlin.math.abs(to / from - 1f) <= 0.01f
        }
    }

    override val durationMs: Long get() = reader?.durationMs ?: 0

    /** The shape of the picture's pixels (width over height), for drawing it in its true proportions. */
    val pixelAspect: Float get() = reader?.pixelAspect ?: 1f

    override val isPlaying: Boolean get() = playing

    override val frameRate: Float get() = reader?.frameRate ?: 0f

    override val videoFormat: VideoFormat?
        get() = reader?.takeIf { it.width > 0 && it.height > 0 }?.let {
            VideoFormat(
                it.width,
                it.height,
                it.pixelAspect,
                it.frameRate,
                when (it.hdr) {
                    com.hawkynt.mediadroyd.player.ToneMap.Transfer.PQ -> VideoFormat.Transfer.PQ
                    com.hawkynt.mediadroyd.player.ToneMap.Transfer.HLG -> VideoFormat.Transfer.HLG
                    null -> VideoFormat.Transfer.SDR
                },
                it.bitDepth,
            )
        }

    override val report: PlaybackReport?
        get() {
            val reader = reader ?: return null
            val request = openedRequest ?: return null
            val facts = reader.facts
            val subtitleFiles = request.subtitles.size
            val sound = selectedSound
            val text = selectedText
            return PlaybackReport(
                tags = facts.tags,
                // The files beside it are FFmpeg's too, named by their extension as most of its demuxers are.
                inputs = listOf(PlaybackReport.Input(request.path, facts.demuxer?.let { "ffmpeg:$it" })) +
                    request.subtitles.map { PlaybackReport.Input(it.path, sidecarDemuxer(it.path)) } +
                    request.audio.map { PlaybackReport.Input(it, sidecarDemuxer(it)) },
                video = reader.takeIf { it.width > 0 && it.height > 0 }?.let {
                    PlaybackReport.Video(
                        codecs = facts.videoCodec,
                        width = it.width,
                        height = it.height,
                        pixelAspect = it.pixelAspect,
                        frameRate = it.frameRate,
                        bitDepth = it.bitDepth,
                        colorSpace = facts.colorSpace,
                        transfer = when (it.hdr) {
                            com.hawkynt.mediadroyd.player.ToneMap.Transfer.PQ -> "PQ (HDR10)"
                            com.hawkynt.mediadroyd.player.ToneMap.Transfer.HLG -> "HLG"
                            null -> "SDR"
                        },
                        range = facts.range,
                        decodedFormat = facts.pixelFormat,
                    )
                },
                audio = sound?.let { id ->
                    val file = id.removePrefix(SOUND_FILE).takeIf { id.startsWith(SOUND_FILE) }?.toIntOrNull()
                    PlaybackReport.Audio(
                        input = file?.let { 1 + subtitleFiles + it } ?: 0,
                        sampleRate = if (file == null) facts.sampleRate else 0,
                        channels = if (file == null) facts.channels else 0,
                        sinkEncoding = "16-bit PCM",
                        sinkSampleRate = MediaReader.SAMPLE_RATE,
                        sinkChannels = 2,
                        decodedFormat = if (file == null) facts.sampleFormat else null,
                        pcmFormat = "16-bit PCM",
                    )
                },
                subtitles = text?.let { id ->
                    val track = tracks.firstOrNull { it.kind == Track.Kind.TEXT && it.id == id }
                    PlaybackReport.Subtitles(
                        input = track?.source ?: 0,
                        mimeType = track?.format?.mimeType,
                        language = track?.language,
                        libass = ass != null,
                    )
                },
                player = "MediaDroyd's FFmpeg player (FFmpeg ${avutil.av_version_info().string})",
            )
        }

    /** How fast it plays, the sound at its own pitch (Tempo); taken in by the reader at its next turn. */
    override var speed: Float = 1f
        set(value) {
            if (value == field || value <= 0f) return
            field = value
            pendingSpeed = value
        }

    override var volume: Float = 1f
        set(value) {
            field = value
            sink?.volume = value
        }

    override val tracks: List<Track>
        get() {
            val own = reader?.tracks.orEmpty()
            val files = soundFiles.mapIndexed { i, path ->
                Track("$SOUND_FILE$i", Track.Kind.AUDIO, null, java.io.File(path).name, source = i + 1)
            }
            // What is picked, read once: the reader thread may switch it meanwhile, and the list is one moment's.
            val sound = selectedSound
            val text = selectedText
            val second = secondText
            return (own + files + sidecars.map { it.track }).map {
                when (it.kind) {
                    Track.Kind.TEXT -> it.copy(selected = it.id == text, second = it.id == second)
                    Track.Kind.AUDIO -> it.copy(selected = it.id == sound)
                    Track.Kind.VIDEO -> it
                }
            }
        }

    override fun select(kind: Track.Kind, id: String?) {
        when (kind) {
            Track.Kind.AUDIO -> if (id != null && id != selectedSound) pendingAudio = id
            Track.Kind.TEXT -> {
                // The one shown second, picked first, is first only.
                if (id != null && id == secondText) secondSubtitle = null
                selectedText = id
                ass?.close()
                ass = null
                val sidecar = sidecars.firstOrNull { it.track.id == id }
                if (sidecar != null) {
                    pendingText = ""
                    cues.clear()
                    cues.addAll(sidecar.cues)
                    ass = sidecar.assHeader?.let { header -> sidecarAss(sidecar, header, top = false) }
                } else {
                    cues.clear()
                    pendingText = id.orEmpty()
                    ass = id?.toIntOrNull()?.let { reader?.assHeader(it) }?.let { assTrack(it) }
                    ass?.let { track -> prefetch(track, id!!.toInt()) }
                }
                listeners.forEach { it.onTracksChanged(tracks) }
            }
            Track.Kind.VIDEO -> Unit
        }
    }

    override var secondSubtitle: String?
        get() = secondText
        set(value) {
            val id = value?.takeIf { it != selectedText && tracks.any { t -> t.kind == Track.Kind.TEXT && t.id == it } }
            secondText = id
            secondAss?.close()
            secondAss = null
            secondCues.clear()
            val sidecar = sidecars.firstOrNull { it.track.id == id }
            if (sidecar != null) {
                pendingSecond = ""
                secondCues.addAll(sidecar.cues.map { it.copy(second = true) })
                secondAss = sidecar.assHeader?.let { header -> sidecarAss(sidecar, header, top = true) }
            } else {
                pendingSecond = id.orEmpty()
                secondAss = id?.toIntOrNull()?.let { reader?.assHeader(it) }?.let { assTrack(it, top = true) }
                secondAss?.let { track -> prefetch(track, id!!.toInt()) }
            }
            listeners.forEach { it.onTracksChanged(tracks) }
        }

    /**
     * A libass track with [header] and the file's fonts, the system's own behind them — its lines at the top where it
     * is the one shown second ([top]); null without libass.
     */
    private fun assTrack(header: ByteArray, top: Boolean = false): AssTrack? {
        if (!libass) return null
        val track = AssTrack()
        if (!track.open) return null
        fonts.forEach { (name, data) -> track.addFont(name, data) }
        track.defaultFont(path = defaultFont.orEmpty(), system = true)
        if (top) track.linePosition(TOP)
        track.header(header)
        return track
    }

    /** A libass track of an ASS file beside the video, its every event fed. */
    private fun sidecarAss(sidecar: Sidecar, header: ByteArray, top: Boolean): AssTrack? =
        assTrack(header, top)?.apply {
            sidecar.assEvents.forEach { event(it.data.toByteArray(), it.startMs, it.durationMs) }
        }

    /**
     * A local file's ASS stream [index] read through once on a thread of its own, every event into [track]: a seek
     * lands after events that began before it (and a stream picked midway would miss them), which libass then has
     * anyway. A network source's file is not read twice over; there the events come as it plays.
     */
    private fun prefetch(track: AssTrack, index: Int) {
        val path = openedRequest?.prepared ?: openedPath ?: return
        if (files(path) != null) return
        Thread({
            runCatching {
                MediaReader(path, decoders = emptyList()).use { r ->
                    r.forEachAssEvent(index, { ass !== track && secondAss !== track }) {
                        track.event(it.data.toByteArray(), it.startMs, it.durationMs)
                    }
                }
            }
        }, "mediadroyd-subtitles").apply {
            isDaemon = true
            start()
        }
    }

    /** Whether subtitles are drawn by libass ([subtitlePicture], [secondSubtitlePicture]) rather than shown as text. */
    val drawsSubtitles: Boolean get() = (ass != null || secondAss != null) && subtitlesOn

    /**
     * The picked ASS subtitles due with the picture (less the subtitle delay) drawn for a picture of [width] ×
     * [height] — the size it is shown at, for sharp text — that shows [crop] of the video's pixels (null for all of
     * them): laid out on the whole video, signs keep their place and lines stay inside what shows of the picture
     * ([AssFrame]). The picture fills the [width] × [height], or the [place] in it (x, y, width, height: a keystone
     * draws the whole screen); [visible] (left, top, right, bottom) is the part on the screen, all of it where null.
     * Its box is in the [width] × [height]'s pixels. Null where nothing changed since the last call,
     * [AssPicture.EMPTY] once they are switched off.
     */
    fun subtitlePicture(
        width: Int,
        height: Int,
        crop: PictureCrop? = null,
        place: IntArray? = null,
        visible: IntArray? = null,
    ): AssPicture? {
        val track = ass
        if (track == null || !subtitlesOn) {
            if (!assShown) return null
            assShown = false
            return AssPicture.EMPTY
        }
        assShown = true
        return draw(track, width, height, crop, place, visible)
    }

    /** The ASS subtitles shown second, at the top, as [subtitlePicture] draws the first. */
    fun secondSubtitlePicture(
        width: Int,
        height: Int,
        crop: PictureCrop? = null,
        place: IntArray? = null,
        visible: IntArray? = null,
    ): AssPicture? {
        val track = secondAss
        if (track == null || !subtitlesOn) {
            if (!secondAssShown) return null
            secondAssShown = false
            return AssPicture.EMPTY
        }
        secondAssShown = true
        return draw(track, width, height, crop, place, visible)
    }

    private fun draw(
        track: AssTrack,
        width: Int,
        height: Int,
        crop: PictureCrop?,
        place: IntArray?,
        visible: IntArray?,
    ): AssPicture? {
        val opened = reader
        val atMs = positionMs + soundDelayMs() - subtitleDelayMs()
        val videoWidth = opened?.width ?: 0
        val videoHeight = opened?.height ?: 0
        val shown = visible ?: intArrayOf(0, 0, width, height)
        val at = place ?: intArrayOf(0, 0, width, height)
        val frame = AssFrame.shown(
            width, height, shown[0], shown[1], shown[2], shown[3], crop, videoWidth, videoHeight,
            at[0], at[1], at[2], at[3],
        ) ?: return AssPicture.EMPTY
        val drawn = track.render(atMs, frame, videoWidth, videoHeight) ?: return null
        if (drawn.isEmpty) return drawn
        return AssPicture(drawn.x + frame.x, drawn.y + frame.y, drawn.width, drawn.height, drawn.pixels)
    }

    /**
     * The subtitle line due with the picture, while subtitles are on and a subtitle track is picked; else null. The
     * subtitle delay asks for the line of a moment that much earlier, as on Android (DelayedTextRenderer): positive
     * shows the lines later, negative sooner.
     */
    fun subtitle(): String? {
        if (!subtitlesOn || selectedText == null || ass != null) return null
        return due(cues)
    }

    /** The line of the track shown second due with the picture, as [subtitle]; null where it is drawn or none. */
    fun secondSubtitleLine(): String? {
        if (!subtitlesOn || secondText == null || secondAss != null) return null
        return due(secondCues)
    }

    private fun due(lines: List<MediaReader.Cue>): String? {
        val now = positionMs + soundDelayMs() - subtitleDelayMs()
        // The latest begun: a teletext page shows until the next replaces it (MediaReader.UNTIL_REPLACED), and a
        // cleared page is an empty one.
        return lines.filter { now >= it.startMs && now < it.endMs }.maxByOrNull { it.startMs }?.text
            ?.takeIf { it.isNotEmpty() }
    }

    /** The subtitle delay (positive: the lines later), within the range the player offers. */
    private fun subtitleDelayMs(): Int =
        tuning.subtitleDelayMs.coerceIn(-SubtitleLook.DELAY_LIMIT_MS, SubtitleLook.DELAY_LIMIT_MS)

    override var subtitlesOn: Boolean = true

    override fun addListener(listener: PlaybackEngine.Listener) {
        listeners += listener
    }

    override fun removeListener(listener: PlaybackEngine.Listener) {
        listeners -= listener
    }

    private fun stop() {
        running = false
        thread?.interrupt()
        thread?.join(1_000)
        thread = null
        sink?.close()
        sink = null
        reader?.let { r -> openedPath?.let { SharedReads.remove(it, r) } }
        reader?.close()
        reader = null
        ass?.close()
        ass = null
        secondAss?.close()
        secondAss = null
        playing = false
        pictures.clear()
        shown = null
        shownBefore = null
        shownEarlier = null
        shownOlder = emptyList()
        moveTo(PlaybackState.IDLE)
    }

    override fun close() = stop()

    /** A subtitle file beside the video, read whole: its lines, and for ASS its header and events for libass. */
    private class Sidecar(
        val track: Track,
        val cues: List<MediaReader.Cue>,
        val assHeader: ByteArray?,
        val assEvents: List<MediaReader.AssEvent>,
    )

    /** Whether libass is there: the native library built for this system, loaded, carrying it. */
    private val libass: Boolean by lazy { NativeNetworks.loaded && LibAss.available }

    private companion object {
        /** libass's line position for the track shown second: its lines at the top. */
        const val TOP = 100.0

        /**
         * The font for what neither the file's fonts nor the system's provider draw (a Linux built without Fontconfig):
         * the first of the usual sans faces this machine has.
         */
        val defaultFont: String? by lazy {
            listOf(
                "C:\\Windows\\Fonts\\arial.ttf",
                "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf",
                "/usr/share/fonts/TTF/DejaVuSans.ttf",
                "/usr/share/fonts/dejavu-sans-fonts/DejaVuSans.ttf",
                "/usr/share/fonts/noto/NotoSans-Regular.ttf",
                "/usr/share/fonts/truetype/noto/NotoSans-Regular.ttf",
                "/usr/share/fonts/liberation/LiberationSans-Regular.ttf",
                "/usr/share/fonts/truetype/liberation/LiberationSans-Regular.ttf",
            ).firstOrNull { java.io.File(it).isFile }
        }

        /** Pictures decoded ahead of the clock: a fifth of a second at 25 fps. */
        const val PICTURES_AHEAD = 6

        /** How much memory the pictures held back for a sound set sooner may take. */
        const val PICTURE_BYTES_AHEAD = 512L * 1024 * 1024

        /** The id prefix of a sound file beside the video: `sound:0` the first of [MediaRequest.audio]. */
        const val SOUND_FILE = "sound:"
    }
}

/** The demuxer a file beside the video is read by, as the report names it: FFmpeg's, by the file's extension. */
private fun sidecarDemuxer(path: String): String? =
    path.substringAfterLast('/').substringAfterLast('.', "").lowercase().ifEmpty { null }?.let { "ffmpeg:$it" }

/**
 * The file's first sound in [language] (Settings → audio language, ISO 639-1 or -2, empty for the file's own
 * default), the codes compared as languages (`de` is `deu` and `ger`); null where it has none.
 */
internal fun preferredSound(tracks: List<Track>, language: String): Track? {
    if (language.isBlank()) return null
    val wanted = com.hawkynt.mediadroyd.library.Languages.twoLetter(language) ?: language.trim().lowercase()
    return tracks.firstOrNull { track ->
        track.kind == Track.Kind.AUDIO && track.language?.let {
            (com.hawkynt.mediadroyd.library.Languages.twoLetter(it) ?: it.trim().lowercase()) == wanted
        } == true
    }
}
