package com.hawkynt.mediadroyd.ui

import com.hawkynt.mediadroyd.engine.FakePlaybackEngine
import com.hawkynt.mediadroyd.engine.MediaRequest
import com.hawkynt.mediadroyd.engine.Track
import com.hawkynt.mediadroyd.library.Chapter
import com.hawkynt.mediadroyd.nfo.TimeRange
import com.hawkynt.mediadroyd.player.PlaybackMath
import com.hawkynt.mediadroyd.state.StateFile
import com.hawkynt.mediadroyd.state.StateStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The player's session, which both players play their queues by, over the engine contract's fake engine.
class PlayerSessionTest {

    private val store = StateStore(
        object : StateFile {
            override fun read(): String? = null

            override fun write(text: String) = Unit
        },
    )
    private val engine = FakePlaybackEngine(length = 600_000)
    private val queue = (1..3).map { Playable("Episode $it", null, "/show/e$it.mkv", null) }

    private fun session(autoAdvance: Boolean = true, skipping: Boolean = true, queue: List<Playable> = this.queue) =
        PlayerSession(queue, 0, store, engine, autoAdvance, skipping)

    private fun PlayerSession.play() {
        engine.open(MediaRequest(current.videoPath, startMs = begin(emptyList())))
    }

    @Test
    fun `random movies never run out, the next round joins the queue as one ends or Next is pressed`() {
        val rounds = ArrayDeque(listOf(listOf("b", "a"), listOf("a", "b"), listOf("b", "a")))
        val films = listOf("a", "b").map { Playable(it, null, "/films/$it.mkv", null) }
        val s = PlayerSession(films, 0, store, engine, autoAdvance = true, skipping = true) {
            rounds.removeFirst().map { name -> films.first { it.title == name } }
        }
        s.play()
        s.finishCurrent()
        assertEquals(1, s.index)
        s.finishCurrent()
        assertEquals(2, s.index)
        assertEquals(4, s.queue.size)
        assertFalse(s.finished)
        assertEquals("b", s.current.title)
        s.next()
        s.next()
        assertEquals(4, s.index)
        assertEquals(6, s.queue.size)
    }

    @Test
    fun `binge-watching plays the next episode when one ends, without it the queue is over`() {
        val binge = session()
        binge.play()
        binge.finishCurrent()
        assertEquals(1, binge.index)
        assertTrue(store.isWatched("/show/e1.mkv"))
        val single = session(autoAdvance = false)
        single.play()
        single.finishCurrent()
        assertEquals(0, single.index)
        assertTrue(single.finished)
    }

    @Test
    fun `repeat one plays the same video again, and the sleep timer's end of this video ends the queue`() {
        val s = session()
        s.play()
        s.repeat = PlaybackMath.Repeat.ONE
        engine.advance(10_000)
        s.finishCurrent()
        assertEquals(0, s.index)
        // The video's own jump, not the viewer's: a skip (a cast plays straight on through it).
        assertEquals("skip 0", engine.commands[engine.commands.size - 2])
        s.repeat = PlaybackMath.Repeat.OFF
        s.sleepAtEnd = true
        s.finishCurrent()
        assertTrue(s.finished)
        assertFalse(s.sleepAtEnd)
    }

    @Test
    fun `a video resumes where it was left, past a known intro, and keeps a resume point once it played long enough`() {
        store.saveResume("/show/e1.mkv", 20_000, 600_000)
        val withIntro = queue.mapIndexed { i, p -> if (i == 0) p.copy(intro = TimeRange(10_000, 60_000)) else p }
        val s = session(queue = withIntro)
        assertEquals(60_000, s.begin(emptyList()))
        engine.open(MediaRequest("/show/e1.mkv", startMs = 60_000))
        engine.advance(5_000)
        s.countPlayed(5_000, 1f)
        s.saveProgress()
        assertEquals(65_000L, store.resumeFor("/show/e1.mkv")?.positionMs)
        assertEquals(600_000L, store.resumeFor("/show/e1.mkv")?.durationMs)
        // A short look into an episode not begun is nothing to continue.
        s.next()
        engine.open(MediaRequest("/show/e2.mkv", startMs = s.begin(emptyList())))
        engine.advance(5_000)
        s.countPlayed(5_000, 1f)
        s.saveProgress()
        assertNull(store.resumeFor("/show/e2.mkv"))
    }

    @Test
    fun `intros are skipped and the credits end the video while skipping is on, never while it is off`() {
        val chapters = listOf(
            Chapter(0, 30_000, "Intro"),
            Chapter(30_000, 550_000, "Episode"),
            Chapter(550_000, 600_000, "Credits"),
        )
        val s = session()
        engine.open(MediaRequest(s.current.videoPath, startMs = 0))
        s.begin(chapters)
        engine.advance(1_000)
        assertEquals(30_000L, s.tick())
        // The video's own jump, not the viewer's: a skip, which a cast plays straight on through.
        assertEquals("skip 30000", engine.commands.last())
        engine.seekTo(560_000)
        // The credits end the video at once: watched, the next episode on, nothing played on towards the end (#509).
        val before = engine.commands.size
        assertNull(s.tick())
        assertEquals(1, s.index)
        assertTrue(store.isWatched("/show/e1.mkv"))
        assertTrue(engine.commands.drop(before).none { it.startsWith("seek") || it.startsWith("skip") })
        val off = session(skipping = false)
        engine.open(MediaRequest(off.current.videoPath, startMs = 0))
        off.begin(chapters)
        engine.advance(1_000)
        assertNull(off.tick())
        // The credits still count towards watched.
        engine.seekTo(560_000)
        off.saveProgress()
        assertTrue(store.isWatched("/show/e1.mkv"))
    }

