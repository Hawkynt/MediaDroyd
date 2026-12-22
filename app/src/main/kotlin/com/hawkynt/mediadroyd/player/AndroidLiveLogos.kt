package com.hawkynt.mediadroyd.player

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import com.hawkynt.mediadroid.ffmpeg.FfmpegDemuxer
import com.hawkynt.mediadroyd.data.FsMediaDataSource
import com.hawkynt.mediadroyd.data.SourceAccess
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * A video's station logo found by itself and taken out as it plays on Android (LogoMask's Auto; LiveLogos does the
 * finding and the taking out). The filter stage hands in how its pictures are made of the decoded one ([sized]) and
 * works on each picture's logo corner on its own thread ([logos]); a scout on a background thread of its own skims
 * ahead of the playing for the frames each part of the video is looked at in — Android's retriever, else the bundled
 * FFmpeg, as the seek-bar pictures are taken —, made into the stage's pictures the way the stage makes them: the
 * decoded size, the crop of the black bars, the stage's size —, and shrunk for finding (LiveLogos.FIND_WIDTH). They
 * only find the logo: what it looks like is learned from the pictures shown, on a thread of its own. Where the video is, the stage asks [positionUs]: the
 * player's position as last told ([playing]), run on by the clock.
 */
class AndroidLiveLogos(context: Context, private val videoPath: String) : AutoCloseable {
    private val appContext = context.applicationContext

