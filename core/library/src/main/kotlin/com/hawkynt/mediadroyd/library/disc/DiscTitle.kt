package com.hawkynt.mediadroyd.library.disc

import com.hawkynt.mediadroyd.library.Chapter

/** Which kind of disc a title comes from — and so how its bytes are laid out: DVD's MPEG program stream in 2048-byte
 * packs, Blu-ray's MPEG transport stream in 192-byte source packets. */
enum class DiscKind { DVD, BLU_RAY }

/**
 * A sound or subtitle stream of a disc title as the disc's own tables list it, which the streams themselves do not:
 * its [language] (ISO 639-1 on a DVD, ISO 639-2 on a Blu-ray; null where the disc names none) and what it is.
 * [id] finds it in the stream: a DVD's MPEG-PS stream id — `0x80`+n AC-3, `0x88`+n DTS, `0xA0`+n LPCM in private
 * stream 1, `0xC0`+n MPEG audio, `0x20`+n a subpicture —, a Blu-ray's transport stream PID.
 */
data class DiscStream(
    val id: Int,
    /** FFmpeg's name for its codec (`ac3`, `dts`, `mp2`, `pcm_dvd`, `truehd`, `eac3`, `dvd_subtitle`, …). */
    val codec: String,
    val language: String?,
    val channels: Int = 0,
    /** What it is for besides its language, where the disc says: `commentary`, `forced`, `large`, `children`. */
    val role: String? = null,
)

/** The title's picture as the disc describes it. */
data class DiscVideo(
    val codec: String,
    val width: Int,
    val height: Int,
    val frameRate: Float,
    /** Its display shape: 4:3 or 16:9 on a DVD. */
    val aspect: Float,
)

/**
 * A point to start reading from: the title's time [timeMs] begins at byte [position] of its stream — a DVD cell's
 * or time map entry's first pack, a Blu-ray play item's first packet.
 */
data class DiscSeekPoint(val timeMs: Long, val position: Long)

/**
 * One title of a disc — the film, for the one a library shows ([DiscTitles.mainTitle]) — as one stream of bytes:
 * [segments] laid end to end, read from the disc's own files (or the image's runs of them) with no menus in between.
 */
data class DiscTitle(
    val kind: DiscKind,
    /** Which title of the disc it is: a DVD's title number, a Blu-ray's playlist number. */
    val number: Int,
    val durationMs: Long,
    val chapters: List<Chapter>,
    val video: DiscVideo?,
    val audio: List<DiscStream>,
    val subtitles: List<DiscStream>,
    val segments: List<Segment>,
    /** Where reading may start for each time, in order; the title's first byte at 0 ms always among them. */
    val seekPoints: List<DiscSeekPoint>,
    /**
     * Where each of the title's pieces starts in time and bytes — a DVD's cells, a Blu-ray's play items — in order.
     * A piece's timestamps are its own: a DVD cell's navigation packs count the time elapsed in it.
     */
    val pieces: List<DiscSeekPoint>,
    /**
     * A DVD's subpicture colours, 16 of them as `0xRRGGBB`, from the title's program chain (its colour lookup table
     * in Y'CrCb, turned into RGB by BT.601); empty on a Blu-ray, whose subtitles carry their own.
     */
    val palette: List<Int> = emptyList(),
) {
    /** The length of the title's stream in bytes. */
    val length: Long get() = segments.sumOf { it.length }

    /** The piece byte [position] lies in: the last one starting at or before it. */
    fun pieceAt(position: Long): DiscSeekPoint =
        pieces.lastOrNull { it.position <= position } ?: pieces.firstOrNull() ?: DiscSeekPoint(0, 0)

    /** The seek point to start reading at for [timeMs]: the last at or before it. */
    fun seekPoint(timeMs: Long): DiscSeekPoint =
        seekPoints.lastOrNull { it.timeMs <= timeMs } ?: seekPoints.firstOrNull() ?: DiscSeekPoint(0, 0)

    /**
     * The language of the sound or subtitle stream FFmpeg's demuxer numbers [streamId] in the title's stream: on a
     * Blu-ray its PID, on a DVD its start code — the substream for private stream 1 (`0x80` AC-3, `0x20` a
     * subpicture), `0x1C0` and up for MPEG audio, which the IFO numbers from `0xC0`.
     */
    fun languageOf(streamId: Int): String? {
        val id = if (kind == DiscKind.DVD && streamId in 0x1C0..0x1DF) streamId and 0xff else streamId
        return (audio + subtitles).firstOrNull { it.id == id }?.language
    }
}
