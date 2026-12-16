package com.hawkynt.mediadroyd.player

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.display.VirtualDisplayConfig
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.view.Display
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioMixingUtil
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.hawkynt.mediadroyd.cast.AacLeadIn
import com.hawkynt.mediadroyd.cast.CastPictureProfile
import com.hawkynt.mediadroyd.cast.CastFragmentMuxer
import com.hawkynt.mediadroyd.cast.CastLipSync
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import java.util.concurrent.ArrayBlockingQueue
import kotlin.math.abs

/** Encodes an app-owned display and the player's processed PCM on one clock for rendered Cast. */
@OptIn(UnstableApi::class)
internal class CastPictureEncoder private constructor(
    private val videoCodec: MediaCodec,
    private val surface: Surface,
    private val virtual: VirtualDisplay,
    private val fps: Int,
    private val lipSync: CastLipSync,
    private val segment: (Segment) -> Unit,
    private val failure: (Exception) -> Unit,
) : AutoCloseable {

    private class Sample(val timeUs: Long, val bytes: ByteArray, val key: Boolean = false)

    /** An encoded AAC frame on its way to the loopback's decoder; [last] ends the stream. */
    private class Packet(val timeUs: Long, val bytes: ByteArray, val last: Boolean)

    class Segment(
        val muxer: CastFragmentMuxer,
        val picture: List<CastFragmentMuxer.Sample>,
        val sound: List<CastFragmentMuxer.Sample>,
        val startUs: Long,
        val durationUs: Long,
    )

    private val pcm = ArrayBlockingQueue<CastPcm>(48)
    private val sound = CastPcmTimeline()
    private val video = ArrayDeque<Sample>()
    private val audio = ArrayDeque<Sample>()
    private lateinit var muxer: CastFragmentMuxer
    private var videoClockOffset: Long? = null
    private var firstVideoUs = -1L
    private var audioFrames = 0L

    // The AAC encoder's lead-in (AacLeadIn): its sound is read that far ahead, so it decodes on time.
    private var leadInUs = 0L
    @Volatile private var keyFrameWanted = false
    private var lastKeyUs = 0L
    private var keyAskedUs = 0L
    @Volatile private var closed = false

    val display: Display get() = virtual.display

    init {
        Thread(::encode, "cast-picture-encoder").apply { isDaemon = true; start() }
    }

    fun audio(pcm: CastPcm) {
        if (!closed && !this.pcm.offer(pcm)) {
            this.pcm.poll()
            this.pcm.offer(pcm)
        }
    }

    /** Begins a new segment at the next picture: where the film jumps, pauses or plays on. */
    fun keyFrame() {
        keyFrameWanted = true
    }

    override fun close() {
        if (closed) return
        closed = true
        virtual.release()
    }

    private fun encode() {
        var aac: MediaCodec? = null
        try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, AUDIO_HZ, CHANNELS).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 160_000)
            }
            leadInUs = aacLeadInUs(format)
            val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).also { aac = it }
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            while (!closed) {
                val now = System.nanoTime() / 1000L
                // The encoder counts its key-frame interval in frames; a still picture, its frames coming slower,
                // would stretch a segment past the playlist's target. So a key frame is asked for each second.
                if (keyFrameWanted || (now - lastKeyUs >= KEY_EVERY_US && now - keyAskedUs >= KEY_EVERY_US)) {
                    keyFrameWanted = false
                    keyAskedUs = now
                    requestSyncFrame()
                }
                drain(videoCodec, 7_000L, ::videoFormat, ::videoSample)
                repeat(12) { pcm.poll()?.let(sound::add) }
                feedAudio(encoder)
                drain(encoder, 0, {}, { if (firstVideoUs >= 0 && it.timeUs >= firstVideoUs) audio += it })
                publish()
            }
        } catch (problem: Exception) {
            if (!closed) failure(problem)
        } finally {
            if (aac != null) release(aac)
            release(videoCodec)
            surface.release()
        }
    }

    private fun requestSyncFrame() = videoCodec.setParameters(android.os.Bundle().apply {
        putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
    })

    private fun videoFormat(format: MediaFormat) {
        val config = listOf("csd-0", "csd-1").flatMap {
            format.getByteBuffer(it)?.let(::copy)?.let(CastFragmentMuxer::splitAnnexB).orEmpty()
        }
        muxer = CastFragmentMuxer(format.getInteger(MediaFormat.KEY_WIDTH), format.getInteger(MediaFormat.KEY_HEIGHT),
            config)
    }

    private fun videoSample(sample: Sample) {
        val offset = videoClockOffset ?: run {
            val now = System.nanoTime() / 1000L
            (if (abs(sample.timeUs - now) > 10_000_000L) now - sample.timeUs else 0L)
                .also { videoClockOffset = it }
        }
        // Composed by the system; moved to when its own sound is stamped (CastLipSync).
        val time = lipSync.stamp(sample.timeUs + offset)
        if (sample.key) lastKeyUs = System.nanoTime() / 1000L
        if (firstVideoUs < 0) {
            if (!sample.key) return
            firstVideoUs = time
        }
        if (video.peekLast()?.timeUs?.let { time <= it } == true) return
        video += Sample(time, sample.bytes, sample.key)
        check(video.size <= fps * 12) { "rendered video could not be segmented" }
    }

    private fun feedAudio(encoder: MediaCodec) {
        val latestVideo = video.peekLast()?.timeUs ?: return
        while (true) {
            val timeUs = firstVideoUs + audioFrames * 1_000_000L / AUDIO_HZ
            val endUs = firstVideoUs + (audioFrames + AAC_FRAMES) * 1_000_000L / AUDIO_HZ
            if (endUs > latestVideo) return
            val index = encoder.dequeueInputBuffer(0)
            if (index < 0) return
            val input = checkNotNull(encoder.getInputBuffer(index))
            input.clear()
            input.put(sound.read(timeUs + leadInUs, AAC_FRAMES))
            encoder.queueInputBuffer(index, 0, input.position(), timeUs, 0)
            audioFrames += AAC_FRAMES
        }
    }

    private fun publish() {
        val first = video.peekFirst() ?: return
        val next = video.firstOrNull { it.key && it.timeUs > first.timeUs } ?: return
        if ((audio.peekLast()?.timeUs ?: return) < next.timeUs) return
        val frames = samplesBefore(video, next.timeUs)
        val sound = samplesBefore(audio, next.timeUs)
        segment(Segment(muxer, frames, sound, first.timeUs, next.timeUs - first.timeUs))
    }

    private fun samplesBefore(queue: ArrayDeque<Sample>, untilUs: Long): List<CastFragmentMuxer.Sample> = buildList {
        while (queue.peekFirst()?.timeUs?.let { it < untilUs } == true) {
            val sample = queue.removeFirst()
            add(CastFragmentMuxer.Sample(sample.bytes, sample.timeUs - firstVideoUs, sample.key))
        }
    }

    private fun drain(
        codec: MediaCodec,
        timeoutUs: Long,
        format: (MediaFormat) -> Unit,
        sample: (Sample) -> Unit,
    ) {
        val info = MediaCodec.BufferInfo()
        var timeout = timeoutUs
        while (!closed) {
            val index = codec.dequeueOutputBuffer(info, timeout)
            timeout = 0
            when {
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> format(codec.outputFormat)
                index < 0 -> return
                else -> try {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val output = checkNotNull(codec.getOutputBuffer(index))
                        output.position(info.offset)
                        output.limit(info.offset + info.size)
                        sample(Sample(info.presentationTimeUs, copy(output),
                            info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0))
                    }
                } finally {
                    codec.releaseOutputBuffer(index, false)
                }
            }
        }
    }

    /** The lead-in of this device's AAC encoder in µs, measured with a click sent through it and back; 0 unmeasured. */
    private fun aacLeadInUs(format: MediaFormat): Long {
        val samples = runCatching { AacLeadIn.of(loopback(format, AacLeadIn.click(CHANNELS)), CHANNELS) }.getOrNull()
        android.util.Log.i("MediaDroydCast", "AAC lead-in: ${samples ?: "not measured"} samples")
        return samples?.let { AacLeadIn.micros(it, AUDIO_HZ) } ?: 0L
    }

    /** [pcm] (16-bit, interleaved) through an AAC encoder of [format] and a decoder of what it makes, back as PCM. */
    private fun loopback(format: MediaFormat, pcm: ShortArray): ShortArray {
        val bytes = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.nativeOrder())
        bytes.asShortBuffer().put(pcm)
        val frameBytes = CHANNELS * 2
        val decoded = java.io.ByteArrayOutputStream()
        val encoded = ArrayDeque<Packet>()
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        var decoder: MediaCodec? = null
        try {
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            val info = MediaCodec.BufferInfo()
            var sent = false
            var encodedAll = false
            var decodedAll = false
            val deadline = System.nanoTime() + LOOPBACK_NS
            while (!decodedAll && System.nanoTime() < deadline) {
                if (!sent) {
                    val index = encoder.dequeueInputBuffer(LOOPBACK_WAIT_US)
                    if (index >= 0) {
                        val input = checkNotNull(encoder.getInputBuffer(index))
                        input.clear()
                        val count = minOf(input.remaining() / frameBytes * frameBytes, bytes.remaining())
                        val timeUs = bytes.position() / frameBytes * 1_000_000L / AUDIO_HZ
                        input.put(bytes.duplicate().apply { limit(position() + count) })
                        bytes.position(bytes.position() + count)
                        sent = !bytes.hasRemaining()
                        val flags = if (sent) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                        encoder.queueInputBuffer(index, 0, count, timeUs, flags)
                    }
                }
                if (!encodedAll) {
                    val index = encoder.dequeueOutputBuffer(info, LOOPBACK_WAIT_US)
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                            configure(encoder.outputFormat, null, null, 0)
                            start()
                        }
                    } else if (index >= 0) {
                        val output = checkNotNull(encoder.getOutputBuffer(index))
                        output.position(info.offset)
                        output.limit(info.offset + info.size)
                        val end = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && (info.size > 0 || end)) {
                            encoded += Packet(info.presentationTimeUs, copy(output), end)
                        }
                        encoder.releaseOutputBuffer(index, false)
                        encodedAll = end
                    }
                }
                val reader = decoder ?: continue
                encoded.peekFirst()?.let { next ->
                    val index = reader.dequeueInputBuffer(LOOPBACK_WAIT_US)
                    if (index >= 0) {
                        val input = checkNotNull(reader.getInputBuffer(index))
                        input.clear()
                        input.put(next.bytes)
                        val flags = if (next.last) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                        reader.queueInputBuffer(index, 0, next.bytes.size, next.timeUs, flags)
                        encoded.pollFirst()
                    }
                }
                val index = reader.dequeueOutputBuffer(info, LOOPBACK_WAIT_US)
                if (index >= 0) {
                    val output = checkNotNull(reader.getOutputBuffer(index))
                    output.position(info.offset)
                    output.limit(info.offset + info.size)
                    decoded.write(copy(output))
                    reader.releaseOutputBuffer(index, false)
                    decodedAll = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                }
            }
        } finally {
            release(encoder)
            decoder?.let(::release)
        }
        val raw = ByteBuffer.wrap(decoded.toByteArray()).order(ByteOrder.nativeOrder()).asShortBuffer()
        return ShortArray(raw.remaining()).also { raw.get(it) }
    }

    companion object {
        private const val AUDIO_HZ = 48_000
        private const val CHANNELS = 2
        private const val LOOPBACK_NS = 2_000_000_000L
        private const val LOOPBACK_WAIT_US = 2_000L
        private const val AAC_FRAMES = 1024
        private const val KEY_EVERY_US = 1_000_000L
        private const val DISPLAY_FLAGS =
            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION

        fun create(
            context: Context,
            target: CastDevices.Device,
            lipSync: CastLipSync,
            segment: (Segment) -> Unit,
            failure: (Exception) -> Unit,
        ): CastPictureEncoder {
            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            var input: Surface? = null
            try {
                val profile = target.pictureProfile
                val name = com.hawkynt.mediadroyd.cast.CastScreens.renderedName(target.name)
                val cbr = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                val control = codec.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).encoderCapabilities
                val format = MediaFormat.createVideoFormat(
                    MediaFormat.MIMETYPE_VIDEO_AVC, profile.width, profile.height,
                ).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                    val level = if (profile == CastPictureProfile.FULL_HD) {
                        MediaCodecInfo.CodecProfileLevel.AVCLevel42
                    } else {
                        MediaCodecInfo.CodecProfileLevel.AVCLevel41
                    }
                    setInteger(MediaFormat.KEY_LEVEL, level)
                    setInteger(MediaFormat.KEY_FRAME_RATE, profile.fps)
                    setInteger(MediaFormat.KEY_BIT_RATE, profile.bitRate)
                    if (control?.isBitrateModeSupported(cbr) == true) setInteger(MediaFormat.KEY_BITRATE_MODE, cbr)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                    if (Build.VERSION.SDK_INT >= 29) {
                        setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                        setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, profile.fps.toFloat())
                    }
                }
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                input = codec.createInputSurface()
                codec.start()
                val manager = context.getSystemService(DisplayManager::class.java)
                val virtual = if (Build.VERSION.SDK_INT >= 34) {
                    val config = VirtualDisplayConfig.Builder(name, profile.width, profile.height, 160)
                        .setSurface(input)
                        .setRequestedRefreshRate(profile.fps.toFloat())
                        .setFlags(DISPLAY_FLAGS)
                        .build()
                    manager.createVirtualDisplay(config)
                } else {
                    manager.createVirtualDisplay(name, profile.width, profile.height, 160, input, DISPLAY_FLAGS)
                }
                return CastPictureEncoder(codec, input, checkNotNull(virtual), profile.fps, lipSync, segment, failure)
            } catch (problem: Exception) {
                release(codec)
                input?.release()
                throw problem
            }
        }

        private fun release(codec: MediaCodec) {
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }

        private fun copy(buffer: ByteBuffer) = ByteArray(buffer.remaining()).also { buffer.duplicate().get(it) }
    }
}

