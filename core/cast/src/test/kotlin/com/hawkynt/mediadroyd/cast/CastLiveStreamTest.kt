package com.hawkynt.mediadroyd.cast

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI

class CastLiveStreamTest {
    private fun segments(playlist: String) = playlist.lineSequence().filter { it.endsWith(".m4s") }.toList()

    @Test
    fun `an event playlist lists every segment from the first on`() {
        CastServer(InetAddress.getByName("127.0.0.1")).use { server ->
            CastLiveStream(server, kept = 3, targetSeconds = 1).use { stream ->
                repeat(9) { stream.publish(byteArrayOf(it.toByte()), 990_000, byteArrayOf(42)) }
                val playlist = URI(stream.url).toURL().readText()
                assertTrue(playlist.startsWith("#EXTM3U\n"))
                assertTrue(playlist.contains("#EXT-X-PLAYLIST-TYPE:EVENT\n"))
                assertTrue(playlist.contains("#EXT-X-MEDIA-SEQUENCE:0\n"))
                assertTrue(playlist.contains("#EXTINF:0.99,\n"))
                assertEquals(9, segments(playlist).size)
            }
        }
    }

    @Test
    fun `segments and the initialization are addressed beside the playlist`() {
        CastServer(InetAddress.getByName("127.0.0.1")).use { server ->
            CastLiveStream(server, kept = 3, targetSeconds = 1).use { stream ->
                repeat(2) { stream.publish(byteArrayOf(it.toByte()), 1_000_000, byteArrayOf(42)) }
                val address = URI(stream.url)
                assertTrue(address.path.endsWith(".m3u8"))
                val playlist = address.toURL().readText()
                val init = playlist.lineSequence().first { it.startsWith("#EXT-X-MAP:") }.substringAfter('"')
                    .substringBefore('"')
                assertArrayEquals(byteArrayOf(42), address.resolve(init).toURL().readBytes())
                assertArrayEquals(byteArrayOf(1), address.resolve(segments(playlist).last()).toURL().readBytes())
            }
        }
    }

    @Test
    fun `only the newest segments are kept, the older stay listed`() {
        CastServer(InetAddress.getByName("127.0.0.1")).use { server ->
            CastLiveStream(server, kept = 3, targetSeconds = 1).use { stream ->
                val address = URI(stream.url)
                repeat(5) { stream.publish(byteArrayOf(it.toByte()), 1_000_000, byteArrayOf(42)) }
                val listed = segments(address.toURL().readText())
                assertEquals(5, listed.size)
                val forgotten = address.resolve(listed[1]).toURL().openConnection() as HttpURLConnection
                assertEquals(404, forgotten.responseCode)
                assertArrayEquals(byteArrayOf(2), address.resolve(listed[2]).toURL().readBytes())
            }
        }
    }

    @Test
    fun `a closed stream serves nothing`() {
        CastServer(InetAddress.getByName("127.0.0.1")).use { server ->
            val stream = CastLiveStream(server, kept = 3, targetSeconds = 1)
            stream.publish(byteArrayOf(1), 1_000_000, byteArrayOf(42))
            stream.close()
            assertEquals(404, (URI(stream.url).toURL().openConnection() as HttpURLConnection).responseCode)
        }
    }
}
