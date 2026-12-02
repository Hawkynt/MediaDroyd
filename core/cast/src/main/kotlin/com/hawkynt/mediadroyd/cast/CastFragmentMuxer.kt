package com.hawkynt.mediadroyd.cast

import org.mp4parser.boxes.iso14496.part1.objectdescriptors.AudioSpecificConfig
import org.mp4parser.boxes.iso14496.part1.objectdescriptors.DecoderConfigDescriptor
import org.mp4parser.boxes.iso14496.part1.objectdescriptors.ESDescriptor
import org.mp4parser.boxes.iso14496.part1.objectdescriptors.SLConfigDescriptor
import org.mp4parser.boxes.iso14496.part12.FileTypeBox
import org.mp4parser.boxes.iso14496.part12.SampleDescriptionBox
import org.mp4parser.boxes.iso14496.part14.ESDescriptorBox
import org.mp4parser.boxes.iso14496.part15.AvcConfigurationBox
import org.mp4parser.boxes.sampleentry.AudioSampleEntry
import org.mp4parser.boxes.sampleentry.VisualSampleEntry
import org.mp4parser.streaming.StreamingSample
import org.mp4parser.streaming.extensions.DimensionTrackExtension
import org.mp4parser.streaming.extensions.SampleFlagsSampleExtension
import org.mp4parser.streaming.input.AbstractStreamingTrack
import org.mp4parser.streaming.input.StreamingSampleImpl
import org.mp4parser.streaming.output.mp4.FragmentedMp4Writer
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels

/** Packages hardware H.264 and 48 kHz stereo AAC-LC into HLS fragments. */
class CastFragmentMuxer(width: Int, height: Int, config: List<ByteArray>) {
    /** One encoded access unit and its time on the stream clock. */
    data class Sample(val bytes: ByteArray, val timeUs: Long, val key: Boolean = false)

    private val video = VideoTrack(width, height, config)
    private val audio = AudioTrack()
    private val writer = Writer(listOf(video, audio))

    /** The shared ISO BMFF initialization section for these fragments. */
    val initialization = writer.initialization()

    /** A fragment with the first keyframe in [picture] placed at [streamStartUs] on the output clock. */
    fun segment(
        picture: List<Sample>,
        sound: List<Sample>,
        endUs: Long,
        streamStartUs: Long = picture.first().timeUs,
    ): ByteArray {
        require(picture.first().key)
        val offsetUs = streamStartUs - picture.first().timeUs
        val frames = picture.mapIndexed { index, sample ->
            val stop = picture.getOrNull(index + 1)?.timeUs ?: endUs
            StreamingSampleImpl(lengthPrefixed(sample.bytes), stop - sample.timeUs).apply {
                addSampleExtension(flags(sample.key))
            }
        }
        val pcm = sound.map {
            StreamingSampleImpl(it.bytes, AAC_FRAMES).apply { addSampleExtension(flags(true)) }
        }
        writer.writeTrack(video, streamStartUs, frames)
        if (sound.isNotEmpty()) {
            val audioStart = ((sound.first().timeUs + offsetUs) * AUDIO_HZ + 500_000L) / 1_000_000L
            writer.writeTrack(audio, audioStart, pcm)
        }
        return writer.drain()
    }

    private class Writer(
        tracks: List<Track>,
        private val bytes: ByteArrayOutputStream = ByteArrayOutputStream(),
    ) : FragmentedMp4Writer(tracks, Channels.newChannel(bytes)) {
        fun initialization(): ByteArray {
            writeHeader(FileTypeBox("iso6", 1, listOf("iso6", "mp41")), createMoov())
            return drain()
        }

        fun writeTrack(track: Track, start: Long, samples: List<StreamingSample>) {
            nextFragmentCreateStartTime[track] = start
            tfraTimes[track] = LongArray(0)
            writeFragment(*createFragment(track, samples))
            sequenceNumber++
        }

        fun drain() = bytes.toByteArray().also { bytes.reset() }
    }

