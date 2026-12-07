package com.hawkynt.mediadroyd.player

/**
 * The files Media3 has a reader for but reads wrong, told from their first bytes, so that FFmpeg's demuxers take
 * them instead (README "Every container the player reads"):
 *
 * - an AVI that goes on past its first RIFF — OpenDML, the `AVIX` parts every AVI over 1–2 GB is written in: Media3
 *   knows only the legacy `idx1` index of the first part and ends playback where that part ends;
 * - an AVI whose MPEG sound (MP2, MP3) is stored as a byte stream cut into chunks across its frames: Media3 hands each
 *   chunk to the decoder as a frame, which FFmpeg's decoder rejects, and times the chunks by their count instead of
 *   their bytes; FFmpeg's demuxer parses the frames out of the stream. Told from the sound chunks of `movi` the header
 *   holds: one that does not open with a frame sync. (AC3 cut that way stays: AviAudioFraming puts its frames back.)
 * - an AVI whose picture Media3 would hand to no decoder: it maps only the FourCCs in [AVI_PICTURES] to one Android
 *   has (its `StreamFormatChunk`), drops DivX 3 (`DIV3`) and gives MS MPEG-4 and Motion JPEG types nothing decodes;
 * - a Matroska file whose picture Media3 does not read: of its codec IDs only those in [MATROSKA_PICTURES] reach a
 *   decoder — `V_MS/VFW/FOURCC` (XviD, DivX, H.264 stored the Video for Windows way) becomes `video/x-unknown` or
 *   `video/divx`, MPEG-1, Theora and RealVideo nothing that plays.
 *
 * The FourCCs and codec IDs are Media3 1.11.1's own, read from its `AviExtractor` and `MatroskaExtractor`.
 */
object FfmpegFirst {

    /** How many of a file's first bytes [reads] wants: an AVI's stream lists and a Matroska file's tracks. */
    const val HEADER_BYTES = 64 * 1024

    /** How many of a file's first bytes [isContainer] wants: RIFF, its size, and `AVI `. */
    const val CONTAINER_BYTES = 12

    /** The AVI picture FourCCs Media3 hands to a decoder Android has (H.264 or MPEG-4 Part 2). */
    private val AVI_PICTURES = setOf("DX50", "XVID", "xvid", "DIVX", "divx", "FMP4", "3VID", "H264", "AVC1", "avc1")

    /** The Matroska picture codec IDs Media3 reads and hands to a decoder Android has. */
    private val MATROSKA_PICTURES = setOf(
        "V_MPEG2",
        "V_MPEG4/ISO/SP",
        "V_MPEG4/ISO/ASP",
        "V_MPEG4/ISO/AP",
        "V_MPEG4/ISO/AVC",
        "V_MPEGH/ISO/HEVC",
        "V_VP8",
        "V_VP9",
        "V_AV1",
    )

