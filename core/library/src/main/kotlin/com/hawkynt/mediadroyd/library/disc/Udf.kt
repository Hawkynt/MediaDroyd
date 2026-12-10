package com.hawkynt.mediadroyd.library.disc

import com.hawkynt.mediadroyd.library.disc.Bytes.u16le
import com.hawkynt.mediadroyd.library.disc.Bytes.u32le
import com.hawkynt.mediadroyd.library.disc.Bytes.u64le
import com.hawkynt.mediadroyd.library.disc.Bytes.u8
import com.hawkynt.mediadroyd.library.disc.DiscImage.Entry
import com.hawkynt.mediadroyd.library.disc.DiscImage.Sectors

/**
 * UDF (ECMA-167 with OSTA's UDF 1.02–2.60), as DVD-Video and Blu-ray images carry it: the anchor at sector 256, the
 * volume descriptors it points to, one physical partition and — on Blu-ray (UDF 2.50) — the metadata partition laid
 * over it, the file set, then file entries and file identifiers down the tree. Converted from VideoLAN's libudfread
 * (LGPL-2.1-or-later; `ecma167.c`, `udf_volume.c`, `udfread.c`); unlike it, a metadata file spread over several
 * extents is mapped whole.
 */
internal object Udf {

    private const val TAG_PVD = 1
    private const val TAG_AVDP = 2
    private const val TAG_VDP = 3
    private const val TAG_PD = 5
    private const val TAG_LVD = 6
    private const val TAG_TD = 8
    private const val TAG_FSD = 256
    private const val TAG_FID = 257
    private const val TAG_AED = 258
    private const val TAG_FE = 261
    private const val TAG_EFE = 266

    private const val FILE_TYPE_DIRECTORY = 4
    private const val FILE_TYPE_METADATA = 250
    private const val FILE_TYPE_METADATA_MIRROR = 251

    private const val EXTENT_NEXT = 3
    private const val MAX_DEPTH = 16
    private const val MAX_VDS_BLOCKS = 256

    private const val METADATA_PARTITION = "*UDF Metadata Partition"

    /** The root folder of [sectors]' UDF file system; null when it has none this reader understands. */
    fun read(sectors: Sectors): Entry? {
        val anchor = anchor(sectors) ?: return null
        val volume = descriptors(sectors, u32le(anchor, 20), u32le(anchor, 16))
            ?: descriptors(sectors, u32le(anchor, 28), u32le(anchor, 24))
            ?: return null
        val partitions = Partitions.of(sectors, volume) ?: return null
        val fsd = partitions.block(volume.fileSet) ?: return null
        if (tag(fsd) != TAG_FSD) return null
        val root = LongAd.of(fsd, 400)
        return entry(sectors, partitions, "", root, 0)
    }

    // ----- volume structure ----------------------------------------------------------------------------------------

    /** The Anchor Volume Descriptor Pointer: at sector 256, else the last sector or 256 before it (UDF 2.60 2.2.3). */
    private fun anchor(sectors: Sectors): ByteArray? {
        val last = sectors.count - 1
        for (at in listOf(256L, last, last - 256)) {
            if (at < 0) continue
            val block = sectors.read(at) ?: continue
            if (tag(block) == TAG_AVDP) return block
        }
        return null
    }

    private class Volume(val partitionNumber: Int, val partitionStart: Long, val maps: ByteArray, val mapCount: Int,
        val fileSet: LongAd)

    /** The partition and logical volume descriptors of the sequence at [lba], [length] bytes long, followed on. */
    private fun descriptors(sectors: Sectors, lba: Long, length: Long): Volume? {
        var partition: ByteArray? = null
        var logical: ByteArray? = null
        var at = lba
        var end = lba + length / Sectors.SIZE
        var blocks = 0
        while (at < end && blocks++ < MAX_VDS_BLOCKS) {
            val block = sectors.read(at) ?: break
            when (tag(block)) {
                TAG_VDP -> {
                    at = u32le(block, 24)
                    end = at + u32le(block, 20) / Sectors.SIZE
                    continue
                }
                TAG_TD -> break
                // The descriptor with the highest sequence number wins (ECMA-167 3/8.4.3).
                TAG_PD -> if (partition == null || seq(block) >= seq(partition)) partition = block
                TAG_LVD -> if (logical == null || seq(block) >= seq(logical)) logical = block
                TAG_PVD -> Unit
            }
            at++
        }
        if (partition == null || logical == null) return null
        if (u32le(logical, 212) != Sectors.SIZE.toLong()) return null
        val mapLength = u32le(logical, 264).toInt().coerceIn(0, Sectors.SIZE - 440)
        return Volume(
            partitionNumber = u16le(partition, 22),
            partitionStart = u32le(partition, 188),
            maps = logical.copyOfRange(440, 440 + mapLength),
            mapCount = u32le(logical, 268).toInt(),
            fileSet = LongAd.of(logical, 248),
        )
    }

