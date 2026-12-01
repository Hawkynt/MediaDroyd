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

    private class Output(val stream: CastLiveStream) {
        val position = CastLivePosition()
        @Volatile var firstUs = -1L
        var segments = 0
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "cast-rendered").apply { isDaemon = true } }
        .apply { executeExistingDelayedTasksAfterShutdownPolicy = false }
    @Volatile private var session: CastSession? = null
    private var server: CastServer? = null
    private val loaded = mutableSetOf<String>()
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
                val resumeAt = receiverPosition()
                if (resumeAt != null) player.seekTo(resumeAt) else restartStream()
            } else {
                worker.execute {
                    if (output?.stream?.url == session?.status?.contentId) runCatching { session?.pause() }
                }
            }
        }
    }

    private val listener = object : PlaybackEngine.Listener {
        override fun onStateChanged(state: PlaybackState) {
            if (opened != player.openedPath) {
                opened = player.openedPath
                name = opened?.let(title)
                restartStream()
            }
        }

        override fun onSeeked(positionMs: Long) = restartStream()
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
                startOutput(serving)
                link.onStatus = {
                    when (it.idleReason) {
                        CastSession.LOAD_FAILED, "ERROR" -> {
                            if (it.contentId == output?.stream?.url) fail("cast:load")
                        }
                        else -> if (it.state == CastSession.State.CLOSED) fail("cast:closed")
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
            if (closed || at != discardBeforeUs) return@execute
            val previous = output
            startOutput(serving)
            if (previous != null) {
                // The receiver may still be fetching the previous stream while the next one is primed.
                worker.schedule({
                    loaded.remove(previous.stream.url)
                    previous.stream.close()
                }, 20, TimeUnit.SECONDS)
            }
        }
    }

    private fun startOutput(serving: CastServer) {
        val next = Output(CastLiveStream(serving))
        output = next
        worker.schedule({
            if (!closed && playing && output === next && next.segments < START_SEGMENTS) fail("cast:encode")
        }, 15, TimeUnit.SECONDS)
    }

    private fun segment(bytes: ByteArray, durationUs: Long, startUs: Long) {
        if (closed) return
        main.post {
            if (closed || !playing || startUs < discardBeforeUs) return@post
            val speed = player.speed
            val elapsedMs = (System.nanoTime() / 1000L - startUs) / 1000L
            val movieMs = player.positionMs - (elapsedMs * speed).toLong()
            worker.execute { publish(bytes, durationUs, startUs, movieMs, speed) }
        }
    }

    private fun publish(bytes: ByteArray, durationUs: Long, startUs: Long, movieMs: Long, speed: Float) {
        if (closed || !playing || startUs < discardBeforeUs) return
        val active = output ?: return
        runCatching {
            active.stream.publish(bytes, durationUs)
            if (active.firstUs < 0) active.firstUs = startUs
            active.position.mark((startUs - active.firstUs) / 1000L, movieMs, speed)
            if (++active.segments == START_SEGMENTS) {
                val link = checkNotNull(session)
                loaded += active.stream.url
                link.load(CastMedia(active.stream.url, HLS, title = name, live = true), 0, 1f, null, playing)
                worker.schedule({
                    if (!closed && output === active && link.status.let {
                            it.contentId != active.stream.url ||
                                it.state !in listOf(CastSession.State.PLAYING, CastSession.State.PAUSED)
                        }) fail("cast:timeout")
                }, 15, TimeUnit.SECONDS)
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
        if (active.firstUs < discardBeforeUs || link.status.contentId != active.stream.url) return null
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
                    if (link.status.contentId in loaded) {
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
        const val START_SEGMENTS = 3
        const val HLS = "application/vnd.apple.mpegurl"
    }
}
