package com.hawkynt.mediadroyd.player

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.Display
import androidx.media3.common.Player
import com.hawkynt.mediadroyd.cast.CastLink
import com.hawkynt.mediadroyd.cast.CastLivePosition
import com.hawkynt.mediadroyd.cast.CastLiveStream
import com.hawkynt.mediadroyd.cast.CastMedia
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

    private class Output(val stream: CastLiveStream, val startsAfterUs: Long) {
        val position = CastLivePosition()
        var bufferedUs = 0L
        var loads = 0
        var failedSession: Long? = null
        var started = false
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "cast-rendered").apply { isDaemon = true } }
        .apply { executeExistingDelayedTasksAfterShutdownPolicy = false }
    @Volatile private var session: CastSession? = null
    private var server: CastServer? = null
    private val retired = mutableSetOf<String>()
    @Volatile private var output: Output? = null
    @Volatile private var discardBeforeUs = 0L

    @Volatile private var closed = false
    @Volatile private var playing = player.exo.playWhenReady
    @Volatile private var name = player.openedPath?.let(title)
    private var opened = player.openedPath

    private val encoder = CastPictureEncoder.create(context, target, ::segment) { problem ->
        android.util.Log.w("MediaDroydCast", "Could not encode the cast", problem)
        fail("cast:encode")
    }

    val display: Display get() = encoder.display

    private val controls = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            playing = playWhenReady
            if (playWhenReady) {
                receiverPosition()?.let(player::seekTo)
                restartStream()
            } else {
                worker.execute { pauseReceiver() }
            }
        }
    }

    private val listener = object : PlaybackEngine.Listener {
        override fun onStateChanged(state: PlaybackState) {
            if (opened != player.openedPath) {
                opened = player.openedPath
                name = opened?.let(title)
                onSeeked(player.positionMs)
            }
        }

        override fun onSeeked(positionMs: Long) = restartStream()

        // The video's own jump — an intro or credits skipped, a part repeated — goes on in the same stream: the TV,
        // seconds behind the phone, shows everything before it and jumps as it gets there, with no cut and no new
        // buffering. Only the viewer's own seek starts the stream again, to show the new place soon. A segment begins
        // at the jump, so each keeps a single film time (receiverPosition).
        override fun onSkipped(positionMs: Long) = encoder.keyFrame()
    }

    init {
        player.castMuted = true
        player.castAudio = encoder::audio
        player.exo.addListener(controls)
        player.addListener(listener)
        worker.execute {
            runCatching {
                val link = CastSession(CastLink.open(target.host, target.port)).also { session = it }
                link.connect()
                if (closed) return@runCatching
                val serving = CastServer(link.localAddress).also { server = it }
                openOutput(serving, discardBeforeUs)
                link.onStatus = {
                    if (!closed) runCatching {
                        worker.execute { output?.let { active -> receiverStatus(active, link, it) } }
                    }
                }
                worker.scheduleWithFixedDelay({
                    if (!closed) runCatching { link.refreshStatus() }
                }, 1, 1, TimeUnit.SECONDS)
            }.onFailure { fail("cast:unreachable") }
        }
    }

    private fun restartStream() {
        val at = System.nanoTime() / 1000L
        discardBeforeUs = at
        encoder.cut(at)
        worker.execute {
            val serving = server ?: return@execute
            if (closed || at != discardBeforeUs || output?.startsAfterUs == at) return@execute
            pauseReceiver()
            output?.stream?.let { previous ->
                // Keep the receiver's current fragment fetches valid while the replacement is buffered.
                retired += previous.url
                worker.schedule({
                    retired -= previous.url
                    previous.close()
                }, 40, TimeUnit.SECONDS)
            }
            openOutput(serving, at)
        }
    }

    private fun openOutput(serving: CastServer, startsAfterUs: Long) {
        val next = Output(CastLiveStream(serving, playlistSize = 16, targetSeconds = 2), startsAfterUs)
        output = next
        worker.schedule({
            if (!closed && playing && output === next && next.loads == 0) fail("cast:encode")
        }, 20, TimeUnit.SECONDS)
    }

    private fun pauseReceiver() {
        val link = session ?: return
        if (owns(link.status.contentId)) runCatching { link.pause() }
    }

    private fun owns(url: String?): Boolean = url != null && (url == output?.stream?.url || url in retired)

    private fun receiverStatus(active: Output, link: CastSession, status: CastSession.Status) {
        if (closed) return
        if (status.state == CastSession.State.CLOSED) {
            fail("cast:closed")
            return
        }
        if (status.contentId != active.stream.url) return
        if (status.state == CastSession.State.PLAYING && status.rate > 0) active.started = true
        if (status.idleReason != CastSession.LOAD_FAILED && status.idleReason != "ERROR") return
        val failed = status.mediaSessionId
        if (failed != null && active.failedSession == failed) return
        if (!active.started && active.loads == 1) {
            active.failedSession = failed
            worker.schedule({
                if (!closed && output === active && !active.started && active.loads == 1) load(active, link)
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
            if (!closed && playing && output === active && !active.started && active.loads == attempt && link.status.let {
                    it.contentId != active.stream.url ||
                        (it.state != CastSession.State.PLAYING && it.state != CastSession.State.PAUSED)
                }
            ) {
                fail("cast:timeout")
            }
        }, 25, TimeUnit.SECONDS)
    }

    private fun segment(segment: CastPictureEncoder.Segment) {
        if (closed) return
        main.post {
            if (closed || !playing || segment.startUs < discardBeforeUs) return@post
            val speed = player.speed
            val elapsedMs = (System.nanoTime() / 1000L - segment.startUs) / 1000L
            val movieMs = player.positionMs - (elapsedMs * speed).toLong()
            worker.execute { publish(segment, movieMs, speed) }
        }
    }

    private fun publish(segment: CastPictureEncoder.Segment, movieMs: Long, speed: Float) {
        if (closed || !playing || segment.startUs < discardBeforeUs) return
        val active = output ?: return
        if (active.startsAfterUs != discardBeforeUs) return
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

    private fun fail(code: String) = main.post { if (!closed) onFailure(code) }

    /** The movie time at the receiver's playhead, if this output has reached it. */
    fun receiverPosition(): Long? {
        val active = output ?: return null
        val link = session ?: return null
        if (active.startsAfterUs != discardBeforeUs || link.status.contentId != active.stream.url) return null
        return active.position.at(link.positionMs)
    }

    override fun close() {
        if (closed) return
        closed = true
        player.exo.removeListener(controls)
        player.removeListener(listener)
        player.castAudio = null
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
        const val START_BUFFER_US = 10_000_000L
        const val HLS = "application/vnd.apple.mpegurl"
    }
}
