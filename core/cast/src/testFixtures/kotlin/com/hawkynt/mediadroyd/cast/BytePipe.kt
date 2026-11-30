package com.hawkynt.mediadroyd.cast

import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue

/**
 * Bytes from [output] to [input] in memory, for the tests' fake connection. Unlike java.io's piped streams it does not
 * care which threads write and read — a Cast session writes from several, some short-lived, and piped streams give up
 * ("Pipe broken") once the last writer's thread has ended. Closing [output] ends [input] once it has read everything
 * written before; closing [input] drops what is left.
 */
class BytePipe {
    private val chunks = LinkedBlockingQueue<ByteArray>()
    @Volatile private var dropped = false

    val output: OutputStream = object : OutputStream() {
        @Volatile private var closed = false

        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (closed || dropped) throw java.io.IOException("pipe closed")
            if (len > 0) chunks.put(b.copyOfRange(off, off + len))
        }

        override fun close() {
            if (closed) return
            closed = true
            chunks.put(END)
        }
    }

    val input: InputStream = object : InputStream() {
        private var current = ByteArray(0)
        private var at = 0
        private var ended = false

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (at >= current.size) {
                if (ended || dropped) return -1
                val next = chunks.take()
                if (next === END) {
                    ended = true
                    return -1
                }
                current = next
                at = 0
            }
            val n = minOf(len, current.size - at)
            System.arraycopy(current, at, b, off, n)
            at += n
            return n
        }

        override fun close() {
            dropped = true
            chunks.put(END)
        }
    }

    private companion object {
        val END = ByteArray(0)
    }
}