    private val learning = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            task.run()
        }, "logo-learning").apply { isDaemon = true }
    }

    /** The finding and the taking out. */
    val logos = LiveLogos(learnOn = learning)

    @Volatile private var open = true
    /** How the stage's pictures are made of the decoded one (see [sized]); null until it says. */
    private data class Shape(val wholeWidth: Int, val wholeHeight: Int, val crop: PictureCrop, val width: Int, val height: Int)

    @Volatile private var shape: Shape? = null
    @Volatile private var anchorMs = 0L
    @Volatile private var anchorNs = System.nanoTime()
    @Volatile private var speed = 1f
    @Volatile private var running = false

    private val scout = Thread({
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
        try {
            while (open) {
                val now = shape
                val from = if (now != null) logos.wanted(positionUs()) else null
                if (now == null || from == null) {
                    Thread.sleep(IDLE_MS)
                    continue
                }
                val times = logos.sampleTimes(from, durationUs())
                val samples = samples(times, now)
                // A crop decided meanwhile makes them another picture's: looked at again.
                if (shape != now) continue
                logos.scouted(from, samples, now.width, now.height)
                // Found: the same frames' logo corner, at the stage's size, to learn it from.
                logos.regionAt(from, now.width, now.height)?.let { region ->
                    val corners = corners(logos.sampleTimes(from, durationUs(), LiveLogos.CORNERS), now, region)
                    if (shape == now) logos.taught(from, corners)
                }
            }
        } catch (_: InterruptedException) {
        } finally {
            release()
        }
    }, "live-logos").apply {
        isDaemon = true
        start()
    }

    /**
     * The stage's pictures are the decoded one, [wholeWidth] × [wholeHeight], cut to [crop] (its black bars), then
     * brought to [width] × [height]: the frames looked at are made the same. Another shape forgets what was found.
     */
    fun sized(wholeWidth: Int, wholeHeight: Int, crop: PictureCrop, width: Int, height: Int) {
        val now = Shape(wholeWidth, wholeHeight, crop, width, height)
        if (now == shape) return
        logos.clear()
        shape = now
    }

    /** The player is at [positionMs], playing at [speed] or not. */
    fun playing(positionMs: Long, speed: Float, playing: Boolean) {
        anchorMs = positionMs
        anchorNs = System.nanoTime()
        this.speed = speed
        running = playing
    }

    /** Where the video is now, as far as the last word from the player and the clock since say. */
    fun positionUs(): Long {
        val ran = if (running) ((System.nanoTime() - anchorNs) / 1000 * speed).toLong() else 0L
        return anchorMs * 1000 + ran
    }

    private var retriever: MediaMetadataRetriever? = null
    private var demuxer: FfmpegDemuxer? = null
    private var local: RandomAccessFile? = null
    private var ffmpeg = false

    /** The video's length as the reader has it, 0 where it does not. */
    private fun durationUs(): Long {
        if (!ffmpeg) {
            val ms = runCatching {
                opened().extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            }.getOrNull()
            if (ms != null) return ms * 1000
        }
        return demuxer?.durationUs()?.takeIf { it > 0 } ?: 0L
    }

    /** LogoFinder's frames at [times], made as the stage's are ([shape]): the keyframe nearest each. */
    private fun samples(times: List<Long>, shape: Shape): List<PrepareFrame> {
        val frames = ArrayList<PrepareFrame>()
        for (at in times) {
            if (!open) break
            val picture = runCatching { frameAt(at, shape.wholeWidth) }.getOrNull() ?: continue
            val made = runCatching { made(picture, shape) }.getOrNull() ?: continue
            val by = (shape.width + LiveLogos.FIND_WIDTH - 1) / LiveLogos.FIND_WIDTH
            val small = scaled(made, shape.width / by, shape.height / by)
            val rgba = ByteBuffer.allocate(small.width * small.height * 4)
            small.copyPixelsToBuffer(rgba)
            frames += PrepareFrame(at, small.width, small.height, rgba.array())
            small.recycle()
        }
        return frames
    }

    /** The [region] of the stage's pictures, made as [shape] says, at each of [times]. */
    private fun corners(times: List<Long>, shape: Shape, region: PictureCrop): List<PrepareFrame> {
        val out = ArrayList<PrepareFrame>()
        for (at in times) {
            if (!open) break
            val picture = runCatching { frameAt(at, shape.wholeWidth) }.getOrNull() ?: continue
            val made = runCatching { made(picture, shape) }.getOrNull() ?: continue
            val corner = runCatching {
                Bitmap.createBitmap(made, region.left, region.top, region.width, region.height)
            }.getOrNull()
            if (corner == null) {
                made.recycle()
                continue
            }
            val rgba = ByteBuffer.allocate(region.width * region.height * 4)
            corner.copyPixelsToBuffer(rgba)
            if (corner !== made) corner.recycle()
            made.recycle()
            out += PrepareFrame(at, region.width, region.height, rgba.array())
        }
        return out
    }

    /** [picture] (let go of) brought to the decoded size, cut to the crop and brought to the stage's size. */
    private fun made(picture: Bitmap, shape: Shape): Bitmap {
        val whole = scaled(picture, shape.wholeWidth, shape.wholeHeight)
        val c = shape.crop
        val cut = if (c.left == 0 && c.top == 0 && c.width == whole.width && c.height == whole.height) {
            whole
        } else {
            Bitmap.createBitmap(whole, c.left, c.top, c.width, c.height).also { if (it !== whole) whole.recycle() }
        }
        return scaled(cut, shape.width, shape.height)
    }

    private fun scaled(picture: Bitmap, w: Int, h: Int): Bitmap {
        if (picture.width == w && picture.height == h) return picture
        return Bitmap.createScaledBitmap(picture, w, h, true).also { if (it !== picture) picture.recycle() }
    }

    private fun frameAt(atUs: Long, w: Int): Bitmap? {
        if (!ffmpeg) {
            val frame = runCatching { opened().getFrameAtTime(atUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) }
                .getOrNull()
            if (frame != null) return frame.copy(Bitmap.Config.ARGB_8888, false).also { if (it !== frame) frame.recycle() }
            ffmpeg = true
        }
        if (!FfmpegDemuxer.isAvailable()) return null
        val opened = demuxer ?: run {
            val input = if (SourceAccess.isDeviceFile(videoPath)) {
                FfmpegInputs.local(RandomAccessFile(videoPath, "r").also { local = it })
            } else {
                FfmpegInputs.remote(SourceAccess.playable(appContext, videoPath) ?: return null)
            }
            FfmpegDemuxer.open(input)?.also { demuxer = it } ?: return null
        }
        val size = IntArray(2)
        val pixels = opened.frame(atUs, w, size) ?: return null
        return Bitmap.createBitmap(pixels, size[0], size[1], Bitmap.Config.ARGB_8888)
    }

    private fun opened(): MediaMetadataRetriever = retriever ?: MediaMetadataRetriever().also { fresh ->
        retriever = fresh
        if (SourceAccess.isDeviceFile(videoPath)) {
            fresh.setDataSource(videoPath)
        } else {
            fresh.setDataSource(FsMediaDataSource(SourceAccess.playable(appContext, videoPath) ?: error("unreachable")))
        }
    }

    private fun release() {
        runCatching { retriever?.release() }
        runCatching { demuxer?.close() }
        runCatching { local?.close() }
        retriever = null
        demuxer = null
        local = null
    }

    override fun close() {
        open = false
        scout.interrupt()
        learning.shutdownNow()
    }

    private companion object {
        const val IDLE_MS = 500L

    }
}