    private fun seq(block: ByteArray): Long = u32le(block, 16)

    /**
     * The logical volume's partitions by reference number: the physical one, and the metadata partition, a file in
     * it whose content holds the file system's descriptors (UDF 2.60 2.2.10).
     */
    private class Partitions(private val sectors: Sectors, private val start: Long) {
        private val metadata = HashMap<Int, List<Segment>>()
        private val physical = HashSet<Int>()

        /** The image sector holding block [lba] of partition [reference]; null where it maps nowhere. */
        fun sector(reference: Int, lba: Long): Long? {
            if (reference in physical) return start + lba
            val extents = metadata[reference] ?: return null
            var offset = lba * Sectors.SIZE
            for (extent in extents) {
                if (offset < extent.length) return (extent.offset + offset) / Sectors.SIZE
                offset -= extent.length
            }
            return null
        }

        fun block(at: LongAd): ByteArray? = sector(at.partition, at.lba)?.let { sectors.read(it) }

        companion object {
            fun of(sectors: Sectors, volume: Volume): Partitions? {
                val partitions = Partitions(sectors, volume.partitionStart)
                var at = 0
                for (index in 0 until volume.mapCount) {
                    if (at + 2 > volume.maps.size) break
                    val type = u8(volume.maps, at)
                    val length = u8(volume.maps, at + 1)
                    if (length < 2 || at + length > volume.maps.size) break
                    when {
                        type == 1 && length == 6 -> partitions.physical += index
                        type == 2 && length == 64 &&
                            Bytes.ascii(volume.maps, at + 5, 23) == METADATA_PARTITION -> {
                            val file = u32le(volume.maps, at + 40)
                            val mirror = u32le(volume.maps, at + 44)
                            partitions.metadataFile(sectors, volume.partitionStart, file, mirror)
                                ?.let { partitions.metadata[index] = it }
                        }
                    }
                    at += length
                }
                return partitions.takeIf { it.physical.isNotEmpty() }
            }
        }

        /** The metadata file's extents, from its own entry or — where that is unreadable — its mirror's. */
        private fun metadataFile(sectors: Sectors, start: Long, file: Long, mirror: Long): List<Segment>? {
            for (lba in listOf(file, mirror)) {
                val block = sectors.read(start + lba) ?: continue
                if (tag(block) != TAG_EFE && tag(block) != TAG_FE) continue
                val type = u8(block, 16 + 11)
                if (type != FILE_TYPE_METADATA && type != FILE_TYPE_METADATA_MIRROR) continue
                val physicalRef = physical.firstOrNull() ?: 0
                val node = Node.of(block) ?: continue
                val extents = node.allocations(physicalRef).mapNotNull { ad ->
                    if (ad.type != 0) null else Segment(sectors.image, (start + ad.lba) * Sectors.SIZE, ad.length)
                }
                if (extents.isNotEmpty()) return extents
            }
            return null
        }
    }

    // ----- files ---------------------------------------------------------------------------------------------------

    /** A long allocation descriptor (ECMA-167 4/14.14.2): [length] bytes at block [lba] of partition [partition]. */
    private data class LongAd(val length: Long, val lba: Long, val partition: Int, val type: Int = 0) {
        companion object {
            fun of(b: ByteArray, at: Int): LongAd {
                val raw = u32le(b, at)
                return LongAd(raw and 0x3fffffff, u32le(b, at + 4), u16le(b, at + 8), (raw ushr 30).toInt())
            }
        }
    }

