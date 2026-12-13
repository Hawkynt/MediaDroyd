package com.hawkynt.mediadroyd.player

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Timeline
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The SSA renderer through Media3's lifecycle. A queue that moves on (random movies, the next episode) replaces the
 * media while the renderer is enabled but not started; disabling it then must close the track, not fail the player
 * with "Unexpected runtime error". Under Robolectric, with the screenshots' tier (-Pscreenshots), as AssRoutingTest.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@androidx.annotation.OptIn(UnstableApi::class)
class AssRendererLifecycleTest {
    private val nothing = object : SampleStream {
        override fun isReady() = false

        override fun maybeThrowError() = Unit

        override fun readData(formatHolder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int) =
            C.RESULT_NOTHING_READ

        override fun skipData(positionUs: Long) = 0
    }

    private fun enabled(): Renderer = AssSubtitles({ emptyList() }, { null }).renderer().apply {
        init(0, PlayerId.UNSET, Clock.DEFAULT)
        enable(
            RendererConfiguration.DEFAULT,
            arrayOf(Format.Builder().setSampleMimeType(MimeTypes.TEXT_SSA).build()),
            nothing,
            0,
            false,
            true,
            0,
            0,
            MediaSource.MediaPeriodId(Timeline.Window.SINGLE_WINDOW_UID),
        )
    }

    @Test
    fun aRendererNeverStartedIsDisabledQuietly() {
        val renderer = enabled()

        renderer.disable()

        assertEquals(Renderer.STATE_DISABLED, renderer.state)
    }

    @Test
    fun aRendererStartedAndStoppedIsDisabledQuietly() {
        val renderer = enabled()
        renderer.start()
        renderer.stop()

        renderer.disable()

        assertEquals(Renderer.STATE_DISABLED, renderer.state)
    }
}
