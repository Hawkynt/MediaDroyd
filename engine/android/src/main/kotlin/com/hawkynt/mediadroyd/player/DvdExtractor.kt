package com.hawkynt.mediadroyd.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.ts.Ac3Reader
import androidx.media3.extractor.ts.DtsReader
import androidx.media3.extractor.ts.ElementaryStreamReader
import androidx.media3.extractor.ts.H262Reader
import androidx.media3.extractor.ts.MpegAudioReader
import androidx.media3.extractor.ts.TsPayloadReader
import com.hawkynt.mediadroyd.library.disc.DiscStream
import com.hawkynt.mediadroyd.library.disc.DiscTitle
import com.hawkynt.mediadroyd.library.disc.DvdVideo

/**
 * A DVD title's program stream (disc.DiscTitles) for Media3, read as a DVD player reads it, which Media3's own
 * PsExtractor does not: private stream 1 split by its substream number — each AC-3 or DTS sound a track of its own,
 * not one track of all of them —, the subpictures as VobSub subtitle tracks with the title's palette, every track
 * named by the disc's tables (its language, its role). Time comes from the navigation packs: each VOBU's first
 * presentation time and its time into the cell, so a title whose cells restart their clocks still plays as one
 * timeline, and seeking goes by the title's time map to a VOBU's first pack.
 *
 * The pack and PES parsing follows Media3's PsExtractor (Apache-2.0); the elementary streams are Media3's own
 * readers. The navigation packs' layout is the DVD-Video structure's (PCI: `vobu_s_ptm` at 12, `e_eltm` at 24).
 */
@OptIn(UnstableApi::class)
class DvdExtractor(private val title: DiscTitle) : Extractor {

    private lateinit var output: ExtractorOutput
    private val readers = HashMap<Int, ElementaryStreamReader>()
    private val subpictures = HashMap<Int, TrackOutput>()
    private val spu = HashMap<Int, Spu>()
    private val audio = title.audio.associateBy { it.id }
    private val subtitles = title.subtitles.associateBy { it.id }
    private val packet = ParsableByteArray(MAX_PACKET)
    private val head = ByteArray(PACK_HEADER)
    private var tracksEnded = false
    private var bytesBeforeVideo = 0L

    // The current VOBU's clock: its first presentation time (90 kHz) and that moment in the title (µs); unknown until a
    // navigation pack has been read, after the start or a seek.
    private var vobuPts = -1L
    private var vobuTimeUs = 0L

    override fun sniff(input: ExtractorInput): Boolean = true

    override fun init(output: ExtractorOutput) {
        this.output = output
        // Every stream the disc lists is declared at once, with what the disc says of it: a subpicture first shows
        // seconds in, a second sound may start later, and Media3 waits for nothing it was told of.
        for (stream in title.audio) {
            val mime = audioMime(stream) ?: continue
            output.track(stream.id, C.TRACK_TYPE_AUDIO).format(
                Format.Builder()
                    .setId(stream.id.toString())
                    .setContainerMimeType(MimeTypes.VIDEO_PS)
                    .setSampleMimeType(mime)
                    .setChannelCount(stream.channels.takeIf { it > 0 } ?: Format.NO_VALUE)
                    .setSampleRate(DVD_SAMPLE_RATE)
                    .setLanguage(stream.language)
                    .setRoleFlags(roleFlags(stream))
                    .build(),
            )
        }
        val video = title.video
        for (stream in title.subtitles) {
            val track = output.track(stream.id, C.TRACK_TYPE_TEXT)
            track.format(
                Format.Builder()
                    .setId(stream.id.toString())
                    .setContainerMimeType(MimeTypes.VIDEO_PS)
                    .setSampleMimeType(MimeTypes.APPLICATION_VOBSUB)
                    .setLanguage(stream.language)
                    .setRoleFlags(roleFlags(stream))
                    .setSelectionFlags(if (stream.role == "forced") C.SELECTION_FLAG_FORCED else 0)
                    .setInitializationData(listOf(vobsubHeader(video?.width ?: 720, video?.height ?: 576)))
                    .build(),
            )
            subpictures[stream.id] = track
        }
        output.seekMap(TitleSeekMap(title))
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        if (!input.peekFully(head, 0, 4, true)) return end()
        if (head[0].toInt() != 0 || head[1].toInt() != 0 || head[2].toInt() != 1) {
            // Not on a start code: look for the next one.
            input.resetPeekPosition()
            input.skipFully(1)
            return Extractor.RESULT_CONTINUE
        }
        val code = head[3].toInt() and 0xff
        when (code) {
            PACK -> {
                input.peekFully(head, 4, PACK_HEADER - 4)
                input.resetPeekPosition()
                input.skipFully(PACK_HEADER + (head[13].toInt() and 0x07))
            }
            END -> input.skipFully(4)
            else -> {
                input.peekFully(head, 4, 2)
                input.resetPeekPosition()
                val length = 6 + (((head[4].toInt() and 0xff) shl 8) or (head[5].toInt() and 0xff))
                val position = input.position
                packet.reset(length)
                input.readFully(packet.data, 0, length)
                packet.setPosition(6)
                when (code) {
                    PRIVATE_2 -> navigation(position)
                    PRIVATE_1, in VIDEO_FIRST..VIDEO_LAST, in AUDIO_FIRST..AUDIO_LAST -> pes(code, length)
                }
                if (!tracksEnded) {
                    bytesBeforeVideo += length
                    if (bytesBeforeVideo > MAX_SEARCH) endTracks()
                }
            }
        }
        return Extractor.RESULT_CONTINUE
    }