    private val EBML_MAGIC = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())
    private val CLUSTER_ID = byteArrayOf(0x1F, 0x43, 0xB6.toByte(), 0x75)
    private const val CODEC_ID = 0x86

    /** OpenDML's super index: wLongsPerEntry, bIndexSubType, bIndexType, nEntriesInUse, dwChunkId, 3 reserved. */
    private const val SUPER_INDEX_HEADER = 24
    private const val SUPER_INDEX_ENTRY = 16
    private const val AVI_INDEX_OF_INDEXES = 0

    /** WAVEFORMATEX format tags of MPEG audio: WAVE_FORMAT_MPEG (Layer I/II) and WAVE_FORMAT_MPEGLAYER3. */
    private val MPEG_SOUND = setOf(0x0050, 0x0055)

    /** Whether FFmpeg's demuxers should read the file whose first bytes are [header] in Media3's place. */
    fun reads(header: ByteArray): Boolean = when {
        isAvi(header) -> aviNeedsFfmpeg(header)
        startsWith(header, EBML_MAGIC, 0) -> matroskaNeedsFfmpeg(header)
        else -> false
    }

    /**
     * Whether the file whose first bytes are [header] is an AVI or a Matroska / WebM file — never a bare MPEG audio
     * stream, though its first bytes hold the frames of its MP3 sound: Media3's MP3 reader, which looks for frame syncs
     * anywhere in them, must not take a file [reads] gave FFmpeg's demuxers.
     */
    fun isContainer(header: ByteArray): Boolean = isAvi(header) || startsWith(header, EBML_MAGIC, 0)

    // --- AVI ---------------------------------------------------------------------------------------------------------

    private fun isAvi(header: ByteArray) =
        header.size >= 12 && fourCc(header, 0) == "RIFF" && fourCc(header, 8) == "AVI "

    private fun aviNeedsFfmpeg(header: ByteArray): Boolean {
        val hdrl = children(header, 12, header.size).firstOrNull { it.isList("hdrl") } ?: return false
        val parts = children(header, hdrl.body + 4, hdrl.end)
        return goesOnPastFirstRiff(header, parts) || aviPictures(header, parts).any { it !in AVI_PICTURES } ||
            mpegSoundCut(header, parts)
    }

    /**
     * Whether a sound chunk of an MPEG audio stream in the `movi` the header holds opens with anything but a frame
     * sync (11 bits set). Chunks are `##wb`, `##` the stream's number in `hdrl`; `rec ` lists are looked into.
     */
    private fun mpegSoundCut(header: ByteArray, hdrlParts: List<Chunk>): Boolean {
        val mpegStreams = hdrlParts.filter { it.isList("strl") }.withIndex().filter { (_, strl) ->
            val parts = children(header, strl.body + 4, strl.end)
            val strh = parts.firstOrNull { it.id == "strh" && it.size >= 4 }
            val strf = parts.firstOrNull { it.id == "strf" && it.size >= 2 && it.body + 2 <= header.size }
            strh != null && strf != null && fourCc(header, strh.body) == "auds" && u16(header, strf.body) in MPEG_SOUND
        }.map { "%02dwb".format(it.index) }.toSet()
        if (mpegStreams.isEmpty()) return false
        val movi = children(header, 12, header.size).firstOrNull { it.isList("movi") } ?: return false
        return soundChunks(header, movi, mpegStreams).any { at ->
            header[at].toInt() and 0xFF != 0xFF || header[at + 1].toInt() and 0xE0 != 0xE0
        }
    }

    /** Where the data of each chunk of [ids] in [list] starts, for those the header holds the first two bytes of. */
    private fun soundChunks(header: ByteArray, list: Chunk, ids: Set<String>): List<Int> =
        children(header, list.body + 4, list.end).flatMap {
            when {
                it.isList("rec ") -> soundChunks(header, it, ids)
                it.id in ids && it.size >= 2 && it.body + 2 <= header.size -> listOf(it.body)
                else -> emptyList()
            }
        }

    /**
     * Whether OpenDML says the AVI goes on in further RIFFs: its `dmlh` counts more frames than the main header, which
     * counts the first RIFF's only, or a stream's super index (`indx`, an index of indexes) points past the first RIFF.
     * Padding after a lone RIFF — common, a few kilobytes up to the next cluster — says nothing either way.
     */
    private fun goesOnPastFirstRiff(header: ByteArray, hdrlParts: List<Chunk>): Boolean {
        val firstRiffEnd = 8 + u32(header, 4)
        val mainFrames = hdrlParts.firstOrNull { it.id == "avih" && it.size >= 20 && it.body + 20 <= header.size }
            ?.let { u32(header, it.body + 16) }
        val odmlFrames = hdrlParts.firstOrNull { it.isList("odml") }
            ?.let { odml -> children(header, odml.body + 4, odml.end) }
            ?.firstOrNull { it.id == "dmlh" && it.size >= 4 && it.body + 4 <= header.size }
            ?.let { u32(header, it.body) }
        if (mainFrames != null && odmlFrames != null && odmlFrames > mainFrames) return true
        return hdrlParts.filter { it.isList("strl") }
            .flatMap { children(header, it.body + 4, it.end) }
            .filter { it.id == "indx" }
            .any { superIndexReaches(header, it, firstRiffEnd) }
    }

    /** Whether the super index [indx] has an entry at or past [offset]. */
    private fun superIndexReaches(header: ByteArray, indx: Chunk, offset: Long): Boolean {
        val at = indx.body
        if (at + SUPER_INDEX_HEADER > indx.end || header[at + 3].toInt() != AVI_INDEX_OF_INDEXES) return false
        val entries = u32(header, at + 4)
        return (0 until entries).asSequence()
            .map { at + SUPER_INDEX_HEADER + it.toInt() * SUPER_INDEX_ENTRY }
            .takeWhile { it + 8 <= indx.end }
            .any { u64(header, it) >= offset }
    }

    /** The compression FourCC of every video stream in the AVI's `hdrl`, as far as [header] holds it. */
    private fun aviPictures(header: ByteArray, hdrlParts: List<Chunk>): List<String> =
        hdrlParts.filter { it.isList("strl") }.mapNotNull { strl ->
            val parts = children(header, strl.body + 4, strl.end)
            val strh = parts.firstOrNull { it.id == "strh" && it.size >= 4 } ?: return@mapNotNull null
            if (fourCc(header, strh.body) != "vids") return@mapNotNull null
            val strf = parts.firstOrNull { it.id == "strf" && it.size >= 20 } ?: return@mapNotNull null
            fourCc(header, strf.body + 16)
        }

    private class Chunk(val id: String, val body: Int, val size: Long, val header: ByteArray) {
        /** Where the chunk ends — clipped to the bytes at hand. */
        val end: Int get() = minOf(header.size.toLong(), body + size).toInt()

        fun isList(type: String) = id == "LIST" && size >= 4 && body + 4 <= header.size && fourCc(header, body) == type
    }

    /** The RIFF chunks from [from] to [until] that [header] holds whole, or at least their headers. */
    private fun children(header: ByteArray, from: Int, until: Int): List<Chunk> {
        val found = ArrayList<Chunk>()
        var at = from
        while (at + 8 <= until) {
            val size = u32(header, at + 4)
            found += Chunk(fourCc(header, at), at + 8, size, header)
            val next = at + 8 + size + (size and 1)
            if (next > until) break
            at = next.toInt()
        }
        return found
    }

    // --- Matroska ----------------------------------------------------------------------------------------------------

    /** Whether a picture codec ID before the first cluster is one Media3 does not take to a decoder. */
    private fun matroskaNeedsFfmpeg(header: ByteArray): Boolean {
        val end = indexOf(header, CLUSTER_ID).takeIf { it >= 0 } ?: header.size
        var at = 0
        while (at < end - 2) {
            codecIdAt(header, at, end)?.let { codec ->
                if (codec.startsWith("V_") && codec !in MATROSKA_PICTURES) return true
            }
            at++
        }
        return false
    }

    /** The CodecID element's string at [at] — the ID, a one-byte size and that many printable bytes — or null. */
    private fun codecIdAt(header: ByteArray, at: Int, end: Int): String? {
        if (header[at].toInt() and 0xFF != CODEC_ID) return null
        val sizeByte = header[at + 1].toInt() and 0xFF
        if (sizeByte and 0x80 == 0) return null
        val size = sizeByte and 0x7F
        if (size < 3 || at + 2 + size > end) return null
        val text = ByteArray(size) { header[at + 2 + it] }
        if (text.any { it < 0x20 || it > 0x7E }) return null
        return String(text, Charsets.US_ASCII)
    }

    // --- bytes -------------------------------------------------------------------------------------------------------

    private fun fourCc(bytes: ByteArray, at: Int): String =
        if (at + 4 > bytes.size) "" else String(bytes, at, 4, Charsets.ISO_8859_1)

    private fun u16(bytes: ByteArray, at: Int): Int = (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8)

    private fun u32(bytes: ByteArray, at: Int): Long =
        (0 until 4).fold(0L) { value, i -> value or ((bytes[at + i].toLong() and 0xFF) shl (8 * i)) }

    private fun u64(bytes: ByteArray, at: Int): Long = u32(bytes, at) or (u32(bytes, at + 4) shl 32)

    private fun startsWith(bytes: ByteArray, prefix: ByteArray, at: Int) =
        bytes.size >= at + prefix.size && prefix.indices.all { bytes[at + it] == prefix[it] }

    private fun indexOf(bytes: ByteArray, what: ByteArray): Int =
        (0..bytes.size - what.size).firstOrNull { startsWith(bytes, what, it) } ?: -1
}
