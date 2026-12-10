package com.hawkynt.mediadroyd.engine.desktop

import com.hawkynt.mediadroyd.library.FsFile
import com.hawkynt.mediadroyd.player.PrepareColour
import com.hawkynt.mediadroyd.player.PrepareConditions
import com.hawkynt.mediadroyd.player.PrepareFailed
import com.hawkynt.mediadroyd.player.PrepareFrame
import com.hawkynt.mediadroyd.player.PrepareMedia
import com.hawkynt.mediadroyd.player.PrepareRecipe
import com.hawkynt.mediadroyd.player.PrepareStepsHandle
import com.hawkynt.mediadroyd.player.PrepareWriter
import org.bytedeco.ffmpeg.avcodec.AVCodec
import org.bytedeco.ffmpeg.avcodec.AVCodecContext
import org.bytedeco.ffmpeg.avcodec.AVPacket
import org.bytedeco.ffmpeg.avformat.AVFormatContext
import org.bytedeco.ffmpeg.avformat.AVIOContext
import org.bytedeco.ffmpeg.avformat.AVStream
import org.bytedeco.ffmpeg.avutil.AVDictionary
import org.bytedeco.ffmpeg.avutil.AVRational
import org.bytedeco.ffmpeg.global.avcodec
import org.bytedeco.ffmpeg.global.avformat
import org.bytedeco.ffmpeg.global.avutil
import java.io.File

/**
 * A film rendered ahead on the desktop (#456): its frames decoded by FFmpeg in software (MediaReader), the networks
 * run by [steps] (NeuralPrepareSteps on ncnn), each part encoded by FFmpeg into Matroska ([FfmpegPartWriter]: H.264,
 * or AV1 for pictures larger than H.264's levels hold) and the parts joined with the original's sound and subtitles
 * copied ([FfmpegJoin]). [files] gives the file behind a network source's location.
 */
class DesktopPrepare(
    private val files: (String) -> FsFile? = { null },
    private val steps: (PrepareRecipe) -> PrepareStepsHandle?,
) : PrepareMedia {

    override fun durationUs(location: String): Long =
        MediaReader(location, files(location), decoders = emptyList()).use { it.durationMs * 1000 }

    override fun frames(location: String, fromUs: Long, onFrame: (PrepareFrame) -> Boolean) {
        MediaReader(location, files(location), decoders = emptyList()).use { reader ->
            if (fromUs > 0) reader.seek(fromUs / 1000)
            while (true) {
                val picture = (reader.read() ?: break) as? MediaReader.Picture ?: continue
                val eight = picture.eightBit()
                if (!onFrame(PrepareFrame(eight.ptsMs * 1000, eight.width, eight.height, eight.rgba))) break
            }
        }
    }

    override fun steps(recipe: PrepareRecipe): PrepareStepsHandle? = steps.invoke(recipe)

    override fun writer(file: File, width: Int, height: Int, frameRate: Float): PrepareWriter =
        FfmpegPartWriter(file, width, height, frameRate)

    override fun join(parts: List<File>, location: String, out: File) =
        FfmpegJoin.join(parts, location, files(location), out)
}

/**
 * One part of a prepared film written by FFmpeg: RGBA pictures turned into 4:2:0 (PrepareColour), encoded by the first
 * encoder this FFmpeg has of [encoders] — H.264 (x264 in the GPL build, OpenH264 in the LGPL one), AV1 (SVT-AV1) beyond
 * 4096 × 2304 — at PrepareConditions.bitrate, timed by the frames' own times, into Matroska.
 */