    private abstract class Track(
        private val handlerName: String,
        private val rate: Long,
    ) : AbstractStreamingTrack() {
        override fun getHandler() = handlerName
        override fun getTimescale() = rate
        override fun getLanguage() = "und"
        override fun close() = Unit
    }

    private class VideoTrack(width: Int, height: Int, config: List<ByteArray>) : Track("vide", 1_000_000L) {
        private val description = SampleDescriptionBox().apply {
            val sps = config.filter { it.first().toInt() and 31 == 7 }
            val pps = config.filter { it.first().toInt() and 31 == 8 }
            val profile = sps.first()
            check(pps.isNotEmpty() && profile.size >= 4)
            addBox(VisualSampleEntry("avc1").apply {
                this.width = width
                this.height = height
                dataReferenceIndex = 1
                depth = 24
                frameCount = 1
                horizresolution = 72.0
                vertresolution = 72.0
                addBox(AvcConfigurationBox().apply {
                    configurationVersion = 1
                    avcProfileIndication = profile[1].toInt() and 255
                    profileCompatibility = profile[2].toInt() and 255
                    avcLevelIndication = profile[3].toInt() and 255
                    lengthSizeMinusOne = 3
                    sequenceParameterSets = sps.map(ByteBuffer::wrap)
                    pictureParameterSets = pps.map(ByteBuffer::wrap)
                })
            })
        }

        init {
            addTrackExtension(DimensionTrackExtension(width, height))
        }

        override fun getSampleDescriptionBox() = description
    }

    private class AudioTrack : Track("soun", AUDIO_HZ) {
        private val description = SampleDescriptionBox().apply {
            addBox(AudioSampleEntry("mp4a").apply {
                dataReferenceIndex = 1
                sampleRate = AUDIO_HZ
                channelCount = 2
                sampleSize = 16
                addBox(ESDescriptorBox().apply {
                    esDescriptor = ESDescriptor().apply {
                        decoderConfigDescriptor = DecoderConfigDescriptor().apply {
                            objectTypeIndication = 0x40
                            streamType = 5
                            audioSpecificInfo = AudioSpecificConfig().apply {
                                originalAudioObjectType = 2
                                samplingFrequencyIndex = 3
                                channelConfiguration = 2
                            }
                        }
                        slConfigDescriptor = SLConfigDescriptor().apply { predefined = 2 }
                    }
                })
            })
        }

        override fun getSampleDescriptionBox() = description
    }

    companion object {
        private const val AUDIO_HZ = 48_000L
        private const val AAC_FRAMES = 1_024L

        /** The NAL units in one Annex B access unit or codec configuration from Android's encoder. */
        fun splitAnnexB(data: ByteArray): List<ByteArray> {
            val units = mutableListOf<ByteArray>()
            var start = -1
            var zeros = 0
            for (i in data.indices) {
                if (data[i] == 0.toByte()) {
                    zeros++
                } else {
                    if (zeros >= 2 && data[i] == 1.toByte()) {
                        if (start >= 0 && i - zeros > start) units += data.copyOfRange(start, i - zeros)
                        start = i + 1
                    }
                    zeros = 0
                }
            }
            if (start in 0 until data.size) units += data.copyOfRange(start, data.size)
            check(units.isNotEmpty()) { "AVC encoder did not produce Annex B data" }
            return units
        }

        private fun lengthPrefixed(bytes: ByteArray): ByteBuffer {
            val units = splitAnnexB(bytes)
            val buffer = ByteBuffer.allocate(units.sumOf { it.size + Int.SIZE_BYTES })
            units.forEach { buffer.putInt(it.size).put(it) }
            return buffer.flip()
        }

        private fun flags(key: Boolean) = SampleFlagsSampleExtension().apply {
            setSampleDependsOn(if (key) 2 else 1)
            setSampleIsNonSyncSample(!key)
        }
    }
}
