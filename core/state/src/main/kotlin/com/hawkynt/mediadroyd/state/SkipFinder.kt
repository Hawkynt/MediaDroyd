package com.hawkynt.mediadroyd.state

import com.hawkynt.mediadroyd.nfo.TimeRange
import com.hawkynt.mediadroyd.player.CreditText
import com.hawkynt.mediadroyd.player.IntroCredits
import com.hawkynt.mediadroyd.player.PictureCues
import com.hawkynt.mediadroyd.player.TextReads

/**
 * Looks at the sound of the episodes around the one playing for their intros and credits (IntroCredits, #480), two
 * neighbours at a time, and keeps what it finds in the [store] (StateStore.saveFoundSkip) — found or not, so no video
 * is looked at twice. The episode playing comes first and its intro before anything else, from the two openings alone,
 * so it can still be skipped once it starts (or jumped out of at once, should it be playing already); then its credits,
 * then the next episode's. [print] fingerprints a video's opening (IntroCredits.openingMs from its start) or, where
 * `closing`, its closing (IntroCredits.closingMs); null where its sound cannot be read, and the video is then left to
 * be looked at another time. Where the sound finds nothing — or cannot be read — the [pictures] are looked at
 * (PictureCues, #492): both openings' frames for a shared intro, each closing's own frames for its credits — and where
 * those show no black and text frames, the closing's [text] (CreditText, #493): frames read every few seconds by the
 * platform's text recogniser. They are decoded only then. Each print and each video's frames are made once while this
 * finder lives; a closing's frames carry the text reader's own where the platform keeps them (PictureCues.closing,
 * #535), read by [recognise] without decoding them again — only the narrowing down decodes a few more. Finding blocks:
 * not on the main thread; keeping touches the store: on its thread.
 */
