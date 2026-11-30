package com.hawkynt.mediadroyd.engine.desktop

import com.hawkynt.mediadroyd.engine.MediaRequest
import com.hawkynt.mediadroyd.engine.PlaybackTuning
import com.hawkynt.mediadroyd.engine.Track
import com.hawkynt.mediadroyd.engine.Tracks
import com.hawkynt.mediadroyd.player.PlaybackMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.pow

class DesktopPlaybackEngineTest {

    private fun fixture(name: String): String = File(requireNotNull(javaClass.getResource("/$name")).toURI()).path
    private val clip: String = fixture("clip.mp4")

    /**
     * A sound output whose played time the test moves on by hand; with a [bufferMs], as deep as JavaSoundSink's, a
     * write waits while that much is queued and not yet played.
     */
    private class ManualSink(private val bufferMs: Long? = null) : AudioSink {
        @Volatile var playedMs = 0L
        @Volatile var flushed = 0
        @Volatile var written = 0L
        @Volatile var peak = 0
        // Written since the last flush, in bytes.
        @Volatile private var queued = 0L
        private fun room(): Long = bufferMs?.let { (it + playedMs) * BYTES_PER_MS - queued } ?: Long.MAX_VALUE
        override fun open(sampleRate: Int, channels: Int) = Unit
        override fun write(pcm: ByteArray) {
            while (room() < pcm.size) Thread.sleep(1)
            peak = maxOf(peak, peakOf(pcm))
            written += pcm.size
            queued += pcm.size
            Thread.sleep(1)
        }
        override fun available(): Int = room().coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
        override fun playedMs(): Long = playedMs
        override fun pause() = Unit
        override fun resume() = Unit
        override fun flush() {
            flushed++
            playedMs = 0
            queued = 0
        }
        override var volume: Float = 1f
        override fun close() = Unit
    }

    private companion object {
        /** 16-bit stereo at MediaReader.SAMPLE_RATE. */
        const val BYTES_PER_MS = MediaReader.SAMPLE_RATE / 1000 * 4

        /** The loudest sample in 16-bit little-endian PCM. */
        fun peakOf(pcm: ByteArray): Int {
            var peak = 0
            for (i in 0 until pcm.size / 2) {
                val sample = (pcm[2 * i].toInt() and 0xFF) or (pcm[2 * i + 1].toInt() shl 8)
                peak = maxOf(peak, kotlin.math.abs(sample.toShort().toInt()))
            }
            return peak
        }
    }

    /** The loudest sample of a file's sound as decoded, untouched. */
    private fun decodedPeak(path: String): Int = MediaReader(path).use { r ->
        generateSequence { r.read() }.filterIsInstance<MediaReader.Sound>().maxOf { peakOf(it.pcm) }
    }

    /** Plays [path] with [tuning] to near its end into a sink and returns the loudest sample the sink was given. */
    private fun playedPeak(path: String, tuning: PlaybackTuning): Int {
        val sink = ManualSink()
        DesktopPlaybackEngine(tuning) { sink }.use { engine ->
            engine.open(MediaRequest(path))
            // The clock moved on by hand, so the pictures are taken and the reader goes on.
            waitFor {
                sink.playedMs += 20
                engine.picture()
                engine.durationMs > 0 && sink.written >= engine.durationMs * 48 * 4 * 9 / 10
            }
        }
        return sink.peak
    }

    /** As [waitFor], without a pause between the tries: for what shows only for a moment. */
    private fun readAll(condition: () -> Boolean) {
        val until = System.currentTimeMillis() + 5_000
        while (!condition()) check(System.currentTimeMillis() < until) { "timed out" }
    }

    private fun waitFor(condition: () -> Boolean) {
        val until = System.currentTimeMillis() + 5_000
        while (!condition()) {
            check(System.currentTimeMillis() < until) { "timed out" }
            Thread.sleep(5)
        }
    }

    @Test
    fun `the picture shown is the latest one due by the sound's clock`() {
        val sink = ManualSink()
        DesktopPlaybackEngine(PlaybackTuning.Mutable()) { sink }.use { engine ->
            engine.open(MediaRequest(clip))
            waitFor { engine.durationMs > 0 && engine.isPlaying }
            waitFor { engine.picture()?.ptsMs == 0L }
            sink.playedMs = 130
            waitFor { engine.picture()?.ptsMs == 120L }
            assertEquals(130L, engine.positionMs)
        }
    }

