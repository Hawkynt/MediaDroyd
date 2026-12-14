package com.hawkynt.mediadroyd.cast

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URI
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/**
 * The little web server a Chromecast fetches what it plays from: each video (and each subtitle file) [serve]d under
 * a path nobody can guess, as it is — no re-encoding —, a byte range at a time as the receiver's player seeks
 * (HTTP/1.1 Range, RFC 9110 §14), open to that player's requests from another origin (CORS). Listens on [port] (any
 * free one where 0) on [host], the address the Chromecast reaches the sender by on the home network.
 */
class CastServer(private val host: InetAddress, port: Int = 0) : AutoCloseable {

    /** Something to serve: its [length] in bytes, its MIME [contentType], and how to read it from an offset on. */
    class Source(val length: Long, val contentType: String, val open: (from: Long) -> InputStream)

    private val socket = ServerSocket(port, 16, host)
    private val served = ConcurrentHashMap<String, () -> Source?>()
    private val random = SecureRandom()

    /** The port it listens on. */
    val port: Int get() = socket.localPort

    init {
        Thread({
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                Thread({ answer(client) }, "cast-serve").apply { isDaemon = true; start() }
            }
        }, "cast-server").apply { isDaemon = true; start() }
    }

    /** Offers [source]; its address. */
    fun serve(source: Source): String = serve("") { source }

    /** Offers a [source] snapshot at each request, with a file [name] if the receiver needs one. */
    fun serve(name: String, source: () -> Source?): String {
        require('/' !in name && '?' !in name && '#' !in name)
        val token = ByteArray(12).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        val path = if (name.isEmpty()) "/v/$token" else "/v/$token/$name"
        served[path] = source
        return URI("http", null, host.hostAddress.substringBefore('%'), port, path, null, null).toASCIIString()
    }

    /** Offers [source] as [name] in the same place as [sibling], so a playlist can name it relatively. */
    fun serveBeside(sibling: String, name: String, source: () -> Source?): String {
        require(name.isNotEmpty() && '/' !in name && '?' !in name && '#' !in name)
        val path = URI.create(sibling).path.substringBeforeLast('/') + "/" + name
        served[path] = source
        return URI("http", null, host.hostAddress.substringBefore('%'), port, path, null, null).toASCIIString()
    }

    /** No longer offers what is at [url]. */
    fun forget(url: String) {
        served.remove(URI.create(url).path)
    }

    override fun close() {
        runCatching { socket.close() }
        served.clear()
    }

    private fun answer(client: Socket) = client.use {
        runCatching {
            it.soTimeout = IDLE_MS
            val input = BufferedInputStream(it.getInputStream())
            val output = BufferedOutputStream(it.getOutputStream(), 64 * 1024)
            // Keep-alive: the receiver asks range after range on one connection.
            while (true) {
                val request = readHead(input) ?: break
                if (!respond(request, output)) break
            }
        }
    }

    private class Request(val method: String, val path: String, val headers: Map<String, String>)

    private fun readHead(input: InputStream): Request? {
        val lines = ArrayList<String>()
        val line = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return null
            if (b == '\n'.code) {
                val text = line.toString().trimEnd('\r')
                line.setLength(0)
                if (text.isEmpty()) break
                lines += text
                if (lines.size > MAX_HEADERS) return null
            } else {
                line.append(b.toChar())
                if (line.length > MAX_LINE) return null
            }
        }
        val parts = lines.firstOrNull()?.split(' ') ?: return null
        if (parts.size < 2) return null
        val headers = lines.drop(1).mapNotNull { h ->
            val colon = h.indexOf(':').takeIf { it > 0 } ?: return@mapNotNull null
            h.substring(0, colon).trim().lowercase() to h.substring(colon + 1).trim()
        }.toMap()
        return Request(parts[0], parts[1], headers)
    }

    /** Answers [request]; whether the connection may carry another. */
    private fun respond(request: Request, out: OutputStream): Boolean {
        val keepAlive = request.headers["connection"]?.equals("close", ignoreCase = true) != true
        if (request.method == "OPTIONS") {
            head(out, 204, "No Content", emptyMap(), 0)
            return keepAlive
        }
        val source = served[request.path.substringBefore('?')]?.invoke()
        if (source == null || (request.method != "GET" && request.method != "HEAD")) {
            head(out, 404, "Not Found", emptyMap(), 0)
            return keepAlive
        }
        val total = source.length
        val range = request.headers["range"]?.let { parseRange(it, total) }
        if (range == INVALID) {
            head(out, 416, "Range Not Satisfiable", mapOf("Content-Range" to "bytes */$total"), 0)
            return keepAlive
        }
        val (from, to) = range ?: (0L to total - 1)
        val length = to - from + 1
        val headers = mutableMapOf("Content-Type" to source.contentType)
        if (source.contentType == "application/vnd.apple.mpegurl") headers["Cache-Control"] = "no-store"
        if (range != null) headers["Content-Range"] = "bytes $from-$to/$total"
        if (range != null) head(out, 206, "Partial Content", headers, length) else head(out, 200, "OK", headers, length)
        if (request.method == "GET") {
            source.open(from).use { data ->
                val buffer = ByteArray(64 * 1024)
                var left = length
                while (left > 0) {
                    val n = data.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                    if (n < 0) break
                    try {
                        out.write(buffer, 0, n)
                    } catch (_: SocketException) {
                        // The receiver dropped a range it no longer wants (a seek): that is all.
                        return false
                    }
                    left -= n
                }
            }
        }
        out.flush()
        return keepAlive
    }

    private fun head(out: OutputStream, code: Int, reason: String, headers: Map<String, String>, length: Long) {
        val text = buildString {
            append("HTTP/1.1 $code $reason\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Headers: Range, Content-Type\r\n")
            append("Access-Control-Expose-Headers: Content-Range, Content-Length, Accept-Ranges\r\n")
            for ((k, v) in headers) append("$k: $v\r\n")
            append("Content-Length: $length\r\n")
            append("\r\n")
        }
        out.write(text.toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    private companion object {
        val INVALID = -1L to -1L
        const val IDLE_MS = 60_000
        const val MAX_LINE = 8 * 1024
        const val MAX_HEADERS = 100

        /** A single `bytes=` range (first-last, first-, -suffix) within [total]; null where none; INVALID past it. */
        fun parseRange(header: String, total: Long): Pair<Long, Long>? {
            val spec = header.removePrefix("bytes=").takeIf { header.startsWith("bytes=") } ?: return null
            val first = spec.substringBefore(',').trim()
            val dash = first.indexOf('-').takeIf { it >= 0 } ?: return null
            val a = first.substring(0, dash).trim()
            val b = first.substring(dash + 1).trim()
            return when {
                a.isEmpty() -> b.toLongOrNull()?.takeIf { it > 0 }?.let { maxOf(0, total - it) to total - 1 }
                else -> {
                    val from = a.toLongOrNull() ?: return null
                    if (from >= total) return INVALID
                    val to = b.toLongOrNull()?.coerceAtMost(total - 1) ?: (total - 1)
                    if (to < from) INVALID else from to to
                }
            }
        }
    }
}
