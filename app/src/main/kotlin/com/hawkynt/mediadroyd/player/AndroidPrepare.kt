package com.hawkynt.mediadroyd.player

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import com.hawkynt.mediadroyd.data.FsMediaDataSource
import com.hawkynt.mediadroyd.data.SourceAccess
import java.io.File
import java.nio.ByteBuffer

/**
 * A film rendered ahead on Android (#456): its pictures decoded by the device's own decoder (MediaExtractor and
 * MediaCodec, as 4:2:0 images turned into RGBA), the networks run on the GPU or the processor ([AndroidPrepareSteps]),
 * each part encoded by the device's H.264 encoder — HEVC where the picture is larger than H.264 takes there — into MP4
 * (MediaMuxer), and the parts joined into one. The prepared file holds the picture alone: playback merges the video's
 * own sound and subtitles back in (SidecarAudio.prepared), so a sound MP4 cannot hold (DTS, TrueHD) is kept.
 */
class AndroidPrepareMedia(private val context: Context) : PrepareMedia {

    private fun extractor(location: String): MediaExtractor = MediaExtractor().apply {
        when {
            location.startsWith("/") -> setDataSource(location)
            location.startsWith("content:") -> setDataSource(context, Uri.parse(location), null)
            else -> setDataSource(
                FsMediaDataSource(
                    SourceAccess.resolve(context, location) ?: throw PrepareFailed("Not reachable: $location"),
                ),
            )
        }
    }

    private fun MediaExtractor.videoTrack(): Int = (0 until trackCount).firstOrNull {
        getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
    } ?: throw PrepareFailed("No picture in the file")

    override fun durationUs(location: String): Long {
        val extractor = extractor(location)
        return try {
            val format = extractor.getTrackFormat(extractor.videoTrack())
            if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
        } finally {
            extractor.release()
        }
    }

    override fun frames(location: String, fromUs: Long, onFrame: (PrepareFrame) -> Boolean) {
        val extractor = extractor(location)
        val track = extractor.videoTrack()
        extractor.selectTrack(track)
        val format = extractor.getTrackFormat(track)
        val mime = format.getString(MediaFormat.KEY_MIME)!!
        if (fromUs > 0) extractor.seekTo(fromUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        val decoder = runCatching { MediaCodec.createDecoderByType(mime) }.getOrNull()
            ?: throw PrepareFailed("This device has no decoder for $mime")
        try {
            decoder.configure(format, null, null, 0)
            decoder.start()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            while (true) {
                if (!inputDone) {
                    val index = decoder.dequeueInputBuffer(TIMEOUT_US)
                    if (index >= 0) {
                        val buffer = decoder.getInputBuffer(index)!!
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val out = decoder.dequeueOutputBuffer(info, TIMEOUT_US)
                if (out < 0) continue
                if (info.size > 0) {
                    val image = decoder.getOutputImage(out)
                        ?.takeIf { it.format == android.graphics.ImageFormat.YUV_420_888 }
                        ?: throw PrepareFailed("The decoder hands over no 8-bit 4:2:0 picture for $mime")
                    val frame = image.use {
                        val crop = it.cropRect
                        val planes = it.planes
                        val rgba = PrepareColour.toRgba(
                            crop.width(), crop.height(),
                            planes[0].buffer, planes[0].rowStride,
                            planes[1].buffer, planes[2].buffer, planes[1].rowStride, planes[1].pixelStride,
                        )
                        PrepareFrame(info.presentationTimeUs, crop.width(), crop.height(), rgba)
                    }
                    decoder.releaseOutputBuffer(out, false)
                    if (!onFrame(frame)) return
                } else {
                    decoder.releaseOutputBuffer(out, false)
                }
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
            }
        } finally {
            runCatching { decoder.stop() }
            decoder.release()
            extractor.release()
        }
    }

    override fun steps(recipe: PrepareRecipe): PrepareStepsHandle? = AndroidPrepareSteps.open(context, recipe)

    override fun writer(file: File, width: Int, height: Int, frameRate: Float): PrepareWriter =
        MediaCodecPartWriter(file, width, height, frameRate)

    override fun join(parts: List<File>, location: String, out: File) {
        val pictures = parts.filter { it.length() > 0 }
        if (pictures.isEmpty()) throw PrepareFailed("No pictures rendered")
        val muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var started = false
        var track = -1
        var buffer = ByteBuffer.allocate(1 shl 20)
        val info = MediaCodec.BufferInfo()
        try {
            for (part in pictures) {
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(part.path)
                    val index = extractor.videoTrack()
                    extractor.selectTrack(index)
                    val format = extractor.getTrackFormat(index)
                    if (!started) {
                        track = muxer.addTrack(format)
                        muxer.start()
                        started = true
                    }
                    if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        val max = format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
                        if (buffer.capacity() < max) buffer = ByteBuffer.allocate(max)
                    }
                    while (true) {
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) break
                        info.set(
                            0, size, extractor.sampleTime,
                            if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                                MediaCodec.BUFFER_FLAG_KEY_FRAME
                            } else {
                                0
                            },
                        )
                        muxer.writeSampleData(track, buffer, info)
                        extractor.advance()
                    }
                } finally {
                    extractor.release()
                }
            }
            muxer.stop()
        } finally {
            muxer.release()
        }
    }

    private companion object {
        const val TIMEOUT_US = 10_000L
    }
}