internal class FfmpegPartWriter(
    private val file: File,
    private val width: Int,
    private val height: Int,
    frameRate: Float,
) : PrepareWriter {

    private val format = AVFormatContext(null)
    private val context: AVCodecContext
    private val stream: AVStream
    private val frame = avutil.av_frame_alloc()
    private val packet: AVPacket = avcodec.av_packet_alloc()
    private val micros: AVRational = avutil.av_make_q(1, 1_000_000)
    private var headerWritten = false
    private var closed = false

    init {
        check(avformat.avformat_alloc_output_context2(format, null, "matroska", file.path) >= 0) { "no Matroska" }
        val codec: AVCodec = encoders(width, height).firstNotNullOfOrNull {
            avcodec.avcodec_find_encoder_by_name(it)?.takeIf { c -> !c.isNull }
        } ?: throw PrepareFailed("This FFmpeg has no encoder for $width × $height")
        context = avcodec.avcodec_alloc_context3(codec)
        context.width(width)
        context.height(height)
        context.pix_fmt(avutil.AV_PIX_FMT_YUV420P)
        context.time_base(micros)
        context.framerate(avutil.av_d2q(frameRate.toDouble(), 100_000))
        context.bit_rate(PrepareConditions.bitrate(width, height, frameRate).toLong())
        context.gop_size((frameRate * 2).toInt().coerceAtLeast(1))
        context.max_b_frames(0)
        if (format.oformat().flags() and avformat.AVFMT_GLOBALHEADER != 0) {
            context.flags(context.flags() or avcodec.AV_CODEC_FLAG_GLOBAL_HEADER)
        }
        check(avcodec.avcodec_open2(context, codec, null as AVDictionary?) >= 0) {
            "the encoder ${codec.name().string} refused $width × $height"
        }
        stream = avformat.avformat_new_stream(format, null)
        avcodec.avcodec_parameters_from_context(stream.codecpar(), context)
        stream.time_base(avutil.av_make_q(1, 1000))
        val io = AVIOContext(null)
        check(avformat.avio_open(io, file.path, avformat.AVIO_FLAG_WRITE) >= 0) { "cannot write ${file.path}" }
        format.pb(io)
        check(avformat.avformat_write_header(format, null as AVDictionary?) >= 0) { "cannot start ${file.path}" }
        headerWritten = true
        frame.format(avutil.AV_PIX_FMT_YUV420P)
        frame.width(width)
        frame.height(height)
        check(avutil.av_frame_get_buffer(frame, 0) >= 0) { "no frame buffer" }
    }

    override fun write(frame: PrepareFrame) {
        require(frame.width == width && frame.height == height) { "a picture of another size in one part" }
        check(avutil.av_frame_make_writable(this.frame) >= 0)
        val yuv = PrepareColour.toI420(frame.rgba, width, height)
        val cw = (width + 1) / 2
        val ch = (height + 1) / 2
        plane(0, yuv, 0, width, height)
        plane(1, yuv, width * height, cw, ch)
        plane(2, yuv, width * height + cw * ch, cw, ch)
        this.frame.pts(frame.timeUs)
        check(avcodec.avcodec_send_frame(context, this.frame) >= 0) { "the encoder took no picture" }
        drain()
    }

    private fun plane(index: Int, yuv: ByteArray, offset: Int, w: Int, h: Int) {
        val stride = frame.linesize(index)
        val data = frame.data(index)
        for (row in 0 until h) data.position(row.toLong() * stride).put(yuv, offset + row * w, w)
        data.position(0)
    }

    private fun drain() {
        while (avcodec.avcodec_receive_packet(context, packet) >= 0) {
            avcodec.av_packet_rescale_ts(packet, micros, stream.time_base())
            packet.stream_index(stream.index())
            avformat.av_interleaved_write_frame(format, packet)
            avcodec.av_packet_unref(packet)
        }
    }

    override fun finish() {
        avcodec.avcodec_send_frame(context, null)
        drain()
        avformat.av_write_trailer(format)
    }

    override fun close() {
        if (closed) return
        closed = true
        avcodec.avcodec_free_context(context)
        avutil.av_frame_free(frame)
        avcodec.av_packet_free(packet)
        if (headerWritten) avformat.avio_closep(format.pb())
        avformat.avformat_free_context(format)
    }

    companion object {
        /** The encoders tried for a [width] × [height] picture, the first one there taken. */
        fun encoders(width: Int, height: Int): List<String> =
            if (width.toLong() * height > 4096L * 2304) {
                listOf("libsvtav1", "libaom-av1", "mpeg4")
            } else {
                listOf("libx264", "libopenh264", "libsvtav1", "mpeg4")
            }
    }
}

/**
 * The parts of a prepared film joined into one Matroska file: their pictures one after another, and the sound and
 * subtitle streams of the original (at [location], [from] a network source where it lives on one) copied beside them,
 * the packets interleaved by time.
 */
internal object FfmpegJoin {

    private class Source(val format: AVFormatContext, val input: FsInput?) : AutoCloseable {
        override fun close() {
            avformat.avformat_close_input(format)
            input?.close()
        }
    }

    private fun open(path: String, from: FsFile?): Source {
        val input = from?.let(::FsInput)
        val format = if (input == null) AVFormatContext(null) else avformat.avformat_alloc_context().pb(input.context)
        check(avformat.avformat_open_input(format, path, null, null as AVDictionary?) >= 0) { "cannot read $path" }
        avformat.avformat_find_stream_info(format, null as AVDictionary?)
        return Source(format, input)
    }

    private val MICROS: AVRational = avutil.av_make_q(1, 1_000_000)

