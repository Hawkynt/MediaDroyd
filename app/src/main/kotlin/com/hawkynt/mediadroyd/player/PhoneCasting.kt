package com.hawkynt.mediadroyd.player

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import com.hawkynt.mediadroyd.cast.CastFormats
import com.hawkynt.mediadroyd.cast.CastLink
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
import java.net.Inet4Address

/**
 * The player's video moved to a Chromecast and back (README "Screens and TV"): [castTo] serves it from the phone
 * (CastServer, on its Wi-Fi address) and hands it to a CastPlaybackEngine through the player's [handover] engine,
 * where it stood; [stop] hands it back to the phone's own [local] engine where the TV stood. While casting, a
 * partial wake lock keeps the phone's processor awake with its screen off, so the skips of intros and credits the
 * player sends stay on time. [files] finds a video or subtitle file by its location; [describe] names a video.
 * A failed cast goes back to the phone and calls [onFailure] with the reason.
 */
class PhoneCasting(
    private val context: Context,
    private val handover: HandoverEngine,
    private val local: PlaybackEngine,
    private val files: (String) -> FsFile?,
    private val describe: (String) -> String?,
    private val onFailure: (String) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val wake = (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mediadroyd:cast").apply { setReferenceCounted(false) }
    private var server: CastServer? = null
    private var engine: CastPlaybackEngine? = null

    /** The Chromecast playing now, or null. */
    var device: CastDevices.Device? = null
        private set

    /** Whether the video at [path] can go to a Chromecast as it is (its container, CastFormats). */
    fun canCast(path: String) = CastFormats.contentType(path) != null

    /**
     * Moves the player's video to [target]; false where the phone has no Wi-Fi address on the home network to serve
     * it from.
     */
    fun castTo(target: CastDevices.Device): Boolean {
        if (device == target) return true
        val ip = wifiAddress() ?: return false
        stop()
        val serving = CastServer(ip).also { server = it }
        val cast = CastPlaybackEngine(
            connect = { CastSession(CastLink.open(target.host, target.port)).also { it.connect() } },
            server = serving,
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
        return true
    }

    /** Hands the video back where the TV stood; [resume] also continues a failed cast that was meant to play. */
    fun stop(resume: Boolean = false) {
        val cast = engine ?: return
        handover.handTo(local)
        cast.close()
        server?.close()
        engine = null
        server = null
        device = null
        if (wake.isHeld) wake.release()
        if (resume) local.play()
    }

    private fun fileOf(path: String): FsFile? =
        files(path) ?: File(path).takeIf { it.isFile }?.let(::LocalFile)

    /** The phone's IPv4 address on the Wi-Fi (or Ethernet) network the Chromecast is on. */
    private fun wifiAddress(): String? {
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val network = connectivity.allNetworks.firstOrNull { n ->
            connectivity.getNetworkCapabilities(n)?.let {
                it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            } == true
        } ?: return null
        return connectivity.getLinkProperties(network)?.linkAddresses
            ?.map { it.address }?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress
    }

    private companion object {
        // The wake lock's longest hold, renewed with each cast: a film and its credits.
        const val WAKE_MS = 6 * 60 * 60 * 1000L
    }
}