/**
 * One part of a prepared film written by the device's encoder: RGBA pictures turned into 4:2:0 (PrepareColour) on the
 * encoder's own input images, H.264 — or HEVC where the size is beyond the device's H.264 encoder — at
 * PrepareConditions.bitrate, a key frame every two seconds, timed by the frames' own times, into MP4.
 */
private class MediaCodecPartWriter(
    file: File,
    private val width: Int,
    private val height: Int,
    frameRate: Float,
) : PrepareWriter {
    private val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private val encoder: MediaCodec
    private val info = MediaCodec.BufferInfo()
    private var track = -1
    private var closed = false

    init {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val format = listOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC).firstNotNullOfOrNull { mime ->
            MediaFormat.createVideoFormat(mime, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_BIT_RATE, PrepareConditions.bitrate(width, height, frameRate))
                setFloat(MediaFormat.KEY_FRAME_RATE, frameRate)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            }.takeIf { list.findEncoderForFormat(it) != null }
        } ?: throw PrepareFailed("This device cannot encode $width × $height")
        // Asked by size and rate, the frame rate must not be in the format findEncoderForFormat is handed on API 21.
        encoder = MediaCodec.createByCodecName(list.findEncoderForFormat(format))
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoder.start()
    }

    override fun write(frame: PrepareFrame) {
        require(frame.width == width && frame.height == height) { "a picture of another size in one part" }
        val yuv = PrepareColour.toI420(frame.rgba, width, height)
        var index: Int
        do {
            index = encoder.dequeueInputBuffer(TIMEOUT_US)
            if (index < 0) drain(false)
        } while (index < 0)
        val image = encoder.getInputImage(index) ?: throw PrepareFailed("The encoder takes no 4:2:0 picture")
        val cw = (width + 1) / 2
        val ch = (height + 1) / 2
        val planes = image.planes
        put(planes[0], yuv, 0, width, height)
        put(planes[1], yuv, width * height, cw, ch)
        put(planes[2], yuv, width * height + cw * ch, cw, ch)
        encoder.queueInputBuffer(index, 0, width * height * 3 / 2, frame.timeUs, 0)
        drain(false)
    }

    private fun put(plane: android.media.Image.Plane, yuv: ByteArray, offset: Int, w: Int, h: Int) {
        val buffer = plane.buffer
        val row = plane.rowStride
        val pixel = plane.pixelStride
        for (y in 0 until h) {
            if (pixel == 1) {
                buffer.position(y * row)
                buffer.put(yuv, offset + y * w, w)
            } else {
                for (x in 0 until w) buffer.put(y * row + x * pixel, yuv[offset + y * w + x])
            }
        }
    }

    private fun drain(end: Boolean) {
        while (true) {
            val index = encoder.dequeueOutputBuffer(info, if (end) TIMEOUT_US else 0)
            when {
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    track = muxer.addTrack(encoder.outputFormat)
                    muxer.start()
                }
                index >= 0 -> {
                    val data = encoder.getOutputBuffer(index)!!
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0 && track >= 0) {
                        data.position(info.offset)
                        data.limit(info.offset + info.size)
                        muxer.writeSampleData(track, data, info)
                    }
                    encoder.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
                !end -> return
            }
        }
    }

    override fun finish() {
        var index: Int
        do {
            index = encoder.dequeueInputBuffer(TIMEOUT_US)
            if (index < 0) drain(false)
        } while (index < 0)
        encoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        drain(true)
        if (track >= 0) muxer.stop()
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { encoder.stop() }
        encoder.release()
        runCatching { muxer.release() }
    }

    private companion object {
        const val TIMEOUT_US = 10_000L
    }
}

