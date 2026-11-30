package com.hawkynt.mediadroyd.cast

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream

/**
 * One message of the Cast protocol (CastV2): from [source] to [destination] on a [namespace], its payload a JSON
 * text ([json]) or bytes ([binary]). On the wire a protobuf CastMessage — Chromium's `cast_channel.proto`
 * (openscreen/cast/common/channel/proto, BSD-style licence), its field numbers copied from there — after its length.
 * Only the protocol version the Default Media Receiver speaks, CASTV2_1_0, is written; the chunking fields later
 * versions add (8 and 9) are passed over when read.
 */
class CastMessage(
    val source: String,
    val destination: String,
    val namespace: String,
    val json: String? = null,
    val binary: ByteArray? = null,
) {
    /** The message as protobuf bytes, without the length before it. */
    fun encode(): ByteArray = ByteArrayOutputStream().also { out ->
        varintField(out, PROTOCOL_VERSION, CASTV2_1_0)
        bytesField(out, SOURCE_ID, source.toByteArray())
        bytesField(out, DESTINATION_ID, destination.toByteArray())
        bytesField(out, NAMESPACE, namespace.toByteArray())
        varintField(out, PAYLOAD_TYPE, if (binary != null) BINARY else STRING)
        if (binary != null) {
            bytesField(out, PAYLOAD_BINARY, binary)
        } else {
            bytesField(out, PAYLOAD_UTF8, json.orEmpty().toByteArray())
        }
    }.toByteArray()

    override fun toString() = "$source → $destination $namespace ${json ?: "${binary?.size} bytes"}"

    companion object {
        /** The namespaces the app speaks on (urn:x-cast:…, as the protocol names them). */
        const val CONNECTION = "urn:x-cast:com.google.cast.tp.connection"
        const val HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat"
        const val RECEIVER = "urn:x-cast:com.google.cast.receiver"
        const val MEDIA = "urn:x-cast:com.google.cast.media"

        // CastMessage's fields and enum values (cast_channel.proto).
        private const val PROTOCOL_VERSION = 1
        private const val SOURCE_ID = 2
        private const val DESTINATION_ID = 3
        private const val NAMESPACE = 4
        private const val PAYLOAD_TYPE = 5
        private const val PAYLOAD_UTF8 = 6
        private const val PAYLOAD_BINARY = 7
        private const val CASTV2_1_0 = 0L
        private const val STRING = 0L
        private const val BINARY = 1L

        // Protobuf's wire types.
        private const val VARINT = 0
        private const val FIXED64 = 1
        private const val LENGTH_DELIMITED = 2
        private const val FIXED32 = 5

        /** The longest message read: a receiver's status is a few kilobytes; more is no Cast device. */
        private const val MAX_BYTES = 1 shl 20

        /** The message in protobuf [bytes]. */
        fun decode(bytes: ByteArray): CastMessage {
            var at = 0
            fun varint(): Long {
                var value = 0L
                var shift = 0
                while (true) {
                    if (at >= bytes.size) throw EOFException("cut inside a varint")
                    val b = bytes[at++].toInt() and 0xFF
                    value = value or ((b and 0x7F).toLong() shl shift)
                    if (b and 0x80 == 0) return value
                    shift += 7
                    if (shift > 63) throw IllegalArgumentException("varint too long")
                }
            }
            var source = ""
            var destination = ""
            var namespace = ""
            var json: String? = null
            var binary: ByteArray? = null
            while (at < bytes.size) {
                val key = varint()
                val field = (key ushr 3).toInt()
                when ((key and 7).toInt()) {
                    VARINT -> varint()
                    FIXED64 -> at += 8
                    FIXED32 -> at += 4
                    LENGTH_DELIMITED -> {
                        val length = varint().toInt()
                        require(length >= 0 && at + length <= bytes.size) { "cut inside field $field" }
                        val value = bytes.copyOfRange(at, at + length)
                        at += length
                        when (field) {
                            SOURCE_ID -> source = String(value)
                            DESTINATION_ID -> destination = String(value)
                            NAMESPACE -> namespace = String(value)
                            PAYLOAD_UTF8 -> json = String(value)
                            PAYLOAD_BINARY -> binary = value
                        }
                    }
                    else -> throw IllegalArgumentException("unknown wire type in field $field")
                }
            }
            return CastMessage(source, destination, namespace, json, binary)
        }

        /** [message] onto [out] after its length: four bytes, the highest first. */
        fun write(out: OutputStream, message: CastMessage) {
            val bytes = message.encode()
            val n = bytes.size
            out.write(byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte()))
            out.write(bytes)
            out.flush()
        }

        /** The next message on [input]; null where it ends between messages. */
        fun read(input: InputStream): CastMessage? {
            val head = ByteArray(4)
            if (!readFully(input, head, allowEnd = true)) return null
            val n = ((head[0].toInt() and 0xFF) shl 24) or ((head[1].toInt() and 0xFF) shl 16) or
                ((head[2].toInt() and 0xFF) shl 8) or (head[3].toInt() and 0xFF)
            require(n in 0..MAX_BYTES) { "a message of $n bytes" }
            val body = ByteArray(n)
            readFully(input, body, allowEnd = false)
            return decode(body)
        }

        private fun readFully(input: InputStream, into: ByteArray, allowEnd: Boolean): Boolean {
            var got = 0
            while (got < into.size) {
                val n = input.read(into, got, into.size - got)
                if (n < 0) {
                    if (got == 0 && allowEnd) return false
                    throw EOFException("cut inside a message")
                }
                got += n
            }
            return true
        }

        private fun writeVarint(out: ByteArrayOutputStream, value: Long) {
            var v = value
            while (v and 0x7FL.inv() != 0L) {
                out.write(((v and 0x7F) or 0x80).toInt())
                v = v ushr 7
            }
            out.write(v.toInt())
        }

        private fun varintField(out: ByteArrayOutputStream, field: Int, value: Long) {
            writeVarint(out, (field shl 3 or VARINT).toLong())
            writeVarint(out, value)
        }

        private fun bytesField(out: ByteArrayOutputStream, field: Int, value: ByteArray) {
            writeVarint(out, (field shl 3 or LENGTH_DELIMITED).toLong())
            writeVarint(out, value.size.toLong())
            out.write(value)
        }
    }
}
