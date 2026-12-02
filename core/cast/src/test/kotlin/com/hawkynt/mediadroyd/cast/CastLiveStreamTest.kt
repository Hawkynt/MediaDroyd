package com.hawkynt.mediadroyd.cast

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI

class CastLiveStreamTest {
    @Test
    fun `a rolling playlist keeps at least three target durations`() {
        CastServer(InetAddress.getByName("127.0.0.1")).use { server ->
            CastLiveStream(server).use { stream ->
                repeat(9) { stream.publish(byteArrayOf(it.toByte()), 990_000, byteArrayOf(42)) }
                val playlist = URI(stream.url).toURL()
                assertTrue(playlist.readText().contains("#EXT-X-MEDIA-SEQUENCE:0"))
                repeat(2) { stream.publish(byteArrayOf(it.toByte()), 1_050_000, byteArrayOf(42)) }
                assertTrue(playlist.readText().contains("#EXT-X-MEDIA-SEQUENCE:2"))
            }
        }
    }

    @Test
    fun `a receiver sees new segments at the same playlist address and can finish an older playlist`() {
        CastServer(InetAddress.getByName("127.0.0.1")).use { server ->
            CastLiveStream(server, playlistSize = 3, targetSeconds = 1).use { stream ->
                val playlist = URI(stream.url).toURL()
                assertTrue(playlist.path.endsWith(".m3u8"))
                repeat(3) { stream.publish(byteArrayOf(it.toByte()), 1_000_000, byteArrayOf(42)) }
                val first = playlist.readText()
                assertTrue(first.startsWith("#EXTM3U\n"))
                val init = first.lineSequence().first { it.startsWith("#EXT-X-MAP:") }.substringAfter('"')
                    .substringBefore('"')
                assertArrayEquals(byteArrayOf(42), URI(init).toURL().readBytes())
                assertTrue(first.contains("#EXT-X-MEDIA-SEQUENCE:0"))
                val oldSegment = URI(first.lineSequence().first { it.startsWith("http") }).toURL()

                stream.publish(byteArrayOf(3), 1_000_000, byteArrayOf(42))
                val second = playlist.readText()
                assertTrue(second.contains("#EXT-X-MEDIA-SEQUENCE:1"))
                assertFalse(second.contains(oldSegment.toExternalForm()))
                assertArrayEquals(byteArrayOf(0), oldSegment.readBytes())
                val newest = URI(second.lineSequence().filter { it.startsWith("http") }.last()).toURL()
                assertArrayEquals(byteArrayOf(3), newest.readBytes())
                repeat(4) { stream.publish(byteArrayOf((4 + it).toByte()), 1_000_000, byteArrayOf(42)) }
                assertEquals(404, (oldSegment.openConnection() as HttpURLConnection).responseCode)
            }
        }
    }
}
