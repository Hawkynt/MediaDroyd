package com.hawkynt.mediadroyd.player

import android.graphics.SurfaceTexture
import android.os.Looper
import android.view.Surface
import android.view.View
import androidx.media3.test.utils.robolectric.ShadowMediaCodecConfig
import androidx.media3.ui.PlayerControlView
import androidx.media3.ui.PlayerView
import com.hawkynt.mediadroyd.engine.FakePlaybackEngine
import com.hawkynt.mediadroyd.engine.HandoverEngine
import com.hawkynt.mediadroyd.engine.MediaRequest
import com.hawkynt.mediadroyd.engine.PlaybackEngine
import com.hawkynt.mediadroyd.engine.PlaybackEngineContract
import com.hawkynt.mediadroyd.engine.PlaybackTuning
import com.hawkynt.mediadroyd.engine.VideoOutput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The Android engine passes the contract every engine passes: the real ExoPlayer as the app builds it, under
 * Robolectric with its pass-through codecs (Media3's own tests' ShadowMediaCodecConfig), playing contract/clip.mp4 —
 * three seconds of H.264 and two AAC tracks, made with FFmpeg's test source and sine generator. Time is Robolectric's:
 * [pass] moves the main looper's clock on, and the player's thread with it. Robolectric's sandbox takes seconds to
 * start, so this runs with the screenshots' tier (-Pscreenshots).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AndroidEngineContractTest : PlaybackEngineContract() {

    @get:Rule
    val codecs: ShadowMediaCodecConfig = ShadowMediaCodecConfig.withAllDefaultSupportedCodecs()

    private val clip: String by lazy {
        // Copied out of the test resources: Media3 reads a file by its path.
        val file = File.createTempFile("contract", ".mp4").apply { deleteOnExit() }
        javaClass.getResourceAsStream("/contract/clip.mp4")!!.use { input -> file.outputStream().use(input::copyTo) }
        file.path
    }

    override fun newEngine(): PlaybackEngine = AndroidPlaybackEngine(
        RuntimeEnvironment.getApplication(),
        AndroidPlaybackEngine.Options(),
        PlaybackTuning.Mutable(),
        files = { null },
    )

    override val media: MediaRequest get() = MediaRequest(clip)

    override fun output(): VideoOutput = AndroidPlaybackEngine.SurfaceOutput(Surface(SurfaceTexture(1)))

    override fun pass(engine: PlaybackEngine, ms: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)
        Thread.sleep(1)
    }

    @Test
    fun `a cast leaves the phone's own sound as it was, unmuted at the volume set meanwhile, nothing copied`() {
        val phone = newEngine() as AndroidPlaybackEngine
        try {
            assertNull(phone.castAudio)
            phone.volume = 0.6f
            assertEquals(0.6f, phone.exo.volume)
            phone.castMuted = true
            assertEquals(0f, phone.exo.volume)
            phone.volume = 0.4f
            assertEquals(0f, phone.exo.volume)
            phone.castMuted = false
            assertEquals(0.4f, phone.exo.volume)
        } finally {
            phone.close()
        }
    }

    @Test
    fun `the phone's playback controls while casting drive the receiver alone`() {
        val phone = newEngine() as AndroidPlaybackEngine
        val tv = FakePlaybackEngine(length = 60_000)
        val handover = HandoverEngine(phone)
        handover.handTo(tv)
        handover.open(MediaRequest("video.mp4", startMs = 20_000), autoPlay = false)
        tv.advance(0)
        val controls = EngineSessionPlayer(handover, { "Video" }, { null }, { false }, {}, {})
        val panel = PlayerPanel.inflate(RuntimeEnvironment.getApplication())
        val queue = PlaybackQueue(phone, { false }, {}, {})
        try {
            panel.show(phone, queue)
            val playerView = panel.root as PlayerView
            val localPlayer = playerView.player
            panel.show(phone, queue, instead = controls)
            assertSame(localPlayer, playerView.player)
            val playPause = panel.root.findViewById<View>(androidx.media3.ui.R.id.exo_play_pause)
            playPause.performClick()
            tv.advance(0)
            assertFalse(phone.exo.playWhenReady)
            assertTrue(tv.isPlaying)

            val controller = panel.root.findViewById<PlayerControlView>(androidx.media3.ui.R.id.exo_controller)
            val player = controller.player!!
            assertTrue(player.isCurrentMediaItemSeekable)
            player.seekTo(24_000)
            tv.advance(0)
            assertEquals(24_000L, tv.positionMs)
            assertEquals(0L, phone.positionMs)

            playPause.performClick()
            tv.advance(0)
            assertFalse(tv.isPlaying)

            panel.controlsEnabled = false
            panel.controlsEnabled = true
            assertSame(controls, controller.player)
            panel.show(phone, queue)
            assertSame(localPlayer, controller.player)
        } finally {
            panel.show(null)
            controls.detach()
            handover.close()
        }
    }
}
