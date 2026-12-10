package com.hawkynt.mediadroyd.library.disc

import com.hawkynt.mediadroyd.library.Chapter
import com.hawkynt.mediadroyd.library.FsFile
import com.hawkynt.mediadroyd.library.disc.Bytes.u16be
import com.hawkynt.mediadroyd.library.disc.Bytes.u32be
import com.hawkynt.mediadroyd.library.disc.Bytes.u8

/**
 * A Blu-ray `BDMV` folder's titles, one per movie playlist (`PLAYLIST/nnnnn.mpls`): its play items — each a stretch
 * of a clip (`STREAM/nnnnn.m2ts`) from an in-time to an out-time, found in bytes through the clip's entry point map
 * (`CLIPINF/nnnnn.clpi`) —, its chapter marks, and the stream number table naming each sound and subtitle stream's
 * PID, codec and language. A damaged file is read from `BACKUP`.
 *
 * Converted from VideoLAN's libbluray (LGPL-2.1-or-later; `bdnav/mpls_parse.c`, `bdnav/clpi_parse.c`, the play item
 * cut of `bdnav/navigation.c`). The entry point search is simplified: one STC sequence a clip, as main features have.
 */
object BluRay {

    /** Bytes in a source packet: a 4-byte arrival time stamp before each 188-byte transport stream packet. */
    const val PACKET = 192

    /** Every playlist of the disc whose `BDMV` folder is [bdmv] as a title; empty when it is no Blu-ray. */
    fun titles(bdmv: FsFile): List<DiscTitle> {
        val folders = bdmv.listFiles()?.associateBy { it.name.uppercase() } ?: return emptyList()
        val playlists = folders["PLAYLIST"]?.listFiles().orEmpty()
            .filter { it.name.uppercase().endsWith(".MPLS") }
            .sortedBy { it.name }
        val streams = folders["STREAM"]?.listFiles().orEmpty().associateBy { it.name.uppercase() }
        val clips = HashMap<String, Clip?>()
        return playlists.mapNotNull { file ->
            val bytes = read(folders, "PLAYLIST", file.name, "MPLS") ?: return@mapNotNull null
            val playlist = runCatching { Playlist.parse(bytes) }.getOrNull() ?: return@mapNotNull null
            runCatching {
                title(file.name.substringBefore('.').toIntOrNull() ?: 0, playlist, streams) { name ->
                    clips.getOrPut(name) {
                        read(folders, "CLIPINF", "$name.clpi", "HDMV")
                            ?.let { runCatching { Clip.parse(it) }.getOrNull() }
                    }
                }
            }.getOrNull()
        }
    }

    /** A file of [folder] in `BDMV`, or its copy in `BDMV/BACKUP`, when it carries [signature]. */
    private fun read(folders: Map<String, FsFile>, folder: String, name: String, signature: String): ByteArray? {
        fun of(parent: FsFile?): ByteArray? {
            val file = parent?.listFiles()?.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: return null
            return readSmall(file)?.takeIf { it.size >= 40 && Bytes.ascii(it, 0, 4) == signature }
        }
        val backup = folders["BACKUP"]?.listFiles()?.firstOrNull { it.name.equals(folder, ignoreCase = true) }
        return of(folders[folder]) ?: of(backup)
    }