    @Test
    fun `a moment holds the picture shown, the one before, the two decoded after it and how far the clock is`() {
        val sink = ManualSink()
        DesktopPlaybackEngine(PlaybackTuning.Mutable()) { sink }.use { engine ->
            engine.open(MediaRequest(clip))
            waitFor { engine.picture()?.ptsMs == 0L }
            sink.playedMs = 90
            waitFor { engine.picture()?.ptsMs == 80L }
            sink.playedMs = 130
            waitFor { engine.moment()?.let { it.shown.ptsMs == 120L && it.after != null } == true }
            val moment = requireNotNull(engine.moment())
            assertEquals(80L, moment.previous?.ptsMs)
            assertEquals(160L, moment.next?.ptsMs)
            assertEquals(200L, moment.after?.ptsMs)
            assertEquals(0.25f, moment.phase, 1e-6f)
        }
    }

    @Test
    fun `asked for a moment a little ahead, the picture due by then is the one shown`() {
        // The screen asks half a refresh ahead (RefreshPeriod): a picture due within it shows at this refresh, not
        // a whole refresh late at the next.
        val sink = ManualSink()
        DesktopPlaybackEngine(PlaybackTuning.Mutable()) { sink }.use { engine ->
            engine.open(MediaRequest(clip))
            waitFor { engine.picture()?.ptsMs == 0L }
            sink.playedMs = 112
            waitFor { engine.moment()?.shown?.ptsMs == 80L }
            // Once decoded, the picture at 120 is due 8 ms ahead, where the clock alone still shows 80's.
            waitFor { engine.moment(aheadMs = 8)?.shown?.ptsMs == 120L }
            assertEquals(0f, requireNotNull(engine.moment(aheadMs = 8)).phase, 1e-6f)
            // The position itself stays the sound's.
            assertEquals(112L, engine.positionMs)
        }
    }

    @Test
    fun `with Film on, progressive pictures still come through, every one of a cycle without a repeat`() {
        val sink = ManualSink()
        DesktopPlaybackEngine(PlaybackTuning.Mutable()) { sink }.use { engine ->
            engine.film = true
            engine.open(MediaRequest(clip))
            waitFor { engine.picture() != null }
            sink.playedMs = 400
            waitFor { (engine.picture()?.ptsMs ?: 0L) >= 360L }
        }
    }

    @Test
    fun `a seek starts the clock and the pictures at the new time`() {
        val sink = ManualSink()
        DesktopPlaybackEngine(PlaybackTuning.Mutable()) { sink }.use { engine ->
            engine.open(MediaRequest(clip))
            waitFor { engine.isPlaying }
            engine.seekTo(1000)
            waitFor { sink.flushed > 0 && engine.picture()?.ptsMs == 1000L }
            assertEquals(1000L, engine.positionMs)
            sink.playedMs = 90
            waitFor { engine.picture()?.ptsMs == 1080L }
        }
    }

    @Test
    fun `from the moment a seek returns the position is its target until the sound from there plays`() {
        val sink = ManualSink()
        DesktopPlaybackEngine(PlaybackTuning.Mutable()) { sink }.use { engine ->
            engine.open(MediaRequest(clip))
            waitFor { engine.isPlaying && engine.picture() != null }
            sink.playedMs = 500
            waitFor { engine.picture()?.ptsMs == 480L }
            engine.seekTo(1520)
            // Read as the seek bar, the subtitles and libass read it, while the reader takes the seek in.
            val seen = mutableSetOf<Long>()
            readAll {
                seen += engine.positionMs
                engine.picture()?.ptsMs == 1520L
            }
            assertEquals(setOf(1520L), seen)
        }
    }

    @Test
    fun `without sound the clock starts at a seek's target, never from the time before it`() {
        // letterboxed.mp4: pictures only, 10 a second, a second long; its clock is the wall's.
        DesktopPlaybackEngine(PlaybackTuning.Mutable()) { ManualSink() }.use { engine ->
            engine.open(MediaRequest(fixture("letterboxed.mp4")))
            waitFor { engine.isPlaying && engine.picture() != null }
            engine.seekTo(500)
            val seen = mutableListOf<Long>()
            readAll {
                seen += engine.positionMs
                (engine.picture()?.ptsMs ?: 0L) >= 500L
            }
            assertEquals(500L, seen.first())
            // Held at the target until the first picture from there, then running on from it.
            assertTrue("$seen", seen.all { it in 500L..600L })
        }
    }

