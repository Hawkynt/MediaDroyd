package com.hawkynt.mediadroyd.library.disc

import com.hawkynt.mediadroyd.library.Chapter
import com.hawkynt.mediadroyd.library.FsFile
import com.hawkynt.mediadroyd.library.disc.Bytes.u16be
import com.hawkynt.mediadroyd.library.disc.Bytes.u32be
import com.hawkynt.mediadroyd.library.disc.Bytes.u8

/**
 * A DVD-Video `VIDEO_TS` folder's titles, read from its information files: the video manager (`VIDEO_TS.IFO`) lists
 * the titles and the title set each lives in; each title set's `VTS_nn_0.IFO` holds the program chains — cells with
 * their times and sector ranges in the set's `VTS_nn_1.VOB`, `VTS_nn_2.VOB`, … laid end to end —, the chapters (parts
 * of title), the time maps, and the sound and subpicture streams with their languages. A damaged `.IFO` is read from
 * its backup copy, the `.BUP`.
 *
 * Written from the DVD-Video structure as documented by the DVD-Video information pages (dvd.sourceforge.net,
 * "mpucoder") — libdvdread, which reads the same, is GPL and served only as the oracle: FFmpeg's `dvdvideo` demuxer
 * on libdvdread/libdvdnav gives the times, chapters and languages the tests expect.
 */
object DvdVideo {

    private const val SECTOR = 2048L
    private const val MAX_TITLE_VOBS = 9

    /** Every title of the disc whose `VIDEO_TS` folder is [videoTs]; empty when it is no DVD-Video. */
    fun titles(videoTs: FsFile): List<DiscTitle> {
        val files = videoTs.listFiles()?.associateBy { it.name.uppercase() } ?: return emptyList()
        val vmg = information(files, "VIDEO_TS", "DVDVIDEO-VMG") ?: return emptyList()
        val table = sector(vmg, 0xC4) ?: return emptyList()
        if (table + 8 > vmg.size) return emptyList()
        val sets = HashMap<Int, TitleSet?>()
        return (0 until u16be(vmg, table)).mapNotNull { i ->
            val at = table + 8 + i * 12
            if (at + 12 > vmg.size) return@mapNotNull null
            val set = u8(vmg, at + 6)
            val titleInSet = u8(vmg, at + 7)
            val titleSet = sets.getOrPut(set) { TitleSet.read(files, set) } ?: return@mapNotNull null
            runCatching { titleSet.title(i + 1, titleInSet) }.getOrNull()
        }
    }

    /** `<name>.IFO`, or its `.BUP` where the first is missing or not of [signature]. */
    private fun information(files: Map<String, FsFile>, name: String, signature: String): ByteArray? =
        listOf("$name.IFO", "$name.BUP").firstNotNullOfOrNull { file ->
            files[file]?.let(::readSmall)?.takeIf { it.size >= 0x400 && Bytes.ascii(it, 0, 12) == signature }
        }

    /** The byte offset of the table a sector pointer at [at] points to; null where there is none. */
    private fun sector(ifo: ByteArray, at: Int): Int? {
        val sector = u32be(ifo, at)
        if (sector == 0L || sector * SECTOR >= ifo.size) return null
        return (sector * SECTOR).toInt()
    }

    /**
     * A DVD time at [at] of [b] — hours, minutes, seconds and frames in BCD, the frame rate in the frame byte's top
     * bits — in milliseconds, as cells, program chains and navigation packs (their time into the cell) carry it.
     */
    fun time(b: ByteArray, at: Int): Long {
        fun bcd(v: Int) = (v shr 4) * 10 + (v and 0x0f)
        val frameByte = u8(b, at + 3)
        val fps = if (frameByte shr 6 == 3) 30_000.0 / 1001 else 25.0
        val seconds = (bcd(u8(b, at)) * 60L + bcd(u8(b, at + 1))) * 60 + bcd(u8(b, at + 2))
        return seconds * 1000 + (bcd(frameByte and 0x3f) * 1000 / fps).toLong()
    }

