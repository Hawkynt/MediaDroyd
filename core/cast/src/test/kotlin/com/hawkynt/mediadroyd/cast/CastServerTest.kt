package com.hawkynt.mediadroyd.cast

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL

class CastServerTest {
    private val video = ByteArray(100_000) { (it * 31).toByte() }
    private val server = CastServer(host = InetAddress.getByName("127.0.0.1"), port = 0)

    @After
    fun stop() = server.close()

    private fun source(bytes: ByteArray, type: String) = CastServer.Source(bytes.size.toLong(), type) { from ->
        ByteArrayInputStream(bytes, from.toInt(), bytes.size - from.toInt())
    }

    private fun get(url: String, range: String? = null, method: String = "GET"): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            range?.let { setRequestProperty("Range", it) }
        }

    @Test
    fun `the whole file, with its type and length, open to the receiver's player`() {
        val url = server.serve(source(video, "video/mp4"))
        val c = get(url)
        assertEquals(200, c.responseCode)
        assertEquals("video/mp4", c.contentType)
        assertEquals(video.size.toLong(), c.contentLengthLong)
        assertEquals("bytes", c.getHeaderField("Accept-Ranges"))
        assertEquals("*", c.getHeaderField("Access-Control-Allow-Origin"))
        assertArrayEquals(video, c.inputStream.readBytes())
    }

    @Test
    fun `a range of it, as a seek asks for`() {
        val url = server.serve(source(video, "video/mp4"))
        val c = get(url, "bytes=1000-1999")
        assertEquals(206, c.responseCode)
        assertEquals("bytes 1000-1999/100000", c.getHeaderField("Content-Range"))
        assertArrayEquals(video.copyOfRange(1000, 2000), c.inputStream.readBytes())
        val open = get(url, "bytes=99000-")
        assertEquals("bytes 99000-99999/100000", open.getHeaderField("Content-Range"))
        assertArrayEquals(video.copyOfRange(99_000, 100_000), open.inputStream.readBytes())
        val last = get(url, "bytes=-10")
        assertArrayEquals(video.copyOfRange(99_990, 100_000), last.inputStream.readBytes())
    }

    @Test
    fun `a range past the end is refused`() {
        val c = get(server.serve(source(video, "video/mp4")), "bytes=200000-")
        assertEquals(416, c.responseCode)
        assertEquals("bytes */100000", c.getHeaderField("Content-Range"))
    }

    @Test
    fun `asked only about it, its headers without the bytes`() {
        val c = get(server.serve(source(video, "video/mp4")), method = "HEAD")
        assertEquals(200, c.responseCode)
        assertEquals(video.size.toLong(), c.contentLengthLong)
    }

    @Test
    fun `subtitles are served as text, and nothing that was not offered`() {
        val vtt = "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nHallo\n".toByteArray()
        val c = get(server.serve(source(vtt, "text/vtt")))
        assertEquals("text/vtt", c.contentType)
        assertEquals(String(vtt), String(c.inputStream.readBytes()))
        assertEquals(404, get("http://127.0.0.1:${server.port}/v/unknown").responseCode)
        assertEquals(404, get("http://127.0.0.1:${server.port}/").responseCode)
    }

    @Test
    fun `the address names the host the Chromecast reaches the phone by, with a path nobody can guess`() {
        val a = server.serve(source(video, "video/mp4"))
        val b = server.serve(source(video, "video/mp4"))
        assertTrue(a.startsWith("http://127.0.0.1:${server.port}/v/"))
        assertTrue(a != b && a.substringAfterLast('/').length >= 16)
        server.forget(a)
        assertEquals(404, get(a).responseCode)
    }

    @Test
    fun `a file offered beside another shares its unguessable place`() {
        val playlist = server.serve("live.m3u8") { source("#EXTM3U\n".toByteArray(), "application/vnd.apple.mpegurl") }
        val segment = server.serveBeside(playlist, "0.m4s") { source(video, "video/mp4") }
        assertEquals(playlist.substringBeforeLast('/') + "/0.m4s", segment)
        assertArrayEquals(video, get(segment).inputStream.readBytes())
    }
}