    @Test
    fun `a seek while paused shows the picture there at once, as a frame step needs`() {
        val sink = ManualSink()
        DesktopPlaybackEngine(PlaybackTuning.Mutable()) { sink }.use { engine ->
            engine.open(MediaRequest(clip), autoPlay = false)
            waitFor { engine.durationMs > 0 }
            assertEquals(25f, engine.frameRate, 0.001f)
            // Between two pictures: the one after it is the one to see, though the clock has not reached it.
            engine.seekTo(1001)
            waitFor { engine.picture()?.ptsMs == 1040L }
            assertEquals(1001L, engine.positionMs)
        }
    }

    @Test
    fun `nothing is shown before anything is open`() {
        DesktopPlaybackEngine(PlaybackTuning.Mutable()) { ManualSink() }.use { engine ->
            assertNull(engine.picture())
            assertEquals(0L, engine.durationMs)
            assertTrue(engine.tracks.isEmpty())
        }
    }

    @Test
    fun `a subtitle file beside the video is a track, and its line shows while it is due`() {
        val sink = ManualSink()
        val srt = MediaRequest.SubtitleFile(fixture("clip.de.srt"), null, "de", "Deutsch", forced = false)
        DesktopPlaybackEngine(PlaybackTuning.Mutable()) { sink }.use { engine ->
            engine.open(MediaRequest(clip, subtitles = listOf(srt)))
            waitFor { engine.isPlaying }
            val track = engine.tracks.single { it.kind == Track.Kind.TEXT }
            assertEquals(1, track.source)
            assertNull(engine.subtitle())
            engine.select(Track.Kind.TEXT, track.id)
            assertTrue(engine.tracks.single { it.kind == Track.Kind.TEXT }.selected)
            Thread.sleep(100) // the reader thread takes the switch in
            sink.playedMs = 300
            waitFor { engine.subtitle() == "First line" }
            sink.playedMs = 900
            waitFor { engine.subtitle() == null }
            engine.subtitlesOn = false
            sink.playedMs = 1200
            Thread.sleep(20)
            assertNull(engine.subtitle())
        }
    }

    @Test
    fun `a file's own subtitle stream shows the same way once picked`() {
        val sink = ManualSink()
        DesktopPlaybackEngine(PlaybackTuning.Mutable()) { sink }.use { engine ->
            engine.open(MediaRequest(fixture("subtitled.mkv")))
            waitFor { engine.isPlaying }
            val track = engine.tracks.single { it.kind == Track.Kind.TEXT }
            assertEquals(0, track.source)
            engine.select(Track.Kind.TEXT, track.id)
            // The stream picked is read again from where it plays, before the clock moves on.
            waitFor { sink.flushed > 0 }
            sink.playedMs = 1200
            // The pictures taken as the screen takes them: the reader stops a few pictures ahead, so without that
            // it never reaches the line at 1 s.
            waitFor {
                engine.picture()
                engine.subtitle() == "Second line\nwith two rows"
            }
        }
    }

    @Test
    fun `a second subtitle track shows beside the first, never the first's own`() {
        // two-subtitles.mkv: subtitled.mkv's German stream and an English one ("One", "Two") at the same times.
        val sink = ManualSink()
        DesktopPlaybackEngine(PlaybackTuning.Mutable()) { sink }.use { engine ->
            engine.open(MediaRequest(fixture("two-subtitles.mkv")))
            waitFor { engine.isPlaying }
            val (german, english) = engine.tracks.filter { it.kind == Track.Kind.TEXT }
            engine.select(Track.Kind.TEXT, german.id)
            engine.secondSubtitle = english.id
            assertEquals(english.id, Tracks.second(engine.tracks)?.id)
            Thread.sleep(100) // the reader thread takes the switches in
            // The pictures taken as the screen takes them, so the reading goes on.
            sink.playedMs = 300
            waitFor {
                engine.moment()
                engine.subtitle() == "First line" && engine.secondSubtitleLine() == "One"
            }
            sink.playedMs = 1200
            waitFor {
                engine.moment()
                engine.subtitle() == "Second line\nwith two rows" && engine.secondSubtitleLine() == "Two"
            }
            // The first's own track cannot be second; picked first, the second goes.
            engine.secondSubtitle = german.id
            assertNull(engine.secondSubtitle)
            engine.secondSubtitle = english.id
            engine.select(Track.Kind.TEXT, english.id)
            assertNull(engine.secondSubtitle)
            assertNull(Tracks.second(engine.tracks))
        }
    }