/** Resamples the PCM output and feeds the AAC encoder a continuous clock, filling silent intervals. */
@OptIn(UnstableApi::class)
private class CastPcmTimeline {
    private class Chunk(val frame: Long, val bytes: ByteArray)

    private val pending = ArrayDeque<Chunk>()
    private val sonic = SonicAudioProcessor()
    private var inputRate = 0
    private var nextFrame = 0L

    fun add(pcm: CastPcm) {
        val start = frame(pcm.timeUs)
        val inFormat = AudioProcessor.AudioFormat(pcm.sampleRate, pcm.channels, pcm.encoding)
        val stereo = AudioProcessor.AudioFormat(pcm.sampleRate, 2, C.ENCODING_PCM_16BIT)
        if (inputRate != pcm.sampleRate || abs(nextFrame - start) > RATE / 12L) {
            inputRate = pcm.sampleRate
            nextFrame = start
            sonic.setOutputSampleRateHz(RATE)
            sonic.configure(stereo)
            sonic.flush(AudioProcessor.StreamMetadata.DEFAULT)
        }
        val frames = pcm.data.size / inFormat.bytesPerFrame
        val input = ByteBuffer.wrap(pcm.data).order(ByteOrder.nativeOrder())
        val output = ByteBuffer.allocateDirect(frames * FRAME_BYTES).order(ByteOrder.nativeOrder())
        val matrix = ChannelMixingMatrix.createForConstantPower(pcm.channels, 2)
        AudioMixingUtil.mix(input, inFormat, output, stereo, matrix, frames, false, false)
        output.flip()
        val converted = if (sonic.isActive) {
            sonic.queueInput(output)
            sonic.output
        } else {
            output
        }
        val bytes = ByteArray(converted.remaining()).also(converted::get)
        if (bytes.isNotEmpty()) {
            pending += Chunk(nextFrame, bytes)
            nextFrame += bytes.size / FRAME_BYTES
        }
        while (pending.size > 256) pending.removeFirst()
    }

    fun read(timeUs: Long, frames: Int): ByteArray {
        val at = frame(timeUs)
        val end = at + frames
        val bytes = ByteArray(frames * FRAME_BYTES)
        while (true) {
            val chunk = pending.peekFirst() ?: break
            if (chunk.frame >= end) break
            val stop = chunk.frame + chunk.bytes.size / FRAME_BYTES
            val lo = maxOf(at, chunk.frame)
            val hi = minOf(end, stop)
            if (hi > lo) chunk.bytes.copyInto(bytes, ((lo - at) * FRAME_BYTES).toInt(),
                ((lo - chunk.frame) * FRAME_BYTES).toInt(), ((hi - chunk.frame) * FRAME_BYTES).toInt())
            if (stop > end) break
            pending.removeFirst()
        }
        return bytes
    }

    private fun frame(us: Long) = (us * RATE + 500_000L) / 1_000_000L

    private companion object {
        const val RATE = 48_000
        const val FRAME_BYTES = 4
    }
}