    /** One cell of a program chain: its time and the sectors of the title VOBs it occupies, the last included. */
    private class Cell(val durationMs: Long, val first: Long, val last: Long)

    private class Pgc(
        val cells: List<Cell?>,
        val programs: List<Int>,
        val audio: List<Int?>,
        val subpictures: List<Int?>,
        val palette: List<Int>,
    )

    private class TitleSet(
        private val ifo: ByteArray,
        /** The title VOBs, in order: one address space of sectors across them. */
        private val vobs: List<FsFile>,
    ) {
        private val vobLengths = vobs.map { it.length() }

        private val pgcs: List<Pgc?> by lazy {
            val table = sector(ifo, 0xCC) ?: return@lazy emptyList()
            (0 until u16be(ifo, table)).map { i ->
                runCatching { pgc(table + u32be(ifo, table + 8 + i * 8 + 4).toInt()) }.getOrNull()
            }
        }

        private val video: DiscVideo by lazy {
            val b0 = u8(ifo, 0x200)
            val b1 = u8(ifo, 0x201)
            val pal = (b0 shr 4) and 3 == 1
            val resolution = (b1 shr 3) and 7
            val height = (if (pal) 576 else 480) / (if (resolution == 3) 2 else 1)
            val width = when (resolution) {
                0 -> 720
                1 -> 704
                else -> 352
            }
            DiscVideo(
                codec = if ((b0 shr 6) and 3 == 0) "mpeg1video" else "mpeg2video",
                width = width,
                height = height,
                frameRate = if (pal) 25f else 30_000f / 1001,
                aspect = if ((b0 shr 2) and 3 == 3) 16f / 9 else 4f / 3,
            )
        }

        fun title(number: Int, titleInSet: Int): DiscTitle? {
            val parts = parts(titleInSet)
            if (parts.isEmpty()) return null
            val order = parts.map { it.first }.distinct()
            // The title's cells in playing order, each with where it starts in time and in the title's stream.
            val cellStarts = HashMap<Pair<Int, Int>, Long>()
            val pieces = ArrayList<DiscSeekPoint>()
            val segments = ArrayList<Segment>()
            val cellOfSector = ArrayList<Triple<LongRange, Long, Long>>() // sectors → (stream position, start ms)
            var timeMs = 0L
            var position = 0L
            for (pgcNumber in order) {
                val pgc = pgcs.getOrNull(pgcNumber - 1) ?: continue
                pgc.cells.forEachIndexed { index, cell ->
                    if (cell == null) return@forEachIndexed
                    cellStarts[pgcNumber to index + 1] = timeMs
                    pieces += DiscSeekPoint(timeMs, position)
                    cellOfSector += Triple(cell.first..cell.last, position, timeMs)
                    val cellSegments = bytes(cell.first, cell.last)
                    segments += cellSegments
                    position += cellSegments.sumOf { it.length }
                    timeMs += cell.durationMs
                }
            }
            if (segments.isEmpty()) return null
            val chapterStarts = parts.mapNotNull { (pgcNumber, program) ->
                val pgc = pgcs.getOrNull(pgcNumber - 1) ?: return@mapNotNull null
                val entry = pgc.programs.getOrNull(program - 1) ?: return@mapNotNull null
                // A chapter starting on another angle's cell starts with the next cell played.
                (entry..pgc.cells.size).firstNotNullOfOrNull { cellStarts[pgcNumber to it] }
            }.distinct().sorted()
            val chapters = chapterStarts.mapIndexed { i, start ->
                Chapter(start, chapterStarts.getOrNull(i + 1) ?: timeMs, "")
            }
            val first = pgcs.getOrNull(order.first() - 1)!!
            val seekPoints = (pieces + timeMap(order, cellOfSector)).sortedBy { it.timeMs }
                .fold(ArrayList<DiscSeekPoint>()) { kept, point ->
                    if (kept.isEmpty() || point.timeMs > kept.last().timeMs && point.position > kept.last().position) {
                        kept += point
                    }
                    kept
                }
            return DiscTitle(
                kind = DiscKind.DVD,
                number = number,
                durationMs = timeMs,
                chapters = chapters,
                video = video,
                audio = audio(first),
                subtitles = subpictures(first),
                segments = segments,
                seekPoints = seekPoints,
                pieces = pieces,
                palette = first.palette,
            )
        }

        /** The title's chapters (parts of title): each a program chain number and a program in it. */
        private fun parts(titleInSet: Int): List<Pair<Int, Int>> {
            val table = sector(ifo, 0xC8) ?: return emptyList()
            val count = u16be(ifo, table)
            if (titleInSet !in 1..count) return emptyList()
            val end = u32be(ifo, table + 4).toInt() + 1
            val start = u32be(ifo, table + 8 + (titleInSet - 1) * 4).toInt()
            val next = if (titleInSet < count) u32be(ifo, table + 8 + titleInSet * 4).toInt() else end
            return (start until next step 4).mapNotNull { at ->
                if (table + at + 4 > ifo.size) null else u16be(ifo, table + at) to u16be(ifo, table + at + 2)
            }
        }

        private fun pgc(at: Int): Pgc {
            val programCount = u8(ifo, at + 2)
            val cellCount = u8(ifo, at + 3)
            val programMap = at + u16be(ifo, at + 0xE6)
            val playback = at + u16be(ifo, at + 0xE8)
            val cells = (0 until cellCount).map { i ->
                val c = playback + i * 24
                val category = u8(ifo, c)
                // Of an angle block only the first angle's cells play (block type 1, the block's other cells).
                val otherAngle = (category shr 4) and 3 == 1 && (category shr 6) and 3 != 1
                if (otherAngle) null else Cell(time(ifo, c + 4), u32be(ifo, c + 8), u32be(ifo, c + 0x14))
            }
            val programs = (0 until programCount).map { u8(ifo, programMap + it) }
            val audio = (0 until 8).map { i ->
                val v = u16be(ifo, at + 0x0C + i * 2)
                if (v and 0x8000 == 0) null else (v shr 8) and 7
            }
            val wide = video.aspect > 1.5f
            val subpictures = (0 until 32).map { i ->
                val v = u32be(ifo, at + 0x1C + i * 4)
                if (v and 0x80000000L == 0L) null else u8(ifo, at + 0x1C + i * 4 + (if (wide) 1 else 0)) and 0x1f
            }
            val palette = (0 until 16).map { i ->
                val c = at + 0xA4 + i * 4
                rgb(u8(ifo, c + 1), u8(ifo, c + 2), u8(ifo, c + 3))
            }
            return Pgc(cells, programs, audio, subpictures, palette)
        }

        private fun audio(pgc: Pgc): List<DiscStream> = (0 until minOf(u16be(ifo, 0x202), 8)).mapNotNull { i ->
            val substream = pgc.audio.getOrNull(i) ?: return@mapNotNull null
            val a = 0x204 + i * 8
            val coding = (u8(ifo, a) shr 5) and 7
            val (id, codec) = when (coding) {
                0 -> 0x80 + substream to "ac3"
                2, 3 -> 0xC0 + substream to "mp2"
                4 -> 0xA0 + substream to "pcm_dvd"
                6 -> 0x88 + substream to "dts"
                else -> return@mapNotNull null
            }
            DiscStream(
                id = id,
                codec = codec,
                language = language(a, (u8(ifo, a) shr 2) and 3 == 1),
                channels = (u8(ifo, a + 1) and 7) + 1,
                role = if (u8(ifo, a + 5) in 3..4) "commentary" else null,
            )
        }

        private fun subpictures(pgc: Pgc): List<DiscStream> = (0 until minOf(u16be(ifo, 0x254), 32)).mapNotNull { i ->
            val stream = pgc.subpictures.getOrNull(i) ?: return@mapNotNull null
            val s = 0x256 + i * 6
            DiscStream(
                id = 0x20 + stream,
                codec = "dvd_subtitle",
                language = language(s, u8(ifo, s) and 3 == 1),
                role = when (u8(ifo, s + 5)) {
                    2, 6 -> "large"
                    3, 7 -> "children"
                    9 -> "forced"
                    13, 14, 15 -> "commentary"
                    else -> null
                },
            )
        }

        private fun language(at: Int, present: Boolean): String? {
            if (!present) return null
            val code = String(byteArrayOf(ifo[at + 2], ifo[at + 3]), Charsets.ISO_8859_1).lowercase()
            return code.takeIf { it.length == 2 && it.all { c -> c in 'a'..'z' } }
        }

        /**
         * The time map of each of the title's program chains, where there is one: a VOBU's first sector for every
         * time unit (a few seconds) into the chain, as seek points in the title's stream.
         */
        private fun timeMap(order: List<Int>, cells: List<Triple<LongRange, Long, Long>>): List<DiscSeekPoint> {
            val table = sector(ifo, 0xD4) ?: return emptyList()
            val out = ArrayList<DiscSeekPoint>()
            var chainStartMs = 0L
            for (pgcNumber in order) {
                val pgc = pgcs.getOrNull(pgcNumber - 1) ?: continue
                runCatching {
                    if (pgcNumber > u16be(ifo, table)) return@runCatching
                    val map = table + u32be(ifo, table + 8 + (pgcNumber - 1) * 4).toInt()
                    val unitMs = u8(ifo, map) * 1000L
                    if (unitMs == 0L) return@runCatching
                    for (k in 0 until u16be(ifo, map + 2)) {
                        val sector = u32be(ifo, map + 4 + k * 4) and 0x7fffffffL
                        val cell = cells.firstOrNull { sector in it.first } ?: continue
                        val position = cell.second + (sector - cell.first.first) * SECTOR
                        out += DiscSeekPoint(chainStartMs + (k + 1) * unitMs, position)
                    }
                }
                chainStartMs += pgc.cells.sumOf { it?.durationMs ?: 0L }
            }
            return out
        }

        /** Sectors [first]..[last] of the title VOBs as runs of the files holding them. */
        private fun bytes(first: Long, last: Long): List<Segment> {
            val out = ArrayList<Segment>()
            var start = first * SECTOR
            val end = (last + 1) * SECTOR
            var fileStart = 0L
            for ((i, vob) in vobs.withIndex()) {
                val fileEnd = fileStart + vobLengths[i]
                if (start < fileEnd && start < end) {
                    val until = minOf(end, fileEnd)
                    out += Segment(vob, start - fileStart, until - start)
                    start = until
                }
                fileStart = fileEnd
            }
            return out
        }

        companion object {
            fun read(files: Map<String, FsFile>, set: Int): TitleSet? {
                val name = "VTS_%02d".format(set)
                val ifo = information(files, "${name}_0", "DVDVIDEO-VTS") ?: return null
                val vobs = (1..MAX_TITLE_VOBS).map { files["${name}_$it.VOB"] }.takeWhile { it != null }.filterNotNull()
                if (vobs.isEmpty()) return null
                return TitleSet(ifo, vobs)
            }
        }
    }

    /** A colour lookup table entry (Y', Cr, Cb in video range) as 0xRRGGBB, by BT.601. */
    internal fun rgb(y: Int, cr: Int, cb: Int): Int {
        val luma = 1.164 * (y - 16)
        fun clamp(v: Double) = v.toInt().coerceIn(0, 255)
        val r = clamp(luma + 1.596 * (cr - 128))
        val g = clamp(luma - 0.813 * (cr - 128) - 0.391 * (cb - 128))
        val b = clamp(luma + 2.018 * (cb - 128))
        return (r shl 16) or (g shl 8) or b
    }
}
