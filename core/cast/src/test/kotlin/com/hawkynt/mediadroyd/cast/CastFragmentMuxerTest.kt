package com.hawkynt.mediadroyd.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mp4parser.IsoFile
import org.mp4parser.boxes.iso14496.part12.MovieFragmentBox
import org.mp4parser.boxes.iso14496.part12.TrackFragmentBaseMediaDecodeTimeBox
import org.mp4parser.tools.ByteBufferByteChannel
import java.nio.ByteBuffer

class CastFragmentMuxerTest {
    @Test
    fun `the shared initialization and both track fragments use the encoder clock`() {
        val config = CastFragmentMuxer.splitAnnexB(byteArrayOf(0, 0, 0, 1, 0x67, 100, 0, 42, 0, 0, 1, 0x68, 1))
        val muxer = CastFragmentMuxer(1920, 1080, config)
        val picture = listOf(CastFragmentMuxer.Sample(byteArrayOf(0, 0, 1, 0x65, 1), 2_000_000, key = true))
        val sound = listOf(CastFragmentMuxer.Sample(byteArrayOf(1, 2, 3), 2_000_000))

        IsoFile(ByteBufferByteChannel(ByteBuffer.wrap(muxer.initialization))).use { header ->
            assertEquals(listOf("ftyp", "moov"), header.boxes.map { it.type })
            assertEquals(2, header.movieBox.trackCount)
        }
        val media = muxer.segment(picture, sound, 2_016_667, streamStartUs = 6_000_000)
        IsoFile(ByteBufferByteChannel(ByteBuffer.wrap(media))).use { fragment ->
            val tracks = fragment.getBoxes(MovieFragmentBox::class.java)
            assertEquals(2, tracks.size)
            val starts = tracks.map {
                assertTrue(it.trackRunBoxes.single().dataOffset > it.size)
                it.getBoxes(TrackFragmentBaseMediaDecodeTimeBox::class.java, true).single().baseMediaDecodeTime
            }
            assertEquals(listOf(6_000_000L, 288_000L), starts)
        }
    }
}