    private fun title(number: Int, playlist: Playlist, streams: Map<String, FsFile>, clip: (String) -> Clip?):
        DiscTitle? {
        val segments = ArrayList<Segment>()
        val pieces = ArrayList<DiscSeekPoint>()
        val seekPoints = ArrayList<DiscSeekPoint>()
        val itemStartMs = ArrayList<Long>()
        var timeMs = 0L
        var position = 0L
        for (item in playlist.items) {
            val file = streams["${item.clip}.M2TS"] ?: streams["${item.clip}.MTS"] ?: return null
            val packets = file.length() / PACKET
            val info = clip(item.clip)
            // As libbluray cuts: the first item and a seamless one (connection 5, 6) from the clip's start, so its
            // tables (PAT, PMT) before the first entry point come along; any other from the entry point before its in.
            val seamless = item.connection == 5 || item.connection == 6
            val first = if (segments.isEmpty() || seamless) {
                0L
            } else {
                info?.packetAt(item.inTime, before = true)?.coerceIn(0, packets) ?: 0L
            }
            val last = info?.packetAt(item.outTime, before = false)?.coerceIn(first, packets) ?: packets
            if (last <= first) continue
            itemStartMs += timeMs
            pieces += DiscSeekPoint(timeMs, position)
            info?.entries?.forEach { (pts, spn) ->
                if (pts >= item.inTime && pts < item.outTime && spn in first until last) {
                    seekPoints += DiscSeekPoint(timeMs + (pts - item.inTime) / 45, position + (spn - first) * PACKET)
                }
            }
            segments += Segment(file, first * PACKET, (last - first) * PACKET)
            position += (last - first) * PACKET
            timeMs += (item.outTime - item.inTime) / 45
        }
        if (segments.isEmpty()) return null
        val starts = playlist.marks.mapNotNull { (itemIndex, time) ->
            val item = playlist.items.getOrNull(itemIndex) ?: return@mapNotNull null
            val start = itemStartMs.getOrNull(itemIndex) ?: return@mapNotNull null
            start + (time - item.inTime).coerceAtLeast(0) / 45
        }.distinct().sorted()
        val chapters = starts.mapIndexed { i, start -> Chapter(start, starts.getOrNull(i + 1) ?: timeMs, "") }
        val stn = playlist.items.first().streams
        return DiscTitle(
            kind = DiscKind.BLU_RAY,
            number = number,
            durationMs = timeMs,
            chapters = chapters,
            video = stn.video,
            audio = stn.audio,
            subtitles = stn.subtitles,
            segments = segments,
            seekPoints = (pieces + seekPoints).sortedBy { it.timeMs }.distinctBy { it.timeMs },
            pieces = pieces,
        )
    }

    /**
     * A play item: [clip] played from [inTime] to [outTime] (45 kHz ticks) with its stream number table; [connection]
     * says how it joins the item before (1: not seamlessly, 5 and 6: seamlessly).
     */
    private class Item(val clip: String, val connection: Int, val inTime: Long, val outTime: Long,
        val streams: Streams)

    private class Streams(val video: DiscVideo?, val audio: List<DiscStream>, val subtitles: List<DiscStream>)

    /** A playlist file's items and its chapter marks (play item, time). */
    private class Playlist(val items: List<Item>, val marks: List<Pair<Int, Long>>) {
        companion object {
            fun parse(b: ByteArray): Playlist {
                val list = u32be(b, 8).toInt()
                val markAt = u32be(b, 12).toInt()
                val count = u16be(b, list + 6)
                var at = list + 10
                val items = ArrayList<Item>()
                repeat(count) {
                    val length = u16be(b, at)
                    items += item(b, at + 2)
                    at += 2 + length
                }
                val marks = (0 until u16be(b, markAt + 4)).mapNotNull { i ->
                    val m = markAt + 6 + i * 14
                    // Mark type 1: an entry mark, a chapter; 2 is a link point, no chapter.
                    if (u8(b, m + 1) != 1) null else u16be(b, m + 2) to u32be(b, m + 4)
                }
                return Playlist(items, marks)
            }

            private fun item(b: ByteArray, at: Int): Item {
                val clip = Bytes.ascii(b, at, 5)
                val multiAngle = u8(b, at + 10) and 0x10 != 0
                val inTime = u32be(b, at + 12)
                val outTime = u32be(b, at + 16)
                var stn = at + 32
                if (multiAngle) {
                    // The other angles' clips (10 bytes each) after their count and flags; the first angle plays.
                    stn += 2 + (u8(b, stn) - 1).coerceAtLeast(0) * 10
                }
                return Item(clip, u8(b, at + 10) and 0x0f, inTime, outTime, streams(b, stn))
            }

            /** The stream number table (STN): primary video, primary audio, then presentation graphics. */
            private fun streams(b: ByteArray, at: Int): Streams {
                val videos = u8(b, at + 4)
                val audios = u8(b, at + 5)
                val graphics = u8(b, at + 6)
                var p = at + 16
                val entries = ArrayList<Pair<Int, ByteArray>>()
                repeat(videos + audios + graphics) {
                    val entryLength = u8(b, p)
                    val type = u8(b, p + 1)
                    val pid = when (type) {
                        1 -> u16be(b, p + 2)
                        2 -> u16be(b, p + 4)
                        3, 4 -> u16be(b, p + 3)
                        else -> 0
                    }
                    p += 1 + entryLength
                    val attributeLength = u8(b, p)
                    entries += pid to b.copyOfRange(p + 1, p + 1 + attributeLength)
                    p += 1 + attributeLength
                }
                val video = entries.take(videos).firstOrNull()?.let { (_, a) -> video(a) }
                val audio = entries.drop(videos).take(audios).mapNotNull { (pid, a) -> audio(pid, a) }
                val subtitles = entries.drop(videos + audios).take(graphics).mapNotNull { (pid, a) ->
                    if (u8(a, 0) != 0x90) null else DiscStream(pid, "hdmv_pgs_subtitle", language(a, 1))
                }
                return Streams(video, audio, subtitles)
            }

            private fun video(a: ByteArray): DiscVideo {
                val codec = when (u8(a, 0)) {
                    0x01, 0x02 -> "mpeg2video"
                    0x1b -> "h264"
                    0x24 -> "hevc"
                    0xea -> "vc1"
                    else -> "unknown"
                }
                val (width, height) = when (u8(a, 1) shr 4) {
                    1, 3 -> 720 to 480
                    2, 7 -> 720 to 576
                    4, 6 -> 1920 to 1080
                    5 -> 1280 to 720
                    8 -> 3840 to 2160
                    else -> 0 to 0
                }
                val rate = when (u8(a, 1) and 0x0f) {
                    1 -> 24_000f / 1001
                    2 -> 24f
                    3 -> 25f
                    4 -> 30_000f / 1001
                    6 -> 50f
                    7 -> 60_000f / 1001
                    else -> 0f
                }
                return DiscVideo(codec, width, height, rate, 16f / 9)
            }

            private fun audio(pid: Int, a: ByteArray): DiscStream? {
                val codec = when (u8(a, 0)) {
                    0x80 -> "pcm_bluray"
                    0x81, 0xa1 -> "ac3"
                    0x82, 0x85, 0x86, 0xa2 -> "dts"
                    0x83 -> "truehd"
                    0x84 -> "eac3"
                    0x03, 0x04 -> "mp2"
                    else -> return null
                }
                val channels = when (u8(a, 1) shr 4) {
                    1 -> 1
                    3 -> 2
                    6 -> 6
                    12 -> 8
                    else -> 0
                }
                return DiscStream(pid, codec, language(a, 2), channels)
            }

            private fun language(a: ByteArray, at: Int): String? =
                if (at + 3 > a.size) null else Bytes.ascii(a, at, 3).lowercase().takeIf { it.length == 3 }
        }
    }