    /** A file entry or extended file entry: what it is, how long, and where its allocation descriptors lie. */
    private class Node(val block: ByteArray, val fileType: Int, val length: Long, val adType: Int, val adStart: Int,
        val adLength: Int, val modifiedMs: Long) {

        /** Its content inline in the entry itself (ICB flag 3), or null when it has extents instead. */
        val inline: ByteArray? get() = if (adType == 3) block.copyOfRange(adStart, adStart + adLength) else null

        /** Its allocation descriptors as long ones, short ones taken in [partition]; continuations not yet followed. */
        fun allocations(partition: Int, from: ByteArray = block, start: Int = adStart, length: Int = adLength):
            List<LongAd> {
            val size = when (adType) {
                0 -> 8
                1 -> 16
                2 -> 20
                else -> return emptyList()
            }
            val out = ArrayList<LongAd>()
            var at = start
            while (at + size <= start + length && at + size <= from.size) {
                val raw = u32le(from, at)
                val extentLength = raw and 0x3fffffff
                val type = (raw ushr 30).toInt()
                if (extentLength == 0L && type == 0) break
                out += when (adType) {
                    0 -> LongAd(extentLength, u32le(from, at + 4), partition, type)
                    1 -> LongAd(extentLength, u32le(from, at + 4), u16le(from, at + 8), type)
                    else -> LongAd(extentLength, u32le(from, at + 12), u16le(from, at + 16), type)
                }
                at += size
            }
            return out
        }

        companion object {
            fun of(block: ByteArray): Node? {
                val extended = when (tag(block)) {
                    TAG_FE -> false
                    TAG_EFE -> true
                    else -> return null
                }
                val fileType = u8(block, 16 + 11)
                val adType = u16le(block, 16 + 18) and 7
                val eaLength = u32le(block, if (extended) 208 else 168).toInt()
                val adLength = u32le(block, if (extended) 212 else 172).toInt()
                val adStart = (if (extended) 216 else 176) + eaLength
                if (eaLength < 0 || adLength < 0 || adStart + adLength > block.size) return null
                return Node(block, fileType, u64le(block, 56), adType, adStart, adLength,
                    timestamp(block, if (extended) 92 else 84))
            }
        }
    }

    /** The entry [at] — a folder read down to [MAX_DEPTH], or a file — as the image lists it. */
    private fun entry(sectors: Sectors, partitions: Partitions, name: String, at: LongAd, depth: Int): Entry? {
        val node = partitions.block(at)?.let(Node::of) ?: return null
        val extents = extents(sectors, partitions, node, at.partition)
        if (node.fileType != FILE_TYPE_DIRECTORY) {
            val inline = node.inline
            val segments = if (inline != null) {
                // Content kept in the entry itself: the run of the entry's block it occupies.
                val sector = partitions.sector(at.partition, at.lba) ?: return null
                listOf(Segment(sectors.image, sector * Sectors.SIZE + node.adStart, node.length))
            } else {
                trim(extents, node.length)
            }
            return Entry(name, false, node.length, segments, node.modifiedMs)
        }
        if (depth >= MAX_DEPTH) return Entry(name, true, 0, emptyList(), node.modifiedMs)
        val content = node.inline ?: read(extents, node.length) ?: return null
        val children = identifiers(content).mapNotNull { (childName, icb) ->
            entry(sectors, partitions, childName, icb, depth + 1)
        }
        return Entry(name, true, 0, emptyList(), node.modifiedMs, children)
    }

    /** The image byte runs a node's content occupies, continuations followed; unrecorded runs read as zeros. */
    private fun extents(sectors: Sectors, partitions: Partitions, node: Node, partition: Int): List<Segment> {
        if (node.adType == 3) return emptyList()
        val out = ArrayList<Segment>()
        var pending = node.allocations(partition)
        var hops = 0
        while (pending.isNotEmpty()) {
            var next: List<LongAd> = emptyList()
            for (ad in pending) {
                when (ad.type) {
                    EXTENT_NEXT -> {
                        val block = partitions.block(ad) ?: continue
                        if (tag(block) == TAG_AED && hops++ < MAX_VDS_BLOCKS) {
                            next = node.allocations(ad.partition, block, 24, u32le(block, 20).toInt())
                        }
                    }
                    0 -> out += runs(sectors, partitions, ad)
                    else -> out += Segment(null, 0, ad.length)
                }
            }
            pending = next
        }
        return out
    }

