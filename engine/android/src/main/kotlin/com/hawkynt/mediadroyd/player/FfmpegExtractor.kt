package com.hawkynt.mediadroyd.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.ParserException
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackOutput
import com.hawkynt.mediadroid.ffmpeg.FfmpegDemuxer
import com.hawkynt.mediadroyd.library.FsFile
import com.hawkynt.mediadroyd.library.disc.BluRay
import com.hawkynt.mediadroyd.library.disc.DiscTitleFile
import com.hawkynt.mediadroyd.library.disc.TransportStreams
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * FFmpeg's demuxers as a Media3 [Extractor], last in line: it gets a file only when none of Media3's
 * own extractors recognised it — ASF/WMV, RealMedia, DV, NUT, MXF and the like. FFmpeg reads the file
 * itself, with the random access its demuxers need; Media3's [ExtractorInput] is only advanced along
 * with it, so Media3 still sees how far loading got and stops buffering in time.
 *
 * A Blu-ray title ([disc], disc.DiscTitles) is read as one transport stream; its streams get their languages from the
 * playlist's stream table, matched through the clip's program map, and its PGS subtitles go to Media3 as whole
 * display sets (the caller parses them: SubtitleTranscodingExtractor).
 */
@OptIn(UnstableApi::class)
class FfmpegExtractor(
    private val uri: Uri?,
    /** The file behind a network location; local files are read directly. */
    private val remote: (String) -> FsFile? = { null },
    private val disc: DiscTitleFile? = null,
) : Extractor {

    private lateinit var output: ExtractorOutput
    private var file: RandomAccessFile? = null
    private var demuxer: FfmpegDemuxer? = null
    private val tracks = HashMap<Int, TrackOutput>()
    private val lastTimeUs = HashMap<Int, Long>()
    private var declared = false
    private var pendingSeekUs: Long? = null
    private var buffer: ByteBuffer = ByteBuffer.allocateDirect(INITIAL_BUFFER)
    private val packet = FfmpegDemuxer.Packet()
    private val sample = ParsableByteArray()
    // A PGS display set gathered per stream until its end segment, with its first segment's time.
    private val pgs = HashMap<Int, Pair<Long, java.io.ByteArrayOutputStream>>()

    override fun sniff(input: ExtractorInput): Boolean = demuxer != null || open()

    override fun init(output: ExtractorOutput) {
        this.output = output
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        val demuxer = demuxer ?: if (open()) demuxer!! else throw ParserException.createForMalformedContainer(
            "FFmpeg cannot read this file.",
            null,
        )
        if (!declared) declare(demuxer, input.length)
        pendingSeekUs?.let {
            demuxer.seekTo(it)
            lastTimeUs.clear()
            pendingSeekUs = null
        }
        val data = demuxer.readPacket(buffer, packet) ?: return Extractor.RESULT_END_OF_INPUT
        buffer = data
        follow(input, packet.position)
        val track = tracks[packet.streamIndex] ?: return Extractor.RESULT_CONTINUE
        // A packet without a time of its own continues where the last one of its stream left off.
        val timeUs = packet.timeUs.takeIf { it != FfmpegDemuxer.TIME_UNSET }
            ?: lastTimeUs[packet.streamIndex]
            ?: 0L
        lastTimeUs[packet.streamIndex] = timeUs
        if (packet.streamIndex in pgsStreams) {
            displaySet(track, packet.streamIndex, timeUs, data)
            return Extractor.RESULT_CONTINUE
        }
        if (sample.capacity() < packet.size) sample.reset(ByteArray(packet.size * 3 / 2))
        data.get(sample.data, 0, packet.size)
        sample.setPosition(0)
        sample.setLimit(packet.size)
        track.sampleData(sample, packet.size)
        track.sampleMetadata(timeUs, if (packet.keyframe) C.BUFFER_FLAG_KEY_FRAME else 0, packet.size, 0, null)
        return Extractor.RESULT_CONTINUE
    }

    override fun seek(position: Long, timeUs: Long) {
        pendingSeekUs = timeUs
        pgs.clear()
    }

    override fun release() {
        demuxer?.close()
        demuxer = null
        file?.close()
        file = null
    }

    private fun open(): Boolean {
        if (!FfmpegDemuxer.isAvailable()) return false
        val uri = uri ?: return false
        disc?.let { title ->
            demuxer = runCatching { FfmpegDemuxer.open(FfmpegInputs.remote(title)) }.getOrNull() ?: return false
            return true
        }
        // Anything but a plain file — a share, a WebDAV folder, a cloud document — is read through its source.
        if (uri.scheme != null && uri.scheme != "file") return openRemote(uri)
        val path = uri.takeIf { it.scheme == null || it.scheme == "file" }?.path ?: return false
        val raf = runCatching { RandomAccessFile(File(path), "r") }.getOrNull() ?: return false
        val opened = FfmpegDemuxer.open(FfmpegInputs.local(raf))
        if (opened == null) {
            raf.close()
            return false
        }
        file = raf
        demuxer = opened
        return true
    }

    /** A file on a network source: read as a stream, opened again further in when FFmpeg seeks. */
    private fun openRemote(uri: Uri): Boolean {
        val file = remote(uri.toString()) ?: return false
        val input = FfmpegInputs.remote(file)
        demuxer = runCatching { FfmpegDemuxer.open(input) }.getOrNull() ?: return false
        return true
    }

    /** Declares the streams Media3 can be given and how seeking works. */
    private fun declare(demuxer: FfmpegDemuxer, inputLength: Long) {
        uri?.let { location -> demuxer.formatName()?.let { DemuxerLog.record(location.toString(), "ffmpeg:$it") } }
        val streams = demuxer.streams()
        val discLanguages = discLanguages(streams)
        for (stream in streams) {
            if (stream.kind == FfmpegDemuxer.KIND_SUBTITLE && stream.codecName == PGS && disc != null) {
                pgsStreams += stream.index
                tracks[stream.index] = output.track(stream.index, C.TRACK_TYPE_TEXT).also {
                    it.format(
                        Format.Builder()
                            .setId(stream.index)
                            .setSampleMimeType(MimeTypes.APPLICATION_PGS)
                            .setLanguage(discLanguages[stream.index] ?: stream.language)
                            .build(),
                    )
                }
                continue
            }
            val mapping = DemuxedTrack.map(stream.kind, stream.codecName, stream.parameters, stream.decoderName)
                ?: continue
            val type = if (stream.kind == DemuxedTrack.VIDEO) C.TRACK_TYPE_VIDEO else C.TRACK_TYPE_AUDIO
            val format = Format.Builder()
                .setId(stream.index)
                .setSampleMimeType(mapping.mimeType)
                .setCodecs(stream.codecName)
                .setInitializationData(mapping.initializationData)
                .setLanguage(discLanguages[stream.index] ?: stream.language)
                .setSelectionFlags(if (stream.isDefault) C.SELECTION_FLAG_DEFAULT else 0)
                .setAverageBitrate(stream.bitRate.toIntOrUnset())
                .apply {
                    if (type == C.TRACK_TYPE_VIDEO) {
                        setWidth(stream.width.orUnset())
                        setHeight(stream.height.orUnset())
                        setRotationDegrees(stream.rotationDegrees)
                        setPixelWidthHeightRatio(stream.pixelAspectRatio)
                        if (stream.frameRate > 0f) setFrameRate(stream.frameRate)
                    } else {
                        setSampleRate(stream.sampleRate.orUnset())
                        setChannelCount(stream.channels.orUnset())
                    }
                }
                .build()
            tracks[stream.index] = output.track(stream.index, type).also { it.format(format) }
            val kind = if (type == C.TRACK_TYPE_VIDEO) "video" else "audio"
            stream.rawFormat?.let { raw -> uri?.let { DemuxerLog.recordFormat(it.toString(), kind, raw) } }
        }
        output.endTracks()
        output.seekMap(seekMap(demuxer.durationUs(), inputLength))
        declared = true
    }

    /**
     * Seeking goes by time — FFmpeg finds the keyframe — so the byte position handed to Media3 is only
     * an estimate by share of the duration, which keeps its reloading near where FFmpeg will read.
     */
    private fun seekMap(durationUs: Long, length: Long): SeekMap {
        if (durationUs == FfmpegDemuxer.TIME_UNSET || durationUs <= 0) return SeekMap.Unseekable(C.TIME_UNSET)
        return object : SeekMap {
            override fun isSeekable() = true

            override fun getDurationUs() = durationUs

            override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
                val share = timeUs.coerceIn(0, durationUs).toDouble() / durationUs
                val position = if (length > 0) (length * share).toLong() else 0L
                return SeekMap.SeekPoints(SeekPoint(timeUs, position))
            }
        }
    }

    private val pgsStreams = HashSet<Int>()

    /** A disc title's languages by FFmpeg's stream index, through the clip's program map (TransportStreams). */
    private fun discLanguages(streams: Array<FfmpegDemuxer.Stream>): Map<Int, String> {
        val disc = disc ?: return emptyMap()
        val kinds = streams.map {
            when (it.kind) {
                FfmpegDemuxer.KIND_AUDIO -> TransportStreams.Kind.AUDIO
                FfmpegDemuxer.KIND_SUBTITLE -> TransportStreams.Kind.SUBTITLE
                else -> TransportStreams.Kind.OTHER
            }
        }
        return TransportStreams.languages(TransportStreams.program(disc, BluRay.PACKET), disc.title, kinds)
    }

    /** A PGS segment added to its display set; the set goes to Media3 as one sample once its end segment arrives. */
    private fun displaySet(track: TrackOutput, stream: Int, timeUs: Long, data: ByteBuffer) {
        val bytes = ByteArray(packet.size)
        data.get(bytes, 0, packet.size)
        val (startUs, set) = pgs.getOrPut(stream) { timeUs to java.io.ByteArrayOutputStream() }
        set.write(bytes)
        if (!endsDisplaySet(bytes)) return
        pgs.remove(stream)
        val whole = set.toByteArray()
        track.sampleData(ParsableByteArray(whole), whole.size)
        track.sampleMetadata(startUs, C.BUFFER_FLAG_KEY_FRAME, whole.size, 0, null)
    }

    /** Whether the PGS segments in [bytes] (type, 16-bit length, data) end with an end-of-display-set segment. */
    private fun endsDisplaySet(bytes: ByteArray): Boolean {
        var at = 0
        var last = -1
        while (at + 3 <= bytes.size) {
            last = bytes[at].toInt() and 0xff
            at += 3 + (((bytes[at + 1].toInt() and 0xff) shl 8) or (bytes[at + 2].toInt() and 0xff))
        }
        return last == PGS_END
    }

    /** Advances Media3's input to where FFmpeg has read to, at most a chunk at a time. */
    private fun follow(input: ExtractorInput, position: Long) {
        val ahead = position - input.position
        if (ahead > 0) input.skip(minOf(ahead, FOLLOW_CHUNK.toLong()).toInt())
    }

    private fun Int.orUnset(): Int = if (this > 0) this else Format.NO_VALUE

    private fun Long.toIntOrUnset(): Int = if (this in 1..Int.MAX_VALUE) toInt() else Format.NO_VALUE

    private companion object {
        const val INITIAL_BUFFER = 1 shl 20
        const val FOLLOW_CHUNK = 1 shl 20
        const val PGS = "hdmv_pgs_subtitle"
        const val PGS_END = 0x80
    }
}
