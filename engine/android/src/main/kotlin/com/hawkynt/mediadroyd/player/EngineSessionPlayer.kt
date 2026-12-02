package com.hawkynt.mediadroyd.player

import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.hawkynt.mediadroyd.engine.PlaybackEngine
import com.hawkynt.mediadroyd.engine.PlaybackState

/**
 * Any [engine] as Media3's controls see a player — the phone's player panel, the media session, notification and lock
 * screen — for what plays without an ExoPlayer of its own: a Chromecast (README "Screens and TV"). The file playing
 * as one item titled [title] / [subtitle]; play, pause and seeks go to the engine, Next and Previous to [onNext] and
 * [onPrevious] (Next only while [hasNext]); the controls refresh as the engine tells what changed. On the main thread.
 */
@OptIn(UnstableApi::class)
class EngineSessionPlayer(
    private val engine: PlaybackEngine,
    private val title: () -> String,
    private val subtitle: () -> String?,
    private val hasNext: () -> Boolean,
    private val onNext: () -> Unit,
    private val onPrevious: () -> Unit,
) : SimpleBasePlayer(Looper.getMainLooper()) {

    private val listener = object : PlaybackEngine.Listener {
        override fun onPlayingChanged(playing: Boolean) = invalidateState()
        override fun onStateChanged(state: PlaybackState) = invalidateState()
        override fun onSeeked(positionMs: Long) = invalidateState()
        override fun onEnded() = invalidateState()
    }

    init {
        engine.addListener(listener)
    }

    /** Stops following the engine. */
    fun detach() = engine.removeListener(listener)

    override fun getState(): State {
        val commands = Player.Commands.Builder()
            .addAll(
                COMMAND_PLAY_PAUSE,
                COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                COMMAND_SEEK_BACK,
                COMMAND_SEEK_FORWARD,
                COMMAND_SEEK_TO_PREVIOUS,
                COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                COMMAND_GET_CURRENT_MEDIA_ITEM,
                COMMAND_GET_TIMELINE,
                COMMAND_GET_METADATA,
            )
            .apply { if (hasNext()) addAll(COMMAND_SEEK_TO_NEXT, COMMAND_SEEK_TO_NEXT_MEDIA_ITEM) }
            .build()
        val durationMs = engine.durationMs
        val item = MediaItemData.Builder("playing")
            .setMediaMetadata(MediaMetadata.Builder().setTitle(title()).setArtist(subtitle()).build())
            .setDurationUs(if (durationMs > 0) durationMs * 1000 else androidx.media3.common.C.TIME_UNSET)
            .setIsSeekable(durationMs > 0)
            .build()
        return State.Builder()
            .setAvailableCommands(commands)
            .setPlaylist(listOf(item))
            .setPlayWhenReady(engine.isPlaying, PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(
                when (engine.state) {
                    PlaybackState.IDLE -> STATE_IDLE
                    PlaybackState.BUFFERING -> STATE_BUFFERING
                    PlaybackState.READY -> STATE_READY
                    PlaybackState.ENDED -> STATE_ENDED
                },
            )
            .setContentPositionMs { engine.positionMs }
            .build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        if (playWhenReady) engine.play() else engine.pause()
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        when (seekCommand) {
            COMMAND_SEEK_TO_NEXT, COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> onNext()
            COMMAND_SEEK_TO_PREVIOUS, COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> onPrevious()
            else -> engine.seekTo(positionMs.coerceAtLeast(0))
        }
        return Futures.immediateVoidFuture()
    }
}
