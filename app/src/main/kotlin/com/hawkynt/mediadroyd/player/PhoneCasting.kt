package com.hawkynt.mediadroyd.player

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Display
import com.hawkynt.mediadroyd.cast.CastFormats
import com.hawkynt.mediadroyd.cast.CastLink
import com.hawkynt.mediadroyd.cast.CastLipSync
import com.hawkynt.mediadroyd.cast.CastServer
import com.hawkynt.mediadroyd.cast.CastSession
import com.hawkynt.mediadroyd.cast.WebVtt
import com.hawkynt.mediadroyd.engine.HandoverEngine
import com.hawkynt.mediadroyd.engine.PlaybackEngine
import com.hawkynt.mediadroyd.engine.PlaybackState
import com.hawkynt.mediadroyd.engine.cast.CastPlaybackEngine
import com.hawkynt.mediadroyd.library.FsFile
import com.hawkynt.mediadroyd.library.LocalFile
import com.hawkynt.mediadroyd.library.readTextOrNull
import java.io.ByteArrayInputStream
import java.io.File

/**
 * Moves the player's video to a Chromecast and back (README "Screens and TV"). [castTo] serves the player's
 * rendered picture by default, or hands the original file to a CastPlaybackEngine through [handover].
 * [stop] returns playback to the phone's own [local] engine at the receiver's position. While casting, a
 * partial wake lock keeps the phone's processor awake with its screen off, so the skips of intros and credits the
 * player sends stay on time. [files] finds a video or subtitle file by its location; [describe] names a video.
 * A failed cast goes back to the phone and calls [onFailure] with the reason.
 */
class PhoneCasting(
    private val context: Context,
    private val handover: HandoverEngine,
    private val local: AndroidPlaybackEngine,
    private val files: (String) -> FsFile?,
    private val describe: (String) -> String?,
    private val onFailure: (String) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val wake = (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mediadroyd:cast").apply { setReferenceCounted(false) }
    private var engine: CastPlaybackEngine? = null
    private var rendered: RenderedPhoneCast? = null

    /** The presentation sent to the receiver when casting the processed picture. */
    val renderedDisplay: Display? get() = rendered?.display

    /** The rendered cast's lip sync while one runs (CastLipSync); the picture stage reports to it. */
    val lipSync: CastLipSync? get() = rendered?.lipSync

    /** Detaches the video from the encoder display before it is released. */
    var releaseRenderedPicture: (() -> Unit)? = null

    /** The Chromecast playing now, or null. */
    var device: CastDevices.Device? = null
        private set

    /** Whether the video at [path] can go to a Chromecast as it is (its container, CastFormats). */
    fun canCast(path: String) = CastFormats.contentType(path) != null

    /** Moves the player's video to [target], using the presentation unless [originalFile] is chosen. */
    fun castTo(target: CastDevices.Device, originalFile: Boolean = false) {
        if (device == target && (rendered == null) == originalFile) return
        stop()
        if (!originalFile) {
            rendered = runCatching {
                RenderedPhoneCast(context, target, local, describe) { code ->
                    if (rendered != null && device == target) {
                        stop()
                        onFailure(code)
                    }
                }
            }.getOrElse { error ->
                android.util.Log.w("MediaDroydCast", "Could not start rendered cast", error)
                onFailure("cast:encode")
                return
            }
            device = target
            wake.acquire(WAKE_MS)
            return
        }
        val cast = CastPlaybackEngine(
            connect = { CastSession(CastLink.open(target.host, target.port)).also { it.connect() } },
            video = { path ->
                val type = CastFormats.contentType(path)
                val file = fileOf(path)
                if (type == null || file == null) null else CastServer.Source(file.length(), type) { file.open(it) }
            },
            subtitle = { sub ->
                val vtt = fileOf(sub.path)?.readTextOrNull()?.let { WebVtt.from(sub.path, it) }?.toByteArray()
                vtt?.let { bytes ->
                    CastServer.Source(bytes.size.toLong(), "text/vtt") {
                        ByteArrayInputStream(bytes, it.toInt(), bytes.size - it.toInt())
                    }
                }
            },
            describe = describe,
            deliver = { main.post(it) },
        )
        engine = cast
        device = target
        cast.addListener(object : PlaybackEngine.Listener {
            override fun onError(code: String) {
                if (engine !== cast || cast.state != PlaybackState.IDLE) return
                stop(resume = cast.playRequested)
                onFailure(code)
            }
        })
        wake.acquire(WAKE_MS)
        handover.handTo(cast)
    }

    /** Hands the video back where the TV stood; [resume] also continues a failed cast that was meant to play. */
    fun stop(resume: Boolean = false) {
        rendered?.let { cast ->
            rendered = null
            val at = cast.receiverPosition()
            releaseRenderedPicture?.invoke()
            cast.close()
            if (at != null) local.seekTo(at.coerceAtMost(local.durationMs.takeIf { it > 0 } ?: at))
        }
        engine?.let { cast ->
            handover.handTo(local)
            cast.close()
        }
        engine = null
        device = null
        if (wake.isHeld) wake.release()
        if (resume) local.play()
    }

    private fun fileOf(path: String): FsFile? =
        files(path) ?: File(path).takeIf { it.isFile }?.let(::LocalFile)

    private companion object {
        // The wake lock's longest hold, renewed with each cast: a film and its credits.
        const val WAKE_MS = 6 * 60 * 60 * 1000L
    }
}
