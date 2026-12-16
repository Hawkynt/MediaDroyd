package com.hawkynt.mediadroyd.player

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider
import androidx.media3.exoplayer.audio.ForwardingAudioOutput
import androidx.media3.exoplayer.audio.ForwardingAudioOutputProvider
import java.nio.ByteBuffer

/** Decoded sound after the player's processing and time-stretch, on the same monotonic clock as the picture. */
data class CastPcm(val data: ByteArray, val timeUs: Long, val sampleRate: Int, val channels: Int, val encoding: Int)

/** Copies the PCM frames accepted by the audio output, with their estimated playout time. */
@OptIn(UnstableApi::class)
internal class CastAudioOutput(context: Context, private val capture: () -> ((CastPcm) -> Unit)?) :
    ForwardingAudioOutputProvider(AudioTrackAudioOutputProvider.Builder(context).build()) {

    override fun getAudioOutput(config: AudioOutputProvider.OutputConfig): AudioOutput {
        val output = super.getAudioOutput(config)
        val sampleBytes = when (config.encoding) {
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_FLOAT -> 4
            else -> return output
        }
        val channels = Integer.bitCount(config.channelMask)
        val frameBytes = channels * sampleBytes
        return object : ForwardingAudioOutput(output) {
            private var frames = 0L

            override fun write(buffer: ByteBuffer, encodedAccessUnitCount: Int, presentationTimeUs: Long): Boolean {
                val start = buffer.position()
                val listener = capture()
                // When this sound will be heard on the phone, on the clock the picture's frames are stamped by.
                val nextUs = if (listener == null) {
                    0L
                } else {
                    PlaybackMath.playoutAtUs(
                        System.nanoTime() / 1000, frames * 1_000_000L / config.sampleRate, positionUs,
                    )
                }
                val complete = super.write(buffer, encodedAccessUnitCount, presentationTimeUs)
                val consumed = buffer.position() - start
                frames += consumed / frameBytes
                if (listener != null && consumed > 0) {
                    val bytes = ByteArray(consumed)
                    val copy = buffer.duplicate()
                    copy.position(start)
                    copy.limit(start + consumed)
                    copy.get(bytes)
                    listener(CastPcm(bytes, nextUs, config.sampleRate, channels, config.encoding))
                }
                return complete
            }

            override fun flush() {
                frames = 0L
                super.flush()
            }
        }
    }
}