    /** A clip information file's entry points: (presentation time in 45 kHz ticks, source packet number). */
    private class Clip(val entries: List<Pair<Long, Long>>) {

        /** The packet to start at for [time] ([before]: the last entry point at or before it) or to end before. */
        fun packetAt(time: Long, before: Boolean): Long? {
            if (entries.isEmpty()) return null
            return if (before) {
                entries.lastOrNull { it.first <= time }?.second ?: 0L
            } else {
                entries.firstOrNull { it.first > time }?.second
            }
        }

        companion object {
            fun parse(b: ByteArray): Clip {
                val cpi = u32be(b, 16).toInt()
                if (cpi == 0 || u32be(b, cpi) == 0L) return Clip(emptyList())
                val map = cpi + 6
                val streams = u8(b, map + 1)
                if (streams == 0) return Clip(emptyList())
                // The first stream's map: the picture's, which is what playing starts from.
                val e = map + 2
                val word = u32be(b, e + 2)
                val coarseCount = ((word shr 2) and 0xffff).toInt()
                val fineCount = (((word and 3) shl 16) or u16be(b, e + 6).toLong()).toInt()
                val start = map + u32be(b, e + 8).toInt()
                val fineAt = start + u32be(b, start).toInt()
                val coarse = (0 until coarseCount).map { i ->
                    val c = start + 4 + i * 8
                    val bits = u32be(b, c)
                    Triple((bits shr 14).toInt(), bits and 0x3fff, u32be(b, c + 4))
                }
                val fine = (0 until fineCount).map { i ->
                    val bits = u32be(b, fineAt + i * 4)
                    ((bits shr 17) and 0x7ff) to (bits and 0x1ffff)
                }
                val entries = ArrayList<Pair<Long, Long>>()
                coarse.forEachIndexed { i, (ref, coarsePts, coarseSpn) ->
                    val end = coarse.getOrNull(i + 1)?.first ?: fine.size
                    for (j in ref until minOf(end, fine.size)) {
                        val (finePts, fineSpn) = fine[j]
                        val pts = ((coarsePts and 0x01L.inv()) shl 18) + (finePts shl 8)
                        entries += pts to (coarseSpn and 0x1ffffL.inv()) + fineSpn
                    }
                }
                return Clip(entries.sortedBy { it.first })
            }
        }
    }
}