    override fun seek(position: Long, timeUs: Long) {
        readers.values.forEach { it.seek() }
        spu.clear()
        vobuPts = -1
    }

    override fun release() = Unit

    private fun end(): Int {
        readers.values.forEach { it.endOfInputReached() }
        endTracks()
        return Extractor.RESULT_END_OF_INPUT
    }

    private fun endTracks() {
        if (tracksEnded) return
        tracksEnded = true
        output.endTracks()
    }

    /** A navigation pack's PCI: where the VOBU begins on the stream's clock and in the cell, so in the title. */
    private fun navigation(position: Long) {
        if (packet.bytesLeft() < 1 + PCI_E_ELTM + 4 || packet.readUnsignedByte() != 0) return
        val pci = packet.position
        val startPts = packet.data.let {
            ((it[pci + PCI_S_PTM].toLong() and 0xff) shl 24) or ((it[pci + PCI_S_PTM + 1].toLong() and 0xff) shl 16) or
                ((it[pci + PCI_S_PTM + 2].toLong() and 0xff) shl 8) or (it[pci + PCI_S_PTM + 3].toLong() and 0xff)
        }
        val intoCellMs = DvdVideo.time(packet.data, pci + PCI_E_ELTM)
        vobuPts = startPts
        vobuTimeUs = (title.pieceAt(position).timeMs + intoCellMs) * 1000
    }

    private fun pes(code: Int, length: Int) {
        val data = packet.data
        if (length < 9 || (data[6].toInt() and 0xc0) != 0x80) return
        val flags = data[7].toInt() and 0xff
        val headerEnd = 9 + (data[8].toInt() and 0xff)
        if (headerEnd > length) return
        val pts = if (flags and 0x80 != 0) pts(data, 9) else null
        var start = headerEnd
        var id = code
        if (code == PRIVATE_1) {
            if (start >= length) return
            id = data[start].toInt() and 0xff
            start += when (id) {
                in SUBPICTURE_FIRST..SUBPICTURE_LAST -> 1
                in AC3_FIRST..DTS_LAST -> 4
                else -> return // LPCM and the rest: no reader here.
            }
        }
        if (start > length) return
        // Nothing plays before the first navigation pack sets the clock (the start, or after a seek).
        if (vobuPts < 0) return
        val timeUs = pts?.let { vobuTimeUs + wrap(it - vobuPts) * 1000 / 90 } ?: C.TIME_UNSET
        if (id in SUBPICTURE_FIRST..SUBPICTURE_LAST) return subpicture(id, timeUs, start, length)
        val reader = readers[id] ?: create(id) ?: return
        packet.setPosition(start)
        packet.setLimit(length)
        reader.packetStarted(timeUs, TsPayloadReader.FLAG_DATA_ALIGNMENT_INDICATOR)
        reader.consume(packet)
        reader.packetFinished()
    }

    private fun create(id: Int): ElementaryStreamReader? {
        val stream = audio[id]
        val reader = when (id) {
            in VIDEO_FIRST..VIDEO_LAST -> H262Reader(MimeTypes.VIDEO_PS)
            in AC3_FIRST..AC3_LAST -> stream?.let { Ac3Reader(it.language, roleFlags(it), PS) }
            in DTS_FIRST..DTS_LAST -> stream?.let { DtsReader(it.language, roleFlags(it), DTS_HEADER, PS) }
            in AUDIO_FIRST..AUDIO_LAST -> stream?.let { MpegAudioReader(it.language, roleFlags(it), PS) }
            else -> null
        } ?: return null
        // The disc's id is the track's: the declared track is the one the reader writes to.
        reader.createTracks(output, TsPayloadReader.TrackIdGenerator(id, MAX_ID))
        readers[id] = reader
        if (id in VIDEO_FIRST..VIDEO_LAST) endTracks()
        return reader
    }

