package com.hawkynt.mediadroyd.player

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import com.hawkynt.mediadroyd.cast.CastPictureProfile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.ArrayDeque

/**
 * The Chromecasts on the home network (README "Screens and TV"), found by mDNS as `_googlecast._tcp` services —
 * Android's own NsdManager, no Google Play services — each with the name its owner gave it (the TXT record's `fn`).
 * Looks while [start]ed, holding a multicast lock meanwhile: Wi-Fi drivers drop multicast to save power otherwise.
 */
class CastDevices(context: Context) {

    /** A Chromecast: its [id] (the TXT record's `id`, else its service name), [name] and where it listens. */
    data class Device(val id: String, val name: String, val host: String, val port: Int, val model: String? = null) {
        /** The rendered video profile for this receiver. */
        val pictureProfile: CastPictureProfile get() = CastPictureProfile.forModel(model)
    }

    private val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val multicast = wifi.createMulticastLock("mediadroyd-cast").apply { setReferenceCounted(false) }
    private val found = MutableStateFlow<List<Device>>(emptyList())
    private val toResolve = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var listening: NsdManager.DiscoveryListener? = null

    /** The devices found so far, by name. */
    val devices: StateFlow<List<Device>> = found

    /** Starts looking. */
    @Synchronized
    fun start() {
        if (listening != null) return
        multicast.acquire()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onServiceFound(info: NsdServiceInfo) = resolve(info)
            override fun onServiceLost(info: NsdServiceInfo) {
                found.value = found.value.filter { it.id != info.serviceName && it.name != info.serviceName }
            }
        }
        listening = listener
        runCatching { nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    /** Stops looking; what was found stays known. */
    @Synchronized
    fun stop() {
        listening?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        listening = null
        if (multicast.isHeld) multicast.release()
    }

    // One resolve at a time: NsdManager refuses a second while one runs.
    @Synchronized
    private fun resolve(info: NsdServiceInfo) {
        toResolve += info
        if (!resolving) next()
    }

    @Synchronized
    private fun next() {
        val info = toResolve.pollFirst()
        if (info == null) {
            resolving = false
            return
        }
        resolving = true
        @Suppress("DEPRECATION")
        nsd.resolveService(
            info,
            object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = next()

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    @Suppress("DEPRECATION")
                    val host = serviceInfo.host?.hostAddress
                    if (host != null) {
                        val attributes = serviceInfo.attributes
                        fun text(key: String) = attributes[key]?.toString(Charsets.UTF_8)
                        val device = Device(
                            id = text("id") ?: serviceInfo.serviceName,
                            name = text("fn") ?: serviceInfo.serviceName,
                            host = host,
                            port = serviceInfo.port,
                            model = text("md"),
                        )
                        found.value = (found.value.filter { it.id != device.id } + device).sortedBy { it.name }
                    }
                    next()
                }
            },
        )
    }

    private companion object {
        const val SERVICE_TYPE = "_googlecast._tcp"
    }
}
