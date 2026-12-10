package com.hawkynt.mediadroyd.library.disc

import com.hawkynt.mediadroyd.library.disc.Bytes.u32le
import com.hawkynt.mediadroyd.library.disc.Bytes.u8
import com.hawkynt.mediadroyd.library.disc.DiscImage.Entry
import com.hawkynt.mediadroyd.library.disc.DiscImage.Sectors

/**
 * ISO 9660 (ECMA-119), for an image with no UDF: the volume descriptors from sector 16, Joliet's supplementary one
 * preferred for its full names, then the directory records down the tree. Files over 4 GB come as several records
 * of one name (multi-extent, flag bit 7); they are joined. Written from ECMA-119 and the Joliet specification.
 */
internal object Iso9660 {

    private const val FIRST_DESCRIPTOR = 16L
    private const val MAX_DESCRIPTORS = 64
    private const val MAX_DEPTH = 16
    private const val FLAG_DIRECTORY = 0x02
    private const val FLAG_MULTI_EXTENT = 0x80

    fun read(sectors: Sectors): Entry? {
        var primary: ByteArray? = null
        var joliet: ByteArray? = null
        for (i in 0 until MAX_DESCRIPTORS) {
            val block = sectors.read(FIRST_DESCRIPTOR + i) ?: break
            if (Bytes.ascii(block, 1, 5) != "CD001") break
            when (u8(block, 0)) {
                1 -> primary = block
                2 -> if (isJoliet(block)) joliet = block
                255 -> break
            }
        }
        val descriptor = joliet ?: primary ?: return null
        val root = descriptor.copyOfRange(156, 156 + 34)
        return directory(sectors, "", u32le(root, 2), u32le(root, 10), joliet != null, 0)
    }

    /** A supplementary descriptor with one of Joliet's UCS-2 escape sequences (`%/@`, `%/C`, `%/E`). */
    private fun isJoliet(block: ByteArray): Boolean =
        u8(block, 88) == 0x25 && u8(block, 89) == 0x2F && u8(block, 90) in setOf(0x40, 0x43, 0x45)

    private fun directory(sectors: Sectors, name: String, lba: Long, length: Long, joliet: Boolean, depth: Int): Entry {
        if (depth >= MAX_DEPTH || length > 16L shl 20) return Entry(name, true, 0, emptyList(), 0)
        val content = sectors.bytes(lba * Sectors.SIZE, length.toInt()) ?: return Entry(name, true, 0, emptyList(), 0)
        val children = ArrayList<Entry>()
        val pending = LinkedHashMap<String, MutableList<Segment>>()
        var at = 0
        while (at < content.size) {
            val recordLength = u8(content, at)
            if (recordLength == 0) {
                // Records never cross a sector: the rest of this one is padding.
                at = (at / Sectors.SIZE + 1) * Sectors.SIZE
                continue
            }
            if (at + recordLength > content.size || recordLength < 34) break
            val extent = u32le(content, at + 2)
            val size = u32le(content, at + 10)
            val flags = u8(content, at + 25)
            val nameLength = u8(content, at + 32)
            val raw = content.copyOfRange(at + 33, at + 33 + nameLength)
            at += recordLength
            // Records for itself and its parent carry the names 0x00 and 0x01.
            if (nameLength == 1 && (raw[0].toInt() == 0 || raw[0].toInt() == 1)) continue
            val childName = name(raw, joliet)
            if (flags and FLAG_DIRECTORY != 0) {
                children += directory(sectors, childName, extent, size, joliet, depth + 1)
                continue
            }
            val runs = pending.getOrPut(childName) { ArrayList() }
            runs += Segment(sectors.image, extent * Sectors.SIZE, size)
            if (flags and FLAG_MULTI_EXTENT == 0) {
                children += Entry(childName, false, runs.sumOf { it.length }, runs.toList(), 0)
                pending.remove(childName)
            }
        }
        return Entry(name, true, 0, emptyList(), 0, children)
    }

    /** A record's name: UCS-2 under Joliet, else ISO's own characters, the `;1` version and a bare dot dropped. */
    private fun name(raw: ByteArray, joliet: Boolean): String {
        val text = if (joliet) String(raw, Charsets.UTF_16BE) else String(raw, Charsets.ISO_8859_1)
        return text.substringBefore(';').removeSuffix(".")
    }
}
