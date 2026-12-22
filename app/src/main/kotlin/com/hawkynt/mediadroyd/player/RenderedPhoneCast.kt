package com.hawkynt.mediadroyd.player

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.Display
import androidx.media3.common.Player
import com.hawkynt.mediadroyd.cast.CastCatchUp
import com.hawkynt.mediadroyd.cast.CastLink
import com.hawkynt.mediadroyd.cast.CastLipSync
import com.hawkynt.mediadroyd.cast.CastLivePosition
import com.hawkynt.mediadroyd.cast.CastLiveStream
import com.hawkynt.mediadroyd.cast.CastMedia
import com.hawkynt.mediadroyd.cast.CastPauses
import com.hawkynt.mediadroyd.cast.CastServer
import com.hawkynt.mediadroyd.cast.CastSession
import com.hawkynt.mediadroyd.engine.PlaybackEngine
import com.hawkynt.mediadroyd.engine.PlaybackState
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Makes the player's presentation the Chromecast's video source while the player keeps the media clock. */
internal class RenderedPhoneCast(
    context: Context,
    private val target: CastDevices.Device,
    private val player: AndroidPlaybackEngine,
    private val title: (String) -> String?,
    private val onFailure: (String) -> Unit,
) : AutoCloseable {

    private class Output(val stream: CastLiveStream) {
        val position = CastLivePosition()
        var bufferedUs = 0L
        var loads = 0
        var failedSession: Long? = null
        var started = false
        var lastState: CastSession.State? = null
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "cast-rendered").apply { isDaemon = true } }
        .apply { executeExistingDelayedTasksAfterShutdownPolicy = false }
    @Volatile private var session: CastSession? = null
    private var server: CastServer? = null
    @Volatile private var output: Output? = null
    private val pauses = CastPauses()
    // The cushion is the Chromecast's network's, not the film's: remembered across episodes, films and casts.
    private val remembered = context.getSharedPreferences("cast", Context.MODE_PRIVATE)
    private val cushionKey = "cushion:${target.id}"
    private val catchingUp = CastCatchUp(remembered.getLong(cushionKey, 0L))

    @Volatile private var closed = false
    @Volatile private var playing = player.exo.playWhenReady
    @Volatile private var name = player.openedPath?.let(title)
    private var opened = player.openedPath

    /** Matches each picture to its own sound (CastLipSync); the household's sound delay still holds. */
    val lipSync = CastLipSync(soundDelayUs = { player.tuning.audioDelayMs * 1000L })

    private val encoder = CastPictureEncoder.create(context, target, lipSync, ::segment) { problem ->
        android.util.Log.w("MediaDroydCast", "Could not encode the cast", problem)
        fail("cast:encode")
    }

    val display: Display get() = encoder.display

    // One stream for the whole cast: the TV never loads again nor buffers again. A pause pauses the TV at once, at
    // the picture it shows, seconds behind the phone; what the encoder makes while paused is left out, so on play the
    // TV goes on from its buffer and the phone from where it stood, which is exactly where the stream ends.
    private val controls = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            val now = System.nanoTime() / 1000L
            playing = playWhenReady
            if (playWhenReady) pauses.resume(now) else pauses.pause(now)
            encoder.keyFrame()
            worker.execute {
                val link = session ?: return@execute
                if (owns(link.status.contentId)) runCatching { if (playWhenReady) link.play() else link.pause() }
            }
        }
    }

    // Every jump of the film — the viewer's seek, an intro or credits skipped, a part repeated, the next episode —
    // goes on in the same stream: the TV, seconds behind the phone, shows everything before it and jumps as it gets
    // there, with no cut and no new buffering. A segment begins at the jump, so each keeps a single film time
    // (receiverPosition).
    private val listener = object : PlaybackEngine.Listener {
        override fun onStateChanged(state: PlaybackState) {
            if (opened != player.openedPath) {
                opened = player.openedPath
                name = opened?.let(title)
                encoder.keyFrame()
            }
        }

        override fun onSeeked(positionMs: Long) = encoder.keyFrame()
    }

    init {
        if (!playing) pauses.pause(System.nanoTime() / 1000L)
        player.castMuted = true
        player.castAudio = encoder::audio
        player.onFrameMoment = { ptsUs, releaseNs -> lipSync.released(releaseNs, ptsUs) }
        player.onSoundHeard = lipSync::heard
        player.exo.addListener(controls)
        player.addListener(listener)
        worker.execute {
            runCatching {
                val link = CastSession(CastLink.open(target.host, target.port)).also { session = it }
                link.connect()
                if (closed) return@runCatching
                val serving = CastServer(link.localAddress).also { server = it }
                openOutput(serving)
                link.onStatus = {
                    if (!closed) runCatching {
                        worker.execute { output?.let { active -> receiverStatus(active, link, it) } }
                    }
                }
                worker.scheduleWithFixedDelay({
                    if (!closed) runCatching { link.refreshStatus() }
                    if (!closed) runCatching { catchUp(link) }
                }, REFRESH_MS, REFRESH_MS, TimeUnit.MILLISECONDS)
            }.onFailure { fail("cast:unreachable") }
        }
    }

    private fun openOutput(serving: CastServer) {
        val next = Output(CastLiveStream(serving, targetSeconds = 2))
        output = next
        worker.schedule({
            if (!closed && playing && next.loads == 0) fail("cast:encode")
        }, 20, TimeUnit.SECONDS)
    }

    private fun owns(url: String?): Boolean = url != null && url == output?.stream?.url

    private fun receiverStatus(active: Output, link: CastSession, status: CastSession.Status) {
        if (closed) return
        if (status.state == CastSession.State.CLOSED) {
            fail("cast:closed")
            return
        }
        if (status.contentId != active.stream.url) return
        if (status.state == CastSession.State.PLAYING && status.rate > 0) active.started = true
        // Out of stream while it played (not on play after a pause): kept further behind from now on.
        if (status.state == CastSession.State.BUFFERING && active.lastState == CastSession.State.PLAYING && playing) {
            catchingUp.stalled()
            remembered.edit().putLong(cushionKey, catchingUp.cushionMs).apply()
            android.util.Log.i("MediaDroydCast", "The TV ran out of stream; now kept ${catchingUp.cushionMs} ms behind")
        }
        active.lastState = status.state
        if (status.idleReason != CastSession.LOAD_FAILED && status.idleReason != "ERROR") return
        val failed = status.mediaSessionId
        if (failed != null && active.failedSession == failed) return
        if (!active.started && active.loads == 1) {
            active.failedSession = failed
            worker.schedule({
                if (!closed && !active.started && active.loads == 1) load(active, link)
            }, 1, TimeUnit.SECONDS)
        } else {
            fail("cast:load")
        }
    }

    private fun load(active: Output, link: CastSession) {
        val attempt = ++active.loads
        val startMs = (active.bufferedUs - START_BUFFER_US).coerceAtLeast(0) / 1000
        runCatching {
            link.load(CastMedia(active.stream.url, HLS, title = name, live = true), startMs, 1f, null, playing)
        }.onFailure { fail("cast:load") }
        worker.schedule({
            if (!closed && playing && !active.started && active.loads == attempt && link.status.let {
                    it.contentId != active.stream.url ||
                        (it.state != CastSession.State.PLAYING && it.state != CastSession.State.PAUSED)
                }
            ) {
                fail("cast:timeout")
            }
        }, 25, TimeUnit.SECONDS)
    }

    private fun segment(segment: CastPictureEncoder.Segment) {
        // Begun while paused, it holds only the still picture: left out, the stream has no pause in it.
        if (closed || !pauses.playingAt(segment.startUs)) return
        main.post {
            if (closed) return@post
            val speed = player.speed
            val playedMs = pauses.playedUs(segment.startUs, System.nanoTime() / 1000L) / 1000L
            val movieMs = player.positionMs - (playedMs * speed).toLong()
            worker.execute { publish(segment, movieMs, speed) }
        }
    }

    private fun publish(segment: CastPictureEncoder.Segment, movieMs: Long, speed: Float) {
        if (closed) return
        val active = output ?: return
        runCatching {
            val endUs = segment.picture.first().timeUs + segment.durationUs
            val bytes = segment.muxer.segment(segment.picture, segment.sound, endUs, active.bufferedUs)
            active.stream.publish(bytes, segment.durationUs, segment.muxer.initialization)
            active.position.mark(active.bufferedUs / 1000L, movieMs, speed)
            active.bufferedUs += segment.durationUs
            val link = checkNotNull(session)
            if (active.loads == 0 && active.bufferedUs >= START_BUFFER_US) {
                load(active, link)
            }
        }.onFailure {
            android.util.Log.w("MediaDroydCast", "Could not publish the cast", it)
            fail("cast:encode")
        }
    }

    private fun catchUp(link: CastSession) {
        val active = output ?: return
        val status = link.status
        if (status.contentId != active.stream.url || status.state != CastSession.State.PLAYING) return
        val before = catchingUp.cushionMs
        catchingUp.played(REFRESH_MS)
        if (catchingUp.cushionMs != before) remembered.edit().putLong(cushionKey, catchingUp.cushionMs).apply()
        catchingUp.rate(active.bufferedUs / 1000 - link.positionMs, status.rate)?.let(link::speed)
    }

    private fun fail(code: String) = main.post { if (!closed) onFailure(code) }

    /** The movie time at the receiver's playhead, if this output has reached it. */
    fun receiverPosition(): Long? {
        val active = output ?: return null
        val link = session ?: return null
        if (link.status.contentId != active.stream.url) return null
        return active.position.at(link.positionMs)
    }

    override fun close() {
        if (closed) return
        closed = true
        player.exo.removeListener(controls)
        player.removeListener(listener)
        player.castAudio = null
        player.onFrameMoment = null
        player.onSoundHeard = null
        encoder.close()
        worker.execute {
            try {
                session?.let { link ->
                    if (owns(link.status.contentId)) {
                        runCatching {
                            link.stopMedia()
                            link.awaitStatus(2_000) {
                                it.state == CastSession.State.IDLE || it.state == CastSession.State.CLOSED
                            }
                        }
                    }
                    link.close()
                }
            } finally {
                output?.stream?.close()
                server?.close()
                main.post { if (player.castAudio == null) player.castMuted = false }
                worker.shutdown()
            }
        }
    }

    private companion object {
        // The receiver starts once it holds several seconds itself; a longer head start only adds to the delay.
        const val START_BUFFER_US = 3_000_000L
        const val HLS = "application/vnd.apple.mpegurl"
        const val REFRESH_MS = 1_000L
    }
}
