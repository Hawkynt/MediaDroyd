package com.hawkynt.mediadroyd.cast

import java.net.InetSocketAddress
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * The connection to a Chromecast: TLS to its [PORT]. A Chromecast shows a certificate of its own making, signed by
 * nobody a phone trusts, so the certificate is taken as it is — as every Cast sender that does not authenticate the
 * device does (the device authentication Google's own senders run is not needed by the Default Media Receiver). Only
 * ever opened to a device found on the home network.
 */
object CastLink {

    /** The port Cast devices listen on. */
    const val PORT = 8009

    /** Opens the connection to [host]; blocks at most [timeoutMs] for it. */
    fun open(host: String, port: Int = PORT, timeoutMs: Int = 5_000): CastSession.Link {
        val context = SSLContext.getInstance("TLS")
        context.init(null, arrayOf<TrustManager>(AnyCertificate), SecureRandom())
        val socket = context.socketFactory.createSocket() as SSLSocket
        socket.connect(InetSocketAddress(host, port), timeoutMs)
        socket.soTimeout = 0
        socket.startHandshake()
        return CastSession.Link(socket.inputStream, socket.outputStream, socket.localAddress) {
            runCatching { socket.close() }
        }
    }

    private object AnyCertificate : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
}