    @Test
    fun `the clock is looked at again just as an intro or the credits begin, not a frame of them shown (#553)`() {
        val chapters = listOf(
            Chapter(0, 100_000, "Cold open"),
            Chapter(100_000, 130_000, "Intro"),
            Chapter(130_000, 550_000, "Episode"),
            Chapter(550_000, 600_000, "Credits"),
        )
        val s = session()
        engine.open(MediaRequest(s.current.videoPath, startMs = 0))
        s.begin(chapters)
        engine.advance(99_700)
        assertEquals(300L, s.waitMs(speed = 1f, tickMs = 500))
        engine.advance(300)
        assertEquals(130_000L, s.tick())
        engine.seekTo(549_900)
        assertEquals(50L, s.waitMs(speed = 2f, tickMs = 500))
        assertEquals(500L, session(skipping = false).waitMs(speed = 1f, tickMs = 500))
    }

    @Test
    fun `the next episode is not ended by the last one's credits while it is still being opened (#548)`() {
        val chapters = listOf(Chapter(0, 550_000, "Episode"), Chapter(550_000, 600_000, "Credits"))
        val s = session()
        engine.open(MediaRequest(s.current.videoPath, startMs = 0))
        s.begin(chapters)
        engine.seekTo(560_000)
        s.tick()
        assertEquals(1, s.index)
        // The next episode's chapters are still being read: the engine plays on in the last one's credits.
        repeat(4) {
            engine.advance(500)
            s.tick()
        }
        assertEquals(1, s.index)
        assertFalse(store.isWatched("/show/e2.mkv"))
    }

    @Test
    fun `credits a scene is hidden after are jumped over, the scene plays, the credits after it end the video`() {
        val chapters = listOf(
            Chapter(0, 500_000, "Episode"),
            Chapter(500_000, 560_000, "End credits"),
            Chapter(560_000, 580_000, "Post-credits scene"),
            Chapter(580_000, 600_000, "Credits"),
        )
        val s = session()
        engine.open(MediaRequest(s.current.videoPath, startMs = 0))
        s.begin(chapters)
        engine.seekTo(500_500)
        assertEquals(560_000L, s.tick())
        assertEquals("skip 560000", engine.commands.last())
        assertEquals(0, s.index)
        engine.seekTo(570_000)
        assertNull(s.tick())
        assertEquals(0, s.index)
        engine.seekTo(580_500)
        assertNull(s.tick())
        assertEquals(1, s.index)
    }

    @Test
    fun `the credits of the last video end the queue and stop the sound there, no credits playing on behind it`() {
        val chapters = listOf(Chapter(0, 550_000, "Episode"), Chapter(550_000, 600_000, "Credits"))
        val s = session(autoAdvance = false)
        engine.open(MediaRequest(s.current.videoPath, startMs = 0))
        s.begin(chapters)
        engine.seekTo(560_000)
        s.tick()
        assertTrue(s.finished)
        assertFalse(engine.isPlaying)
    }

    @Test
    fun `previous restarts a video a few seconds in, else goes back, chapters and repeats step as the keys ask`() {
        val s = session()
        s.play()
        s.next()
        val chapters = listOf(Chapter(0, 90_000, "One"), Chapter(90_000, 600_000, "Two"))
        engine.open(MediaRequest(s.current.videoPath, startMs = s.begin(chapters)))
        engine.advance(10_000)
        s.previous()
        assertEquals(1, s.index)
        assertEquals("Two", s.jumpChapter(true))
        assertEquals(90_000L, engine.positionMs)
        assertEquals("Repeat from 1:30 — press again where it should end", s.markRepeat())
        engine.advance(5_000)
        assertEquals("Repeating 1:30 – 1:35", s.markRepeat())
        engine.seekTo(1_000)
        s.previous()
        assertEquals(0, s.index)
    }

    @Test
    fun `subtitles start in the household's language until a track is picked by hand`() {
        val s = session()
        s.play()
        s.tracksChanged(engine.tracks, "deu")
        assertEquals("t2", engine.tracks.first { it.kind == Track.Kind.TEXT && it.selected }.id)
        s.manualTrackPick = true
        engine.select(Track.Kind.TEXT, "t1")
        s.tracksChanged(engine.tracks, "deu")
        assertEquals("t1", engine.tracks.first { it.kind == Track.Kind.TEXT && it.selected }.id)
    }

    @Test
    fun `the sleep timer fades the sound over its last seconds and pauses when it runs out`() {
        val s = session()
        s.play()
        s.sleepIn(15, nowMs = 1_000)
        assertFalse(s.sleepTick(1_000 + 15 * 60_000 - 5_000))
        assertEquals(0.5f, s.sleepVolume)
        assertEquals(1, PlaybackMath.sleepMinutesLeft(s.sleepLeftMs))
        assertTrue(s.sleepTick(1_000 + 15 * 60_000))
        assertFalse(engine.isPlaying)
        assertNull(s.sleepAtMs)
        assertEquals(1f, s.sleepVolume)
        s.sleepAtEndOfVideo()
        assertTrue(s.sleepAtEnd)
        s.sleepOff()
        assertFalse(s.sleepAtEnd)
    }
}
