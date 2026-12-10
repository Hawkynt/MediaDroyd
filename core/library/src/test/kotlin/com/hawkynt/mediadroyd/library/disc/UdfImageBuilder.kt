package com.hawkynt.mediadroyd.library.disc

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A UDF 2.50 image laid out as Blu-ray masters are: one physical partition, the metadata partition over it (a
 * metadata file, its mirror), the file set and the directories in the metadata partition, the files' data in the
 * physical one by long allocation descriptors. mkudffs and genisoimage write no such image, so the tests build it.
 * 7-Zip reads the image this writes through its metadata partition and lists and extracts the same files, the same
 * bytes (it notes the integrity and space descriptors left out, which a reader does not need).
 *
 * The tree: `BDMV/index.bdmv` (120 bytes in one extent) and `BDMV/STREAM/00000.m2ts` (two extents apart).
 */
object UdfImageBuilder {

    const val SECTORS = 600
    private const val PARTITION = 300
    private const val METADATA = 10 // metadata file's first block in the partition
    private const val SECTOR = 2048

    val index = ByteArray(120) { (it * 7).toByte() }
    val stream = ByteArray(SECTOR * 3 + 100) { (it % 251).toByte() }

    fun build(): ByteArray {
        val image = ByteArray(SECTORS * SECTOR)
        fun at(sector: Int) = ByteBuffer.wrap(image, sector * SECTOR, SECTOR).slice().order(ByteOrder.LITTLE_ENDIAN)
        // Volume recognition: BEA01, NSR03, TEA01 from sector 16.
        listOf("BEA01", "NSR03", "TEA01").forEachIndexed { i, id ->
            val b = at(16 + i)
            b.put(0, 0)
            id.toByteArray().forEachIndexed { k, c -> b.put(1 + k, c) }
            b.put(6, 1)
        }
        // Anchor at 256: main sequence at 32, reserve at 48, 16 sectors each.
        at(256).apply {
            putInt(16, 16 * SECTOR)
            putInt(20, 32)
            putInt(24, 16 * SECTOR)
            putInt(28, 48)
            tag(this, 2, 256)
        }
        for (base in listOf(32, 48)) {
            at(base).apply {
                putInt(16, 1)
                tag(this, 1, base)
            }
            at(base + 1).apply {
                putInt(16, 2)
                putShort(22, 0)
                putInt(188, PARTITION)
                putInt(192, SECTORS - PARTITION)
                tag(this, 5, base + 1)
            }
            at(base + 2).apply {
                putInt(16, 3)
                putInt(212, SECTOR)
                put(216 + 1, "*OSTA UDF Compliant")
                putShort(216 + 24, 0x0250)
                // File set descriptor: block 0 of partition reference 1, the metadata partition.
                putInt(248, SECTOR)
                putInt(252, 0)
                putShort(256, 1)
                putInt(264, 6 + 64)
                putInt(268, 2)
                put(440, byteArrayOf(1, 6, 1, 0, 0, 0))
                val map = 446
                put(map, byteArrayOf(2, 64))
                put(map + 5, "*UDF Metadata Partition")
                putShort(map + 36, 1)
                putShort(map + 38, 0)
                putInt(map + 40, 0) // metadata file entry at partition block 0
                putInt(map + 44, 1) // its mirror at block 1
                putInt(map + 48, -1)
                putInt(map + 52, 32)
                putShort(map + 56, 1)
                tag(this, 6, base + 2)
            }
            at(base + 3).apply { tag(this, 8, base + 3) }
        }
        // Metadata file and mirror: extended file entries of types 250 and 251, one short extent of 8 blocks.
        for ((block, type) in listOf(0 to 250, 1 to 251)) {
            at(PARTITION + block).apply {
                icb(this, type, 0)
                putLong(56, 8L * SECTOR)
                putInt(212, 8)
                putInt(216, 8 * SECTOR)
                putInt(220, METADATA)
                tag(this, 266, block)
            }
        }
        // In the metadata partition: 0 file set, 1 root, 2 BDMV, 3 STREAM, 4 index.bdmv's entry, 5 00000.m2ts's entry.
        fun meta(block: Int) = at(PARTITION + METADATA + block)
        meta(0).apply {
            putInt(400, SECTOR)
            putInt(404, 1)
            putShort(408, 1)
            tag(this, 256, 0)
        }
        directory(meta(1), listOf(Triple("BDMV", 2, true)))
        directory(meta(2), listOf(Triple("index.bdmv", 4, false), Triple("STREAM", 3, true)))
        directory(meta(3), listOf(Triple("00000.m2ts", 5, false)))
        // index.bdmv at partition block 100; the stream in two pieces, blocks 110–111 and 120–121.
        file(meta(4), index.size.toLong(), listOf(index.size to 100))
        file(meta(5), stream.size.toLong(), listOf(2 * SECTOR to 110, stream.size - 2 * SECTOR to 120))
        index.copyInto(image, (PARTITION + 100) * SECTOR)
        stream.copyInto(image, (PARTITION + 110) * SECTOR, 0, 2 * SECTOR)
        stream.copyInto(image, (PARTITION + 120) * SECTOR, 2 * SECTOR)
        return image
    }

