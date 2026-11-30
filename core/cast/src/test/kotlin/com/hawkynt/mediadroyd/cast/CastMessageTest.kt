package com.hawkynt.mediadroyd.cast

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class CastMessageTest {

    private fun hex(s: String) =
        ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    // The oracle: protoc --encode=CastMessage over cast_channel.proto (Chromium's CastMessage, fields 1 to 7).
    private val connect = hex(
        "0800120873656e6465722d301a0a72656365697665722d30222875726e3a782d636173743a" +
            "636f6d2e676f6f676c652e636173742e74702e636f6e6e656374696f6e280032127b2274797065223a22434f4e4e454354227d",
    )
    private val binary = hex("08001201611a016222016e28013a030102ff")

    @Test
    fun `a message with a JSON payload is written as protoc writes it`() {
        val message = CastMessage("sender-0", "receiver-0", CastMessage.CONNECTION, """{"type":"CONNECT"}""")
        assertArrayEquals(connect, message.encode())
    }

    @Test
    fun `a binary payload too`() {
        assertArrayEquals(binary, CastMessage("a", "b", "n", binary = byteArrayOf(1, 2, -1)).encode())
    }

    @Test
    fun `what protoc wrote reads back as it was`() {
        val read = CastMessage.decode(connect)
        assertEquals("sender-0", read.source)
        assertEquals("receiver-0", read.destination)
        assertEquals(CastMessage.CONNECTION, read.namespace)
        assertEquals("""{"type":"CONNECT"}""", read.json)
        assertNull(read.binary)
        assertArrayEquals(byteArrayOf(1, 2, -1), CastMessage.decode(binary).binary)
    }

    @Test
    fun `fields a newer receiver adds are passed over`() {
        // continued = 8 (bool), remaining_length = 9 (uint32): the chunking of CASTV2_1_1 and later.
        val read = CastMessage.decode(connect + hex("4000") + hex("4805"))
        assertEquals("""{"type":"CONNECT"}""", read.json)
    }

    @Test
    fun `on the wire each message goes after its length, four bytes, the highest first`() {
        val out = ByteArrayOutputStream()
        val message = CastMessage("sender-0", "receiver-0", CastMessage.CONNECTION, """{"type":"CONNECT"}""")
        CastMessage.write(out, message)
        val bytes = out.toByteArray()
        assertArrayEquals(byteArrayOf(0, 0, 0, connect.size.toByte()), bytes.copyOf(4))
        val back = CastMessage.read(ByteArrayInputStream(bytes))!!
        assertEquals(message.json, back.json)
        assertNull(CastMessage.read(ByteArrayInputStream(ByteArray(0))))
    }
}