    /** A recorded extent as image byte runs: one where its partition is contiguous, split where it is mapped. */
    private fun runs(sectors: Sectors, partitions: Partitions, ad: LongAd): List<Segment> {
        val out = ArrayList<Segment>()
        val blocks = (ad.length + Sectors.SIZE - 1) / Sectors.SIZE
        var block = 0L
        while (block < blocks) {
            val first = partitions.sector(ad.partition, ad.lba + block) ?: break
            var count = 1L
            while (block + count < blocks && partitions.sector(ad.partition, ad.lba + block + count) == first + count) {
                count++
            }
            val bytes = minOf(count * Sectors.SIZE, ad.length - block * Sectors.SIZE)
            out += Segment(sectors.image, first * Sectors.SIZE, bytes)
            block += count
        }
        return out
    }

    /** [segments] cut to [length] bytes: the last extent of a file runs to its block's end. */
    private fun trim(segments: List<Segment>, length: Long): List<Segment> {
        val out = ArrayList<Segment>()
        var left = length
        for (segment in segments) {
            if (left <= 0) break
            out += if (segment.length > left) segment.copy(length = left) else segment
            left -= minOf(segment.length, left)
        }
        return out
    }

    /** A directory's content, which is small enough to hold: its file identifiers. */
    private fun read(extents: List<Segment>, length: Long): ByteArray? {
        if (length > 16L shl 20) return null
        val out = java.io.ByteArrayOutputStream(length.toInt())
        SegmentStream(trim(extents, length), 0).use { it.copyTo(out) }
        return out.toByteArray()
    }

    /** The named, live entries of a directory's file identifiers (ECMA-167 4/14.4): parent and deleted left out. */
    private fun identifiers(content: ByteArray): List<Pair<String, LongAd>> {
        val out = ArrayList<Pair<String, LongAd>>()
        var at = 0
        while (at + 38 <= content.size) {
            if (u16le(content, at) != TAG_FID) break
            val characteristics = u8(content, at + 18)
            val nameLength = u8(content, at + 19)
            val icb = LongAd.of(content, at + 20)
            val useLength = u16le(content, at + 36)
            val nameAt = at + 38 + useLength
            if (nameAt + nameLength > content.size) break
            val deleted = characteristics and 0x04 != 0
            val parent = characteristics and 0x08 != 0
            if (!deleted && !parent && nameLength > 0) out += cs0(content, nameAt, nameLength) to icb
            at += (38 + useLength + nameLength + 3) and 3.inv()
        }
        return out
    }

    /** An OSTA CS0 name: a compression byte (8: one byte a character, 16: two, big-endian) and the characters. */
    private fun cs0(b: ByteArray, at: Int, length: Int): String = when (u8(b, at)) {
        16 -> String(b, at + 1, (length - 1) and 1.inv(), Charsets.UTF_16BE)
        else -> String(b, at + 1, length - 1, Charsets.ISO_8859_1)
    }

    /** A descriptor tag's identifier when its checksum holds (ECMA-167 3/7.2), else -1. */
    private fun tag(b: ByteArray): Int {
        if (b.size < 16) return -1
        val version = u16le(b, 2)
        if (version != 2 && version != 3) return -1
        var sum = 0
        for (i in 0 until 16) if (i != 4) sum += u8(b, i)
        if ((sum and 0xff) != u8(b, 4)) return -1
        return u16le(b, 0)
    }

    /** An ECMA-167 timestamp (1/7.3) in epoch milliseconds, its time zone applied; 0 when unset. */
    private fun timestamp(b: ByteArray, at: Int): Long {
        val year = u16le(b, at + 2)
        if (year == 0) return 0
        val zone = u16le(b, at) and 0xfff
        val offsetMinutes = if (zone == 0x801 || u16le(b, at) shr 12 != 1) 0 else (zone shl 20 shr 20)
        return runCatching {
            java.time.LocalDateTime.of(year, u8(b, at + 4), u8(b, at + 5), u8(b, at + 6), u8(b, at + 7), u8(b, at + 8))
                .toEpochSecond(java.time.ZoneOffset.ofTotalSeconds(offsetMinutes * 60)) * 1000
        }.getOrDefault(0L)
    }
}