/**
 * The networks of a preparation (#456) on Android: an upscaler on ncnn (NeuralEnlarger), Real-ESRGAN on TensorFlow
 * Lite a tile at a time (NeuralUpscaler), an in-between network on ncnn (NeuralInterpolator) — each on the GPU where it
 * runs there, else the processor (Real-ESRGAN on the NPU first). Opened, run and closed on the rendering thread.
 */
class AndroidPrepareSteps private constructor(
    private val enlarger: NeuralEnlarger?,
    private val esrgan: NeuralUpscaler?,
    private val interpolator: NeuralInterpolator?,
) : PrepareStepsHandle {

    override fun enlarge(frame: PrepareFrame): PrepareFrame? {
        enlarger?.let { net ->
            val rgb = net.run(frame.direct(), frame.width, frame.height) ?: return null
            val s = net.choice.scale
            return PrepareFrame.fromRgb(frame.timeUs, frame.width * s, frame.height * s, rgb)
        }
        val net = esrgan ?: return frame
        val s = NeuralUpscaling.SCALE
        val w = frame.width * s
        val h = frame.height * s
        val out = ByteArray(w * h * 4)
        val picture = frame.direct()
        val side = NeuralUpscaling.TILE * s
        for (tile in NeuralUpscaling.tiles(frame.width, frame.height)) {
            val rgb = net.run(picture, frame.width, frame.height, tile)
            val ox = (tile.coreX - tile.x) * s
            val oy = (tile.coreY - tile.y) * s
            for (y in 0 until tile.coreHeight * s) {
                for (x in 0 until tile.coreWidth * s) {
                    val from = ((oy + y) * side + ox + x) * 3
                    val to = ((tile.coreY * s + y) * w + tile.coreX * s + x) * 4
                    out[to] = rgb.get(from)
                    out[to + 1] = rgb.get(from + 1)
                    out[to + 2] = rgb.get(from + 2)
                    out[to + 3] = -1
                }
            }
        }
        return PrepareFrame(frame.timeUs, w, h, out)
    }

    override fun between(earlier: PrepareFrame, later: PrepareFrame, timeUs: Long): PrepareFrame? {
        val net = interpolator ?: return earlier
        val rgb = net.run(earlier.direct(), later.direct(), earlier.width, earlier.height) ?: return null
        return PrepareFrame.fromRgb(timeUs, earlier.width, earlier.height, rgb)
    }

    override fun close() {
        enlarger?.close()
        esrgan?.close()
        interpolator?.close()
    }

    companion object {
        private val UNITS = listOf(NeuralUpscaler.Unit.GPU, NeuralUpscaler.Unit.CPU)

        /** [recipe]'s networks; null where one it needs cannot run on this device or its files are not here. */
        fun open(context: Context, recipe: PrepareRecipe): AndroidPrepareSteps? {
            val choice = recipe.enlarger
            val enlarger = choice?.takeIf { it.upscaler.isEnlarger }?.let { c ->
                UNITS.firstNotNullOfOrNull { NeuralEnlarger.open(context, c, it) }
            }
            val esrgan = choice?.takeIf { it.upscaler == PictureAdjustment.Upscaler.NEURAL }?.let {
                NeuralUpscaler.Unit.entries.firstNotNullOfOrNull { NeuralUpscaler.open(context, it) }
            }
            val interpolator = recipe.interpolation.takeIf { it != PictureAdjustment.Interpolation.OFF }?.let { n ->
                UNITS.firstNotNullOfOrNull { NeuralInterpolator.open(context, n, it) }
            }
            val missing = (choice != null && enlarger == null && esrgan == null) ||
                (recipe.interpolation != PictureAdjustment.Interpolation.OFF && interpolator == null)
            if (missing) {
                enlarger?.close()
                esrgan?.close()
                interpolator?.close()
                return null
            }
            return AndroidPrepareSteps(enlarger, esrgan, interpolator)
        }
    }
}
