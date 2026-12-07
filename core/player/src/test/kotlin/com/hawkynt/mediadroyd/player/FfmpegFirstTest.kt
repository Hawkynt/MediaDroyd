package com.hawkynt.mediadroyd.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class FfmpegFirstTest {

    // --- AVI ---------------------------------------------------------------------------------------------------------

    private fun le32(value: Long) = byteArrayOf(
        value.toByte(),
        (value shr 8).toByte(),
        (value shr 16).toByte(),
        (value shr 24).toByte(),
    )

    private fun chunk(id: String, body: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        write(id.toByteArray(Charsets.US_ASCII))
        write(le32(body.size.toLong()))
        write(body)
        if (body.size % 2 == 1) write(0)
    }.toByteArray()

    private fun list(type: String, vararg children: ByteArray): ByteArray =
        chunk("LIST", type.toByteArray(Charsets.US_ASCII) + children.fold(ByteArray(0)) { a, b -> a + b })

    /** A stream header of [type] (`vids`, `auds`): fccType, then fccHandler, then the rest of its 56 bytes. */
    private fun strh(type: String, handler: String) =
        chunk("strh", (type + handler).toByteArray(Charsets.US_ASCII) + ByteArray(48))

    /** A BITMAPINFOHEADER with [compression] at its offset 16. */
    private fun bitmapInfo(compression: String) =
        chunk("strf", ByteArray(16) + compression.toByteArray(Charsets.US_ASCII) + ByteArray(20))

    private fun waveFormat(tag: Int) = chunk("strf", byteArrayOf(tag.toByte(), (tag shr 8).toByte()) + ByteArray(16))

    private fun avih(totalFrames: Long) = chunk("avih", ByteArray(16) + le32(totalFrames) + ByteArray(36))

    /** OpenDML's super index with one entry, its standard index at [offset]. */
    private fun superIndex(offset: Long) = chunk(
        "indx",
        byteArrayOf(4, 0, 0, 0) + le32(1) + "00dc".toByteArray() + ByteArray(12) + le32(offset) + le32(offset shr 32) +
            le32(0x6020) + le32(3072),
    )

    /**
     * An AVI's first bytes: RIFF AVI, its first part [riffBody] bytes long, holding hdrl with [mainFrames] frames in
     * its main header, a video stream compressed as [compression] and an MP3 one; OpenDML where [odmlFrames] is given:
     * that many frames in its dmlh and the video's super index pointing at [indexAt].
     */
    private fun avi(
        compression: String,
        riffBody: Long = 1_000_000,
        mainFrames: Long = 1000,
        odmlFrames: Long? = null,
        indexAt: Long = 500_000,
        sound: Int = 0x55,
        movi: List<ByteArray> = emptyList(),
    ): ByteArray {
        val video = if (odmlFrames != null) {
            list("strl", strh("vids", "xvid"), bitmapInfo(compression), superIndex(indexAt))
        } else {
            list("strl", strh("vids", "xvid"), bitmapInfo(compression))
        }
        val audio = list("strl", strh("auds", ""), waveFormat(sound))
        val hdrl = if (odmlFrames != null) {
            list("hdrl", avih(mainFrames), video, audio, list("odml", chunk("dmlh", le32(odmlFrames) + ByteArray(244))))
        } else {
            list("hdrl", avih(mainFrames), video, audio)
        }
        return "RIFF".toByteArray(Charsets.US_ASCII) + le32(riffBody) + "AVI ".toByteArray(Charsets.US_ASCII) + hdrl +
            list("movi", *movi.toTypedArray())
    }

    /** MPEG audio's frame sync and the rest of a 128 kbit/s, 48 kHz Layer III header, then [rest] bytes. */
    private fun mpegFrameStart(rest: Int) = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x94.toByte(), 0x00) + ByteArray(rest)

    /** A picture chunk (`00dc`) and a sound chunk (`01wb`) holding [sound], as the movi list interleaves them. */
    private fun interleaved(vararg sound: ByteArray): List<ByteArray> =
        sound.flatMap { listOf(chunk("00dc", ByteArray(100) { 0x47 }), chunk("01wb", it)) }

    @Test
    fun `an XviD AVI in one RIFF stays with Media3`() {
        assertFalse(FfmpegFirst.reads(avi("XVID")))
    }

    @Test
    fun `an OpenDML AVI that is all in its first RIFF stays with Media3`() {
        assertFalse(FfmpegFirst.reads(avi("XVID", riffBody = 313_851_840, odmlFrames = 1000, indexAt = 313_000_000)))
    }

    @Test
    fun `an AVI going on past its first RIFF goes to FFmpeg, Media3 would stop where that ends`() {
        // Dumbo (1941).avi: the first RIFF ends at 0x7F0FC306, avih counts 69 581 frames, dmlh 91 777, and the
        // video's super index points at 0xA64EED2E on.
        assertTrue(
            FfmpegFirst.reads(
                avi("XVID", riffBody = 0x7F0FC2FE, mainFrames = 69_581, odmlFrames = 91_777, indexAt = 0xA64EED2E),
            ),
        )
    }

    @Test
    fun `either sign of OpenDML's further RIFFs is enough`() {
        assertTrue(FfmpegFirst.reads(avi("XVID", riffBody = 1_000_000, odmlFrames = 1001, indexAt = 500_000)))
        assertTrue(FfmpegFirst.reads(avi("XVID", riffBody = 1_000_000, odmlFrames = 1000, indexAt = 1_000_008)))
    }

    @Test
    fun `an AVI's picture Media3 reads stays with it, whatever case its FourCC is in where Media3 knows both`() {
        listOf("DX50", "XVID", "xvid", "DIVX", "divx", "FMP4", "3VID", "H264", "AVC1", "avc1").forEach {
            assertFalse(it, FfmpegFirst.reads(avi(it)))
        }
    }

    @Test
    fun `an AVI with DivX 3, MS MPEG-4 or Motion JPEG goes to FFmpeg, no decoder of Media3's plays them`() {
        listOf("DIV3", "div3", "MP43", "MP42", "MJPG", "WMV3", "dx50").forEach {
            assertTrue(it, FfmpegFirst.reads(avi(it)))
        }
    }

    @Test
    fun `an AVI whose MPEG sound comes a frame per chunk stays with Media3`() {
        val frames = interleaved(mpegFrameStart(380), mpegFrameStart(380), mpegFrameStart(380))
        assertFalse(FfmpegFirst.reads(avi("XVID", movi = frames)))
        assertFalse(FfmpegFirst.reads(avi("XVID", sound = 0x50, movi = frames)))
    }

    @Test
    fun `an AVI whose MPEG sound is cut into chunks across its frames goes to FFmpeg`() {
        // Sonic the Hedgehog (1993) s01e03.avi: half a second of MP3 in the first chunk, then 639–640 bytes a picture,
        // the frames running across them. Media3 hands each chunk to the decoder as one frame, which FFmpeg's rejects,
        // and times them by their count, not their bytes; FFmpeg's demuxer parses the frames out and times them right.
        val sonic = interleaved(
            mpegFrameStart(7996),
            byteArrayOf(0x90.toByte(), 0x08, 0x83.toByte(), 0xCA.toByte()) + ByteArray(635),
            byteArrayOf(0x68, 0x03, 0xF6.toByte(), 0x34) + ByteArray(635),
        )
        assertTrue(FfmpegFirst.reads(avi("DX50", movi = sonic)))
        assertTrue(FfmpegFirst.reads(avi("DX50", sound = 0x50, movi = sonic)))
    }

    @Test
    fun `chunks grouped in rec lists are looked into as well`() {
        val cut = interleaved(mpegFrameStart(100), ByteArray(104) { 0x11 })
        assertTrue(FfmpegFirst.reads(avi("XVID", movi = listOf(list("rec ", *cut.toTypedArray())))))
    }

    @Test
    fun `AC3 cut across chunks stays with Media3, its frames are put back together on the way`() {
        val cut = interleaved(byteArrayOf(0x0B, 0x77) + ByteArray(100), ByteArray(102) { 0x11 })
        assertFalse(FfmpegFirst.reads(avi("XVID", sound = 0x2000, movi = cut)))
    }

    @Test
    fun `a sound chunk the header holds only the start of says nothing`() {
        val frames = interleaved(mpegFrameStart(380), byteArrayOf(0x11) + ByteArray(380))
        val header = avi("XVID", movi = frames)
        assertFalse(FfmpegFirst.reads(header.copyOf(header.size - 381)))
    }

    @Test
    fun `a header cut short before the stream lists leaves the AVI with Media3`() {
        assertFalse(FfmpegFirst.reads(avi("DIV3").copyOf(40)))
    }

    // --- Matroska ----------------------------------------------------------------------------------------------------

    private val ebmlMagic = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())

    /** A CodecID element (0x86) holding [codec]. */
    private fun codecId(codec: String): ByteArray =
        byteArrayOf(0x86.toByte(), (0x80 or codec.length).toByte()) + codec.toByteArray(Charsets.US_ASCII)

    private fun matroska(vararg codecs: String, afterCluster: String? = null): ByteArray {
        val head = ebmlMagic + ByteArray(20) + codecs.fold(ByteArray(0)) { a, c -> a + ByteArray(7) + codecId(c) }
        val cluster = byteArrayOf(0x1F, 0x43, 0xB6.toByte(), 0x75)
        return head + cluster + (afterCluster?.let { ByteArray(9) + codecId(it) } ?: ByteArray(16))
    }

    @Test
    fun `a Matroska file of H264, HEVC, VP9 or AV1 stays with Media3`() {
        listOf("V_MPEG4/ISO/AVC", "V_MPEGH/ISO/HEVC", "V_VP9", "V_VP8", "V_AV1", "V_MPEG2", "V_MPEG4/ISO/ASP").forEach {
            assertFalse(it, FfmpegFirst.reads(matroska(it, "A_AC3", "S_TEXT/UTF8")))
        }
    }

    @Test
    fun `a Matroska file with its picture stored the Video for Windows way goes to FFmpeg`() {
        // Media3 gives XviD, DX50 and H264 there video/x-unknown, DIVX video/divx: no decoder plays either.
        assertTrue(FfmpegFirst.reads(matroska("V_MS/VFW/FOURCC", "A_MPEG/L3")))
    }

    @Test
    fun `a Matroska file of MPEG-1, Theora or RealVideo goes to FFmpeg, Media3 does not read the picture`() {
        listOf("V_MPEG1", "V_THEORA", "V_REAL/RV40").forEach {
            assertTrue(it, FfmpegFirst.reads(matroska(it, "A_MPEG/L2")))
        }
    }

    @Test
    fun `what looks like a codec in the clusters' data is not taken for one`() {
        assertFalse(FfmpegFirst.reads(matroska("V_MPEG4/ISO/AVC", afterCluster = "V_MPEG1")))
    }

    // --- never a bare MPEG audio stream ------------------------------------------------------------------------------

    @Test
    fun `an AVI or a Matroska file is a container, whatever MPEG frames its first bytes hold`() {
        // Sonic the Hedgehog (1993) s01e03.avi, turned down by Media3's AVI reader: Media3's MP3 reader found the frames
        // two kilobytes in and played the file as a bare MP3 — sound only, 4:44:46 long — before FFmpeg's demuxer got it.
        assertTrue(FfmpegFirst.isContainer(avi("DX50", movi = interleaved(mpegFrameStart(380), mpegFrameStart(380)))))
        assertTrue(FfmpegFirst.isContainer(matroska("V_MS/VFW/FOURCC", "A_MPEG/L3")))
    }

    @Test
    fun `an MP3 file is no container`() {
        assertFalse(FfmpegFirst.isContainer(byteArrayOf(0x49, 0x44, 0x33, 4, 0) + ByteArray(20)))
        assertFalse(FfmpegFirst.isContainer(mpegFrameStart(400) + mpegFrameStart(400)))
        assertFalse(FfmpegFirst.isContainer(ByteArray(0)))
    }

    // --- anything else -----------------------------------------------------------------------------------------------

    @Test
    fun `other files and short headers stay where they were`() {
        assertFalse(FfmpegFirst.reads(ByteArray(0)))
        assertFalse(FfmpegFirst.reads("RIFF".toByteArray()))
        assertFalse(FfmpegFirst.reads(byteArrayOf(0, 0, 0, 0x20) + "ftypisom".toByteArray()))
    }
}