class SkipFinder(
    private val store: StateStore,
    private val pictures: (location: String, closing: Boolean) -> PictureCues.Frames? = { _, _ -> null },
    private val text: TextReads = { _, _ -> null },
    private val recognise: ((gray: ByteArray) -> List<CreditText.Line>?)? = null,
    private val log: (String) -> Unit = {},
    private val between: (location: String, fromMs: Long, toMs: Long, stepMs: Long) -> PictureCues.Frames? =
        { _, _, _, _ -> null },
    private val print: (location: String, closing: Boolean) -> IntroCredits.SoundPrint?,
) {
    /** What one step looks for. */
    enum class Part { INTRO, CREDITS }

    /** One step: the [part] of [a] and [b], looked at together. */
    data class Step(val part: Part, val a: String, val b: String)

    /** What a step found for one video: its intro, or where its credits begin; either null where nothing was. */
    class Found(val intro: TimeRange?, val credits: List<TimeRange> = emptyList()) {
        /** Where the credits begin, or null. */
        val creditsStartMs: Long? get() = credits.firstOrNull()?.startMs
    }

    // The prints made, by location and opening or closing: the four the steps around one episode use, and more.
    private val prints = object : LinkedHashMap<Pair<String, Boolean>, IntroCredits.SoundPrint>(8, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<Pair<String, Boolean>, IntroCredits.SoundPrint>,
        ) = size > CACHED
    }

    private fun printOf(location: String, closing: Boolean): IntroCredits.SoundPrint? =
        synchronized(prints) { prints[location to closing] }
            ?: timed("sound print", closing) { print(location, closing) }
                ?.also { made -> synchronized(prints) { prints[location to closing] = made } }

    // [made], its time logged: which kind of look, opening or closing, how long, and whether it gave anything.
    private fun <T> timed(what: String, closing: Boolean, made: () -> T?): T? {
        val began = System.nanoTime()
        return made().also {
            val part = if (closing) "closing" else "opening"
            val ms = (System.nanoTime() - began) / 1_000_000
            log("skips: $what of the $part in $ms ms: ${if (it == null) "none" else "made"}")
        }
    }

    // The frames decoded, by location and opening or closing: fewer, a closing's are some megabytes.
    private val frames = object : LinkedHashMap<Pair<String, Boolean>, PictureCues.Frames>(4, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<Pair<String, Boolean>, PictureCues.Frames>,
        ) = size > CACHED_FRAMES
    }

    private fun framesOf(location: String, closing: Boolean): PictureCues.Frames? =
        synchronized(frames) { frames[location to closing] }
            ?: timed("pictures", closing) { pictures(location, closing) }
                ?.also { made -> synchronized(frames) { frames[location to closing] = made } }

    /**
     * Around [index] of the [queue] (video locations in playing order), the steps still to take, in order: the video
     * itself — its intro, then its credits — then the next one the same way, so binge-watching starts the next episode
     * with its intro known. Credits are looked at with the next video (else the previous); an intro with the next one
     * first, and — while none is found — with the one before, then the one after that, up to [INTRO_PARTNERS]
     * neighbours, so a premiere without titles or a neighbour whose titles lie past its opening does not leave an
     * episode without its intro. Take one step at a time and ask again: each find decides the next. Where [alone] —
     * movies, which share no intro nor closing music with a neighbour (#555) — only the credits of the video and of the
     * next, each from its own closing ([Step.a] and [Step.b] the same).
     */
    fun steps(queue: List<String>, index: Int, alone: Boolean = false): List<Step> {
        if (alone) {
            return listOf(index, index + 1).mapNotNull { queue.getOrNull(it) }
                .filter { !looked(it, Part.CREDITS) }
                .map { Step(Part.CREDITS, it, it) }
        }
        if (queue.size < 2 || index !in queue.indices) return emptyList()
        fun partner(i: Int) = if (i + 1 < queue.size) i + 1 else i - 1
        return listOf(index, index + 1).filter { it < queue.size }.flatMap { i ->
            // Its intro known, it still tells its partner's, whose opening is not looked at yet.
            val intro = introPartner(queue, i) ?: queue[partner(i)].takeIf { !looked(it, Part.INTRO) }
            listOfNotNull(
                intro?.let { Step(Part.INTRO, queue[i], it) },
                Step(Part.CREDITS, queue[i], queue[partner(i)]),
            )
        }.filter { step ->
            step.a != step.b && (step.part == Part.INTRO || listOf(step.a, step.b).any { !looked(it, step.part) })
        }.distinct()
    }

    /**
     * The neighbour to compare [index]'s opening with next: none where its intro was found by this finder, or it was
     * compared with [INTRO_PARTNERS] neighbours (or all there are) in vain.
     */
    private fun introPartner(queue: List<String>, index: Int): String? {
        val location = queue[index]
        val kept = store.foundSkipFor(location)?.takeIf { store.hasLookedForSkips(location) }
        if (kept?.intro != null) return null
        val tried = kept?.introTried.orEmpty()
        if (tried.size >= INTRO_PARTNERS) return null
        return listOf(index + 1, index - 1, index + 2, index - 2).mapNotNull { queue.getOrNull(it) }
            .firstOrNull { it != location && it !in tried }
            // Looked at by this finder before it kept whom with (one neighbour): settled as it was.
            ?.takeIf { kept == null || tried.isNotEmpty() }
    }

    private fun looked(location: String, part: Part) = when (part) {
        Part.INTRO -> store.hasLookedForSkips(location)
        Part.CREDITS -> store.hasLookedForCredits(location)
    }

    /**
     * What [step] finds for each of its two videos, by their sound, else by their pictures; null where neither the
     * sound nor the pictures of both can be read. Blocks.
     */
    fun find(step: Step): Map<String, Found>? {
        val closing = step.part == Part.CREDITS
        // A video alone (a movie, #555): its credits from its own closing's pictures, else its text; no sound to match.
        if (step.a == step.b) {
            val seen = framesOf(step.a, true) ?: return null
            val spans = pictureSpans(step.a, seen).ifEmpty {
                CreditText.findSpans { at -> textOf(step.a, seen, at) }
            }
            dropText(step.a)
            return mapOf(step.a to Found(null, spans))
        }
        val a = printOf(step.a, closing)
        val b = if (a != null) printOf(step.b, closing) else null
        val heardBoth = a != null && b != null
        return if (closing) {
            // Every stretch of closing music both share, split by a scene of each one's own (#559).
            val heard = if (heardBoth) {
                IntroCredits.creditsStretches(a.items, a.startMs, b.items, b.startMs).takeIf { it.isNotEmpty() }
            } else {
                null
            }
            // Each closing's own pictures where the sound gave no credits: they need no neighbour.
            val seenA = if (heard == null) framesOf(step.a, true) else null
            val seenB = if (heard == null) framesOf(step.b, true) else null
            if (!heardBoth && seenA == null && seenB == null) return null
            // Then their text, where the pictures could be read but showed no black and text frames.
            fun read(location: String, seen: PictureCues.Frames?): List<TimeRange> = seen?.let {
                pictureSpans(location, it).ifEmpty { CreditText.findSpans { at -> textOf(location, it, at) } }
            }.orEmpty().also { dropText(location) }
            mapOf(
                step.a to Found(null, heard?.let { withPictures(step.a, it.map(Pair<TimeRange, *>::first)) }
                    ?: read(step.a, seenA)),
                step.b to Found(null, heard?.let { withPictures(step.b, it.map(Pair<*, TimeRange>::second)) }
                    ?: read(step.b, seenB)),
            )
        } else {
            val heard = if (heardBoth) {
                IntroCredits.intro(a.items, b.items)?.let { (x, y) -> x.shift(a.startMs) to y.shift(b.startMs) }
            } else {
                null
            }
            val seenA = if (heard == null) framesOf(step.a, false) else null
            val seenB = if (seenA != null) framesOf(step.b, false) else null
            if (!heardBoth && (seenA == null || seenB == null)) return null
            val intro = heard ?: if (seenA != null && seenB != null) PictureCues.intro(seenA, seenB) else null
            mapOf(step.a to Found(intro?.first), step.b to Found(intro?.second))
        }
    }

    // The credits [heard] in [location]'s closing music with what its pictures show (#551, #557): begun earlier where
    // their black and text frames run into them from at most [EARLIER_MS] before — credits whose first seconds lie
    // over each episode's own sound —, and split where the pictures show a scene between two stretches of credits
    // within the music, each picture edge to the frame; the music alone where the pictures show no credits in it.
    private fun withPictures(location: String, stretches: List<TimeRange>): List<TimeRange> {
        val shownWith = withPictures(location, stretches.first())
        // The music's later stretches where the pictures showed none of their own there (#559).
        val more = stretches.drop(1).filter { heard ->
            shownWith.none { it.startMs <= heard.endMs && it.endMs >= heard.startMs }
        }
        return (shownWith + more).sortedBy { it.startMs }
    }

    private fun withPictures(location: String, heard: TimeRange): List<TimeRange> {
        val seen = framesOf(location, true) ?: return listOf(heard)
        val spans = pictureSpans(location, seen)
        dropText(location)
        val first = spans.indexOfFirst { it.startMs <= heard.endMs && it.endMs >= heard.startMs }
        if (first < 0) return listOf(heard)
        val shown = spans[first]
        val start = shown.startMs.takeIf { it < heard.startMs && heard.startMs - it <= EARLIER_MS } ?: heard.startMs
        val next = spans.getOrNull(first + 1)
        // A scene within the music: the credits end where it begins; else where the music or the pictures end last.
        val end = if (next != null && next.startMs < heard.endMs) shown.endMs else maxOf(shown.endMs, heard.endMs)
        return listOf(TimeRange(start, end)) + spans.drop(first + 1).filter { it.startMs >= end }
    }

    // The stretches of credits [seen] shows (PictureCues.creditsSpans), each edge narrowed to the frame where the
    // platform decodes the second around it frame by frame ([between], #557): where the credits begin, and where a
    // scene after them begins — so the scene plays whole and not a frame of the credits shows.
    private fun pictureSpans(location: String, seen: PictureCues.Frames): List<TimeRange> {
        val endMs = seen.startMs + seen.frames.size * seen.stepMs
        val spans = PictureCues.creditsSpans(seen).filter { it.endMs >= endMs || readsAsCredits(seen, it) }
        return spans.map { span ->
            val start = if (span.startMs <= seen.startMs) {
                span.startMs
            } else {
                between(location, span.startMs - seen.stepMs, span.startMs, FINE_STEP_MS)
                    ?.let(PictureCues::creditsStartIn) ?: span.startMs
            }
            val end = if (span.endMs >= endMs) {
                span.endMs
            } else {
                between(location, span.endMs - seen.stepMs, span.endMs, FINE_STEP_MS)
                    ?.let(PictureCues::creditsEndIn) ?: span.endMs
            }
            TimeRange(start, end)
        }
    }

    // Whether a stretch of black and text frames [seen] shows with story after it reads as credits (#561): a dark
    // scene or a title card in the story looks the same, and the story after it would be taken for a hidden scene.
    // Its kept text frames read by [recognise]; taken as credits where the platform cannot tell.
    private fun readsAsCredits(seen: PictureCues.Frames, span: TimeRange): Boolean {
        val recognise = recognise ?: return true
        if (!seen.hasText) return true
        val frames = (seen.startMs until span.endMs step CreditText.STEP_MS)
            .filter { it >= span.startMs }
            .mapNotNull { seen.textAt(it) }
        if (frames.isEmpty()) return true
        return frames.any { frame -> recognise(frame)?.let(CreditText::isCredits) ?: true }
    }

    // The text at the times [at] gives: from the closing's own frames where they are kept, the rest decoded.
    private fun textOf(
        location: String,
        seen: PictureCues.Frames,
        at: (durationMs: Long) -> List<Long>,
    ): List<Pair<Long, List<CreditText.Line>>>? {
        val recognise = recognise
        if (recognise == null || !seen.hasText || seen.durationMs <= 0) {
            return timed("text", true) { text(location, at) }
        }
        val times = at(seen.durationMs)
        val kept = times.mapNotNull { time -> seen.textAt(time)?.let(recognise)?.let { time to it } }
        val rest = times - kept.map { it.first }.toSet()
        val more = if (rest.isEmpty()) emptyList() else timed("text", true) { text(location) { rest } } ?: emptyList()
        return (kept + more).sortedBy { it.first }.takeIf { it.isNotEmpty() || times.isEmpty() }
    }

    // A closing's text frames given back once it is read: only its small look frames stay cached.
    private fun dropText(location: String) = synchronized(frames) {
        frames[location to true]?.takeIf { it.hasText }?.let { frames[location to true] = it.withoutText() }
    }

    /**
     * Keeps what [step] found ([find]): the credits of each video not looked at before; the intro of each video whose
     * intro was not found yet — a find replaces an earlier none, never the other way round —, noting the neighbour it
     * was compared with.
     */
    fun keep(step: Step, found: Map<String, Found>) {
        for ((location, what) in found) {
            val before = store.foundSkipFor(location) ?: FoundSkip()
            if (step.part == Part.INTRO) {
                val current = store.hasLookedForSkips(location)
                if (current && before.intro != null) continue
                val other = if (location == step.a) step.b else step.a
                val tried = (if (current) before.introTried else emptyList()) + other
                store.saveFoundSkip(
                    location,
                    before.copy(
                        introStartMs = what.intro?.startMs,
                        introEndMs = what.intro?.endMs,
                        introVersion = FoundSkip.INTRO_VERSION,
                        introTried = if (what.intro != null) emptyList() else tried.distinct(),
                    ),
                )
                continue
            }
            if (looked(location, step.part)) continue
            store.saveFoundSkip(
                location,
                when (step.part) {
                    Part.INTRO -> before
                    Part.CREDITS -> before.copy(
                        creditsStartMs = what.credits.getOrNull(0)?.startMs,
                        creditsEndMs = what.credits.getOrNull(0)?.endMs,
                        moreCreditsStartMs = what.credits.getOrNull(1)?.startMs,
                        moreCreditsEndMs = what.credits.getOrNull(1)?.endMs,
                        laterCredits = what.credits.drop(2).flatMap { listOf(it.startMs, it.endMs) },
                        creditsLooked = true,
                        creditsVersion = FoundSkip.CREDITS_VERSION,
                    )
                },
            )
        }
    }

    /** Every step around [index] of the [queue] found and kept, one after the other, on this thread. */
    fun around(queue: List<String>, index: Int) {
        val taken = HashSet<Step>()
        while (true) {
            val step = steps(queue, index).firstOrNull { it !in taken } ?: break
            taken += step
            find(step)?.let { keep(step, it) }
        }
    }

    private fun TimeRange.shift(byMs: Long) = TimeRange(startMs + byMs, endMs + byMs)

    private companion object {
        // Prints kept: the four the steps around one episode use, and the next pair's.
        const val CACHED = 6

        // How many neighbours an opening is compared with before its episode counts as having no intro.
        const val INTRO_PARTNERS = 3

        // Frames kept: the two openings or closings of one step and the next one's.
        const val CACHED_FRAMES = 4

        // How much earlier than their music the credits' pictures may begin: more is the story's own text (#551).
        const val EARLIER_MS = 30_000L

        // The frames around a picture edge, one every this: about every frame of a film (#557).
        const val FINE_STEP_MS = 40L
    }
}