    /** A subpicture unit gathered from its packets — its first two bytes give its size — then one sample. */
    private fun subpicture(id: Int, timeUs: Long, start: Int, length: Int) {
        val track = subpictures[id] ?: return
        val data = packet.data
        var unit = spu[id]
        if (timeUs != C.TIME_UNSET && length - start >= 2) {
            val size = ((data[start].toInt() and 0xff) shl 8) or (data[start + 1].toInt() and 0xff)
            unit = Spu(timeUs, ByteArray(size)).also { spu[id] = it }
        }
        unit ?: return
        val count = minOf(length - start, unit.bytes.size - unit.filled)
        System.arraycopy(data, start, unit.bytes, unit.filled, count)
        unit.filled += count
        if (unit.filled < unit.bytes.size) return
        spu.remove(id)
        track.sampleData(ParsableByteArray(unit.bytes), unit.bytes.size)
        track.sampleMetadata(unit.timeUs, C.BUFFER_FLAG_KEY_FRAME, unit.bytes.size, 0, null)
    }

    private class Spu(val timeUs: Long, val bytes: ByteArray) {
        var filled = 0
    }

    /** VobSub's header as a `.idx` file has it: the picture's size and the title's 16 colours. */
    private fun vobsubHeader(width: Int, height: Int): ByteArray {
        val palette = title.palette.ifEmpty { List(16) { 0 } }.joinToString(", ") { "%06x".format(it and 0xffffff) }
        return "size: ${width}x$height\npalette: $palette\n".toByteArray()
    }

    /** The title's time map as Media3's: a time's seek point is the last one at or before it. */
    private class TitleSeekMap(private val title: DiscTitle) : SeekMap {
        override fun isSeekable() = title.seekPoints.isNotEmpty()

        override fun getDurationUs() = title.durationMs * 1000

        override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
            val point = title.seekPoint(timeUs / 1000)
            val first = SeekPoint(point.timeMs * 1000, point.position)
            val next = title.seekPoints.firstOrNull { it.timeMs > point.timeMs }
                ?: return SeekMap.SeekPoints(first)
            return SeekMap.SeekPoints(first, SeekPoint(next.timeMs * 1000, next.position))
        }
    }

    companion object {
        private const val PS = MimeTypes.VIDEO_PS
        private const val PACK = 0xBA
        private const val END = 0xB9
        private const val PRIVATE_1 = 0xBD
        private const val PRIVATE_2 = 0xBF
        private const val VIDEO_FIRST = 0xE0
        private const val VIDEO_LAST = 0xEF
        private const val AUDIO_FIRST = 0xC0
        private const val AUDIO_LAST = 0xDF
        private const val SUBPICTURE_FIRST = 0x20
        private const val SUBPICTURE_LAST = 0x3F
        private const val AC3_FIRST = 0x80
        private const val AC3_LAST = 0x87
        private const val DTS_FIRST = 0x88
        private const val DTS_LAST = 0x8F
        private const val MAX_ID = 0x100
        private const val PACK_HEADER = 14
        private const val MAX_PACKET = 6 + 0xffff
        private const val PCI_S_PTM = 12
        private const val PCI_E_ELTM = 24
        private const val DTS_HEADER = 4096
        private const val DVD_SAMPLE_RATE = 48_000
        // Tracks end once the picture has been found, or after this much without it.
        private const val MAX_SEARCH = 4L shl 20

        /** The MIME type Media3 decodes a disc sound as; null for one no reader here takes (LPCM). */
        fun audioMime(stream: DiscStream): String? = when (stream.codec) {
            "ac3" -> MimeTypes.AUDIO_AC3
            "dts" -> MimeTypes.AUDIO_DTS
            "mp2" -> MimeTypes.AUDIO_MPEG_L2
            else -> null
        }

        fun roleFlags(stream: DiscStream): Int = when (stream.role) {
            "commentary" -> C.ROLE_FLAG_COMMENTARY
            "forced" -> C.ROLE_FLAG_SUBTITLE
            "large", "children" -> C.ROLE_FLAG_EASY_TO_READ
            else -> 0
        }

        /** A 33-bit timestamp difference, across the clock's wrap. */
        private fun wrap(delta: Long): Long = when {
            delta > (1L shl 32) -> delta - (1L shl 33)
            delta < -(1L shl 32) -> delta + (1L shl 33)
            else -> delta
        }

        /** A PES header's 33-bit timestamp at [at]. */
        private fun pts(b: ByteArray, at: Int): Long =
            ((b[at].toLong() and 0x0e) shl 29) or ((b[at + 1].toLong() and 0xff) shl 22) or
                ((b[at + 2].toLong() and 0xfe) shl 14) or ((b[at + 3].toLong() and 0xff) shl 7) or
                ((b[at + 4].toLong() and 0xfe) shr 1)
    }
}