    private fun ByteBuffer.put(at: Int, text: String) = text.toByteArray().forEachIndexed { i, c -> put(at + i, c) }

    private fun ByteBuffer.put(at: Int, bytes: ByteArray) = bytes.forEachIndexed { i, c -> put(at + i, c) }

    private fun icb(b: ByteBuffer, fileType: Int, flags: Int) {
        b.putShort(16 + 4, 4)
        b.put(16 + 11, fileType.toByte())
        b.putShort(16 + 18, flags.toShort())
    }

    /** A file entry whose content — file identifiers — lies inline. */
    private fun directory(b: ByteBuffer, entries: List<Triple<String, Int, Boolean>>) {
        icb(b, 4, 3)
        val fids = ArrayList<ByteArray>()
        fids += fid("", 1, true, parent = true)
        for ((name, block, folder) in entries) fids += fid(name, block, folder)
        val content = fids.reduce { a, c -> a + c }
        b.putLong(56, content.size.toLong())
        b.putInt(168, 0)
        b.putInt(172, content.size)
        b.put(176, content)
        tag(b, 261, 0)
    }

    private fun fid(name: String, block: Int, folder: Boolean, parent: Boolean = false): ByteArray {
        val encoded = if (name.isEmpty()) ByteArray(0) else byteArrayOf(8) + name.toByteArray()
        val length = (38 + encoded.size + 3) and 3.inv()
        val b = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN)
        b.putShort(0, 257)
        b.putShort(2, 3)
        b.put(18, ((if (folder) 2 else 0) or (if (parent) 8 else 0)).toByte())
        b.put(19, encoded.size.toByte())
        b.putInt(20, SECTOR)
        b.putInt(24, block)
        b.putShort(28, 1)
        b.put(38, encoded)
        tag(b, 257, 0)
        return b.array()
    }

    /** A file entry with long allocation descriptors into the physical partition (reference 0). */
    private fun file(b: ByteBuffer, length: Long, extents: List<Pair<Int, Int>>) {
        icb(b, 5, 1)
        b.putLong(56, length)
        b.putInt(168, 0)
        b.putInt(172, extents.size * 16)
        extents.forEachIndexed { i, (bytes, block) ->
            b.putInt(176 + i * 16, bytes)
            b.putInt(176 + i * 16 + 4, block)
            b.putShort(176 + i * 16 + 8, 0)
        }
        tag(b, 261, 0)
    }

    /** A descriptor tag (ECMA-167 3/7.2): identifier, version 3, checksum, CRC over the rest of the block. */
    private fun tag(b: ByteBuffer, id: Int, location: Int) {
        b.putShort(0, id.toShort())
        b.putShort(2, 3)
        val crcLength = minOf(b.limit(), SECTOR) - 16
        val body = ByteArray(crcLength) { b.get(16 + it) }
        b.putShort(8, crc(body).toShort())
        b.putShort(10, crcLength.toShort())
        b.putInt(12, location)
        var sum = 0
        for (i in 0 until 16) if (i != 4) sum += b.get(i).toInt() and 0xff
        b.put(4, sum.toByte())
    }

    private fun crc(bytes: ByteArray): Int {
        var crc = 0
        for (byte in bytes) {
            crc = crc xor ((byte.toInt() and 0xff) shl 8)
            repeat(8) { crc = if (crc and 0x8000 != 0) (crc shl 1) xor 0x1021 else crc shl 1 }
            crc = crc and 0xffff
        }
        return crc
    }
}