    @Test
    fun `the subtitle delay shows a file's lines beside the video later or sooner`() {
        val sink = ManualSink()
        val srt = MediaRequest.SubtitleFile(fixture("clip.de.srt"), null, "de", "Deutsch", forced = false)
        val tuning = PlaybackTuning.Mutable().apply { subtitleDelayMs = 500 }
        DesktopPlaybackEngine(tuning) { sink }.use { engine ->
            engine.open(MediaRequest(clip, subtitles = listOf(srt)))
            waitFor { engine.isPlaying }
            engine.select(Track.Kind.TEXT, engine.tracks.single { it.kind == Track.Kind.TEXT }.id)
            Thread.sleep(100)
            // Later: the line due at 0.2 s shows from 0.7 s, and lasts until 1.3 s.
            sink.playedMs = 300
            Thread.sleep(20)
            assertNull(engine.subtitle())
            sink.playedMs = 750
            waitFor { engine.subtitle() == "First line" }
            sink.playedMs = 1250
            assertEquals("First line", engine.subtitle())
            sink.playedMs = 1350
            waitFor { engine.subtitle() == null }
            // Sooner: the second line, due at 1 s, shows from 0.5 s.
            tuning.subtitleDelayMs = -500
            sink.playedMs = 200
            assertEquals("First line", engine.subtitle())
            sink.playedMs = 550
            assertEquals("Second line\nwith two rows", engine.subtitle())
        }
    }

    @Test
    fun `the subtitle delay shows a file's own subtitle stream later or sooner`() {
        val sink = ManualSink()
        val tuning = PlaybackTuning.Mutable().apply { subtitleDelayMs = 1_000 }
        DesktopPlaybackEngine(tuning) { sink }.use { engine ->
            engine.open(MediaRequest(fixture("subtitled.mkv")))
            waitFor { engine.isPlaying }
            engine.select(Track.Kind.TEXT, engine.tracks.single { it.kind == Track.Kind.TEXT }.id)
            // The stream picked is read again from where it plays.
            waitFor { sink.flushed > 0 }
            // Later: the first line, due at 0.2 to 0.8 s, shows at 1.2 s, where the second would be without it.
            sink.playedMs = 1200
            waitFor { engine.picture(); engine.subtitle() == "First line" }
            sink.playedMs = 2100
            // The pictures taken as they fall due, so the reader goes on to the lines after.
            waitFor { engine.picture(); engine.subtitle() == "Second line\nwith two rows" }
            // Sooner: once read, the second line shows before its time, and the first ends before its own.
            tuning.subtitleDelayMs = -200
            sink.playedMs = 900
            assertEquals("Second line\nwith two rows", engine.subtitle())
            sink.playedMs = 500
            assertEquals("First line", engine.subtitle())
            sink.playedMs = 650
            assertNull(engine.subtitle())
        }
    }

    // two-languages.mkv: one second of 64 × 36 testsrc and two AAC sounds tagged eng and deu, made with ffmpeg's lavfi.
    @Test
    fun `a video starts in the household's audio language where it has a track in it, as Media3 picks it`() {
        fun soundOf(language: String): String? =
            DesktopPlaybackEngine(PlaybackTuning.Mutable()) { ManualSink() }.use { engine ->
                engine.open(MediaRequest(fixture("two-languages.mkv"), audioLanguage = language), autoPlay = false)
                Tracks.of(engine.tracks, Track.Kind.AUDIO).single { it.selected }.language
            }
        assertEquals("eng", soundOf(""))
        assertEquals("deu", soundOf("de"))
        assertEquals("deu", soundOf("deu"))
        // None in it: the file's own default.
        assertEquals("eng", soundOf("fr"))
    }