    fun join(parts: List<File>, location: String, from: FsFile?, out: File) {
        val pictures = parts.filter { it.length() > 0 }
        check(pictures.isNotEmpty()) { "no pictures rendered" }
        val output = AVFormatContext(null)
        check(avformat.avformat_alloc_output_context2(output, null, "matroska", out.path) >= 0)
        var original: Source? = null
        var part: Source? = null
        val videoPacket = avcodec.av_packet_alloc()
        val otherPacket = avcodec.av_packet_alloc()
        var opened = false
        try {
            part = open(pictures[0].path, null)
            val video = avformat.avformat_new_stream(output, null)
            avcodec.avcodec_parameters_copy(video.codecpar(), part.format.streams(0).codecpar())
            video.codecpar().codec_tag(0)
            video.time_base(part.format.streams(0).time_base())
            original = open(location, from)
            val mapped = IntArray(original.format.nb_streams()) { -1 }
            for (i in 0 until original.format.nb_streams()) {
                val stream = original.format.streams(i)
                val type = stream.codecpar().codec_type()
                if (type != avutil.AVMEDIA_TYPE_AUDIO && type != avutil.AVMEDIA_TYPE_SUBTITLE) continue
                if (avformat.avformat_query_codec(output.oformat(), stream.codecpar().codec_id(), 0) != 1) continue
                val copy = avformat.avformat_new_stream(output, null)
                avcodec.avcodec_parameters_copy(copy.codecpar(), stream.codecpar())
                copy.codecpar().codec_tag(0)
                copy.time_base(stream.time_base())
                copy.disposition(stream.disposition())
                val tags = AVDictionary(null)
                avutil.av_dict_copy(tags, stream.metadata(), 0)
                copy.metadata(tags)
                mapped[i] = copy.index()
            }
            val io = AVIOContext(null)
            check(avformat.avio_open(io, out.path, avformat.AVIO_FLAG_WRITE) >= 0) { "cannot write ${out.path}" }
            output.pb(io)
            opened = true
            check(avformat.avformat_write_header(output, null as AVDictionary?) >= 0) { "cannot start ${out.path}" }

            var partIndex = 0
            var partTimeBase = part.format.streams(0).time_base()
            fun nextVideo(): Boolean {
                while (true) {
                    val current = part ?: return false
                    if (avformat.av_read_frame(current.format, videoPacket) >= 0) {
                        if (videoPacket.stream_index() == 0) return true
                        avcodec.av_packet_unref(videoPacket)
                        continue
                    }
                    current.close()
                    part = null
                    partIndex++
                    if (partIndex >= pictures.size) return false
                    part = open(pictures[partIndex].path, null)
                    partTimeBase = part!!.format.streams(0).time_base()
                }
            }
            fun nextOther(): Boolean {
                val source = original ?: return false
                while (avformat.av_read_frame(source.format, otherPacket) >= 0) {
                    if (mapped[otherPacket.stream_index()] >= 0) return true
                    avcodec.av_packet_unref(otherPacket)
                }
                return false
            }
            fun timeOf(packet: AVPacket, base: AVRational): Long {
                val t = if (packet.dts() != avutil.AV_NOPTS_VALUE) packet.dts() else packet.pts()
                return if (t == avutil.AV_NOPTS_VALUE) Long.MIN_VALUE else avutil.av_rescale_q(t, base, MICROS)
            }
            var haveVideo = nextVideo()
            var haveOther = nextOther()
            while (haveVideo || haveOther) {
                val takeVideo = haveVideo && (
                    !haveOther || timeOf(videoPacket, partTimeBase) <=
                        timeOf(otherPacket, original.format.streams(otherPacket.stream_index()).time_base())
                    )
                if (takeVideo) {
                    avcodec.av_packet_rescale_ts(videoPacket, partTimeBase, output.streams(0).time_base())
                    videoPacket.stream_index(0)
                    avformat.av_interleaved_write_frame(output, videoPacket)
                    avcodec.av_packet_unref(videoPacket)
                    haveVideo = nextVideo()
                } else {
                    val from = original.format.streams(otherPacket.stream_index()).time_base()
                    val target = mapped[otherPacket.stream_index()]
                    avcodec.av_packet_rescale_ts(otherPacket, from, output.streams(target).time_base())
                    otherPacket.stream_index(target)
                    otherPacket.pos(-1)
                    avformat.av_interleaved_write_frame(output, otherPacket)
                    avcodec.av_packet_unref(otherPacket)
                    haveOther = nextOther()
                }
            }
            check(avformat.av_write_trailer(output) >= 0) { "cannot finish ${out.path}" }
        } finally {
            part?.close()
            original?.close()
            avcodec.av_packet_free(videoPacket)
            avcodec.av_packet_free(otherPacket)
            if (opened) avformat.avio_closep(output.pb())
            avformat.avformat_free_context(output)
        }
    }
}