    @Test
    fun `a sound file beside the video is a track, and once picked its sound plays with the pictures`() {
        val sink = ManualSink()
        DesktopPlaybackEngine(PlaybackTuning.Mutable()) { sink }.use { engine ->
            engine.open(MediaRequest(clip, audio = listOf(fixture("clip.en.ac3"))))
            waitFor { engine.isPlaying }
            val sound = engine.tracks.filter { it.kind == Track.Kind.AUDIO }
            assertEquals(listOf(0, 1), sound.map { it.source })
            assertEquals(listOf(true, false), sound.map { it.selected })
            engine.select(Track.Kind.AUDIO, sound[1].id)
            waitFor { sink.flushed > 0 }
            assertEquals(listOf(false, true), engine.tracks.filter { it.kind == Track.Kind.AUDIO }.map { it.selected })
            val before = sink.written
            waitFor { sink.written > before + 4 * 48_000 / 10 }
            sink.playedMs = 600
            waitFor { (engine.picture()?.ptsMs ?: 0) >= 560 }
        }
    }

    @Test
    fun `while the sound is switched back and forth, the tracks never show two sounds picked`() {
        val sink = ManualSink()
        DesktopPlaybackEngine(PlaybackTuning.Mutable()) { sink }.use { engine ->
            engine.open(MediaRequest(clip, audio = listOf(fixture("clip.en.ac3"))))
            waitFor { engine.isPlaying }
            val sound = engine.tracks.filter { it.kind == Track.Kind.AUDIO }.map { it.id }
            val switching = AtomicBoolean(true)
            val switcher = thread {
                var next = 1
                while (switching.get()) {
                    engine.select(Track.Kind.AUDIO, sound[next])
                    next = 1 - next
                    Thread.sleep(1)
                }
            }
            var most = 0
            val until = System.currentTimeMillis() + 800
            while (System.currentTimeMillis() < until && most < 2) {
                most = maxOf(most, engine.tracks.count { it.kind == Track.Kind.AUDIO && it.selected })
            }
            switching.set(false)
            switcher.join()
            assertEquals(1, most)
        }
    }

    @Test
    fun `at twice the speed the clock runs twice as fast as the sound played`() {
        val sink = ManualSink()
        DesktopPlaybackEngine(PlaybackTuning.Mutable()) { sink }.use { engine ->
            engine.open(MediaRequest(clip))
            waitFor { engine.isPlaying }
            engine.speed = 2f
            // Started again from where it was, the clock runs once the first picture from there has arrived.
            waitFor { sink.flushed > 0 && engine.picture() != null }
            val from = engine.positionMs
            sink.playedMs = 300
            assertEquals(from + 600, engine.positionMs)
            waitFor { engine.picture()?.ptsMs == (from + 600) / 40 * 40 }
        }
    }

    @Test
    fun `a speed nudge of a fraction of a percent carries the clock on, no seek, the pictures kept`() {
        val sink = ManualSink()
        DesktopPlaybackEngine(PlaybackTuning.Mutable()) { sink }.use { engine ->
            engine.open(MediaRequest(clip))
            waitFor { engine.isPlaying && engine.picture() != null }
            sink.playedMs = 200
            val flushes = sink.flushed
            val from = engine.positionMs
            engine.speed = 1.004f
            // Taken in by the reader: the clock goes on from where it stood, at the new pace.
            waitFor { engine.clockPace == 1.004f }
            assertEquals(from, engine.positionMs)
            sink.playedMs = 1_200
            assertEquals(from + 1_004L, engine.positionMs)
            assertEquals(flushes, sink.flushed)
        }
    }

    @Test
    fun `the loudness setting turns the sound down or up on its way to the output`() {
        val untouched = decodedPeak(clip)
        val quieter = playedPeak(clip, PlaybackTuning.Mutable().apply { loudnessDb = -20f })
        assertEquals(untouched / 10.0, quieter.toDouble(), 2.0)
        val louder = playedPeak(clip, PlaybackTuning.Mutable().apply { loudnessDb = 6f })
        assertTrue("$louder against $untouched", louder > untouched * 3 / 2)
    }

    @Test
    fun `clearer voices raise the clip's centred tone in the speech band on its way to the output`() {
        val untouched = decodedPeak(clip)
        val clearer = playedPeak(clip, PlaybackTuning.Mutable().apply { voiceBoostDb = 6f })
        assertTrue("$clearer against $untouched", clearer > untouched * 16 / 10)
    }

    @Test
    fun `the equalizer's preamp and bands reach the sound on its way to the output (#451)`() {
        val untouched = decodedPeak(clip)
        val raised = playedPeak(clip, PlaybackTuning.Mutable().apply { equalizerPreampDb = 6f })
        assertTrue("$raised against $untouched", raised > untouched * 16 / 10)
        val lowered = playedPeak(clip, PlaybackTuning.Mutable().apply { equalizerBandsDb = List(10) { -12f } })
        assertTrue("$lowered against $untouched", lowered < untouched * 6 / 10)
    }

    @Test
    fun `spoken subtitles are mixed in at the film's own time on the way to the output (#531)`() {
        val untouched = decodedPeak(clip)
        val times = ArrayList<Long>()
        val loud = PlaybackTuning.Mutable().apply {
            voiceOver = com.hawkynt.mediadroyd.engine.VoiceOver { samples, offset, frames, channels, rate, ptsMs ->
                assertEquals(2, channels)
                assertEquals(MediaReader.SAMPLE_RATE, rate)
                times += ptsMs
                for (i in offset until offset + frames * channels) samples[i] = 20_000
            }
        }
        val spoken = playedPeak(clip, loud)
        assertTrue("$spoken against $untouched", spoken >= 20_000)
        assertTrue("times $times", times.zipWithNext().all { (a, b) -> b >= a })
    }

    @Test
    fun `with even loudness a file plays at its ReplayGain`() {
        val tagged = fixture("replaygain.flac")
        val untouched = decodedPeak(tagged)
        val even = playedPeak(tagged, PlaybackTuning.Mutable().apply { normalizeLoudness = true })
        assertEquals(untouched * 10.0.pow(-7.5 / 20), even.toDouble(), 2.0)
        assertEquals(untouched, playedPeak(tagged, PlaybackTuning.Mutable()))
    }

    @Test
    fun `night mode lifts a quiet sound`() {
        val untouched = decodedPeak(clip)
        val night = playedPeak(clip, PlaybackTuning.Mutable().apply { nightMode = true })
        assertTrue("$night against $untouched", night > untouched * 3 / 2)
    }

    @Test
    fun `an audio delay moves the pictures against the sound`() {
        val sink = ManualSink()
        val tuning = PlaybackTuning.Mutable().apply { audioDelayMs = 200 }
        DesktopPlaybackEngine(tuning) { sink }.use { engine ->
            engine.open(MediaRequest(clip))
            waitFor { engine.isPlaying }
            // The sound later: the picture is ahead of what is heard.
            waitFor { engine.picture()?.ptsMs == 200L }
            assertEquals(0L, engine.positionMs)
            // The sound sooner: the picture waits, held back further than the few pictures usually decoded ahead.
            tuning.audioDelayMs = -400
            sink.playedMs = 800
            waitFor { engine.picture()?.ptsMs == 400L }
            sink.playedMs = 1000
            waitFor { engine.picture()?.ptsMs == 600L }
        }
    }

    @Test
    fun `a sound set later than the sound output holds still finds the picture due by the sound's clock`() {
        // Up to Android's +2.5 s, against an output a second deep, as JavaSoundSink is.
        for (delay in listOf(1_500, PlaybackMath.AUDIO_DELAY_LIMIT_MS)) {
            val sink = ManualSink(bufferMs = 1_000)
            val tuning = PlaybackTuning.Mutable().apply { audioDelayMs = delay }
            DesktopPlaybackEngine(tuning) { sink }.use { engine ->
                engine.open(MediaRequest(clip))
                waitFor { engine.isPlaying }
                // Due at a sound clock of t: the last picture at or before t + delay (the clip's last is at 1.96 s).
                fun due(t: Long) = minOf((t + delay) / 40 * 40, 1_960L)
                waitFor { engine.picture()?.ptsMs == due(0) }
                assertEquals(0L, engine.positionMs)
                sink.playedMs = 300
                waitFor { engine.picture()?.ptsMs == due(300) }
            }
        }
    }

    @Test
    fun `with Film on, a sound set later than the sound output holds still finds the picture due`() {
        val sink = ManualSink(bufferMs = 1_000)
        val tuning = PlaybackTuning.Mutable().apply { audioDelayMs = 1_500 }
        DesktopPlaybackEngine(tuning) { sink }.use { engine ->
            engine.film = true
            engine.open(MediaRequest(clip))
            waitFor { engine.isPlaying }
            // Film holds a few pictures and spreads a cycle's over its own time: a picture of the last cycle due.
            waitFor { (engine.picture()?.ptsMs ?: 0L) in 1_300L..1_500L }
            assertEquals(0L, engine.positionMs)
            sink.playedMs = 300
            waitFor { (engine.moment()?.shown?.ptsMs ?: 0L) in 1_600L..1_800L }
        }
    }
}
