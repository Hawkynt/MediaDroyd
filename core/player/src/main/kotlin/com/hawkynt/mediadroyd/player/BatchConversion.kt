package com.hawkynt.mediadroyd.player

import com.hawkynt.mediadroyd.library.MediaFiles
import java.io.File

/**
 * What a batch of the desktop's batch converter does to each of its files, any mix of: [removeLogos] (LogoFinder:
 * found from the film, filled in), [unblend] (Unblend: mixed frames replaced by a clean neighbour), [deinterlace] (one the
 * preparation bakes in, by its CPU reference, or Film: pulldown undone by the platform, BatchFilm), [denoise] (the stage's edge-preserving filter), [autoCorrect] (levels
 * and colour measured from the film, AutoColour), [interpolation] (an in-between network, doubling the frame rate) and
 * [upscaler] (a neural upscaler). They run in that order: logos removed and mixed frames replaced first, deinterlaced ([before]), cleaned and corrected on the
 * picture stage ([stage]), then the in-betweens made and every picture enlarged ([networks]).
 */
data class BatchSettings(
    val removeLogos: Boolean = false,
    val unblend: Boolean = false,
    val deinterlace: PictureAdjustment.Deinterlace = PictureAdjustment.Deinterlace.OFF,
    val denoise: Denoise = Denoise.OFF,
    val autoCorrect: Boolean = false,
    val interpolation: PictureAdjustment.Interpolation = PictureAdjustment.Interpolation.OFF,
    val upscaler: NeuralEnlarging.Choice? = null,
) {
    /** How hard the stage's denoising works: the noise slider's own steps (PictureAdjustment.noiseOfLevel). */
    enum class Denoise(val label: String, val level: Int) {
        OFF("Off", 0),
        LIGHT("Light", 1),
        MEDIUM("Medium", 2),
        STRONG("Strong", 3),
    }

    /** Nothing chosen: such a batch does not start. */
    val isEmpty: Boolean
        get() = !removeLogos && !unblend &&
            deinterlace == PictureAdjustment.Deinterlace.OFF && denoise == Denoise.OFF && !autoCorrect &&
            interpolation == PictureAdjustment.Interpolation.OFF && upscaler == null

    /** Pulldown undone first (BatchFilm), rather than deinterlaced. */
    val film: Boolean get() = deinterlace == PictureAdjustment.Deinterlace.FILM

    /** The first chain: the deinterlacing alone; null without one, or for [film]. */
    val before: PrepareRecipe?
        get() = if (deinterlace == PictureAdjustment.Deinterlace.OFF || film) {
            null
        } else {
            PrepareRecipe(deinterlace, fieldRate = false, PictureAdjustment.Interpolation.OFF, enlarger = null)
        }

    /** The second chain: the in-between network and the upscaler; null without either. */
    val networks: PrepareRecipe?
        get() = if (interpolation == PictureAdjustment.Interpolation.OFF && upscaler == null) {
            null
        } else {
            PrepareRecipe(PictureAdjustment.Deinterlace.OFF, fieldRate = false, interpolation, upscaler)
        }

    /** The picture the stage runs over every frame, with [correction] where auto-correct is chosen; null for none. */
    fun stage(correction: AutoColour.Correction): PictureAdjustment? {
        if (denoise == Denoise.OFF && !autoCorrect) return null
        val cleaned = PictureAdjustment(noise = PictureAdjustment.noiseOfLevel(denoise.level))
        return if (autoCorrect) correction.applyTo(cleaned) else cleaned
    }

    /** As the list says it: "BWDIF, Denoise strong, Auto-correct, RIFE, RealSR". */
    val label: String
        get() = listOfNotNull(
            "Remove logos".takeIf { removeLogos },
            "Unblend".takeIf { unblend },
            deinterlace.takeIf { it != PictureAdjustment.Deinterlace.OFF }?.label,
            denoise.takeIf { it != Denoise.OFF }?.let { "Denoise ${it.label.lowercase()}" },
            "Auto-correct".takeIf { autoCorrect },
            interpolation.takeIf { it != PictureAdjustment.Interpolation.OFF }?.label,
            upscaler?.label,
        ).joinToString(", ")

    companion object {
        /** The deinterlacers a batch offers: Film, and those the preparation bakes in. */
        val deinterlacers: List<PictureAdjustment.Deinterlace> = listOf(PictureAdjustment.Deinterlace.FILM) +
            PictureAdjustment.Deinterlace.entries.filter { it != PictureAdjustment.Deinterlace.OFF && PrepareRecipe.bakes(it) }

        /** The smooth motion a batch offers: the in-between networks. */
        val interpolations: List<PictureAdjustment.Interpolation> =
            PictureAdjustment.Interpolation.entries.filter { it.isNeural }

        /** The file a conversion of [source] makes: `Name (MediaDroyd).mkv` beside it, numbered where that exists. */
        fun output(source: File): File {
            val dir = source.absoluteFile.parentFile
            val name = source.nameWithoutExtension
            var n = 1
            while (true) {
                val candidate = File(dir, if (n == 1) "$name ($MARK).mkv" else "$name ($MARK $n).mkv")
                if (!candidate.exists()) return candidate
                n++
            }
        }

        private const val MARK = "MediaDroyd"
    }
}

/**
 * The batch converter's list: each file dropped onto it ([added]: videos only, each once), its [State] as the batch
 * runs it; [next] the first one waiting. Immutable: every change is a new list.
 */
data class BatchQueue(val items: List<Item> = emptyList(), private val lastId: Long = 0) {
    /** One file of the list, told apart by [id]. */
    data class Item(val id: Long, val location: String, val state: State = State.Waiting) {
        /** The file's name as the list shows it. */
        val name: String get() = location.substringAfterLast('/').substringAfterLast('\\')
    }

    /** How far a file is. */
    sealed class State {
        /** Not run yet. */
        data object Waiting : State()

        /** Under way, [fraction] of the film done. */
        data class Running(val fraction: Float) : State()

        /** Converted into [output]. */
        data class Done(val output: String) : State()

        /** Failed for [reason]; nothing was left behind. */
        data class Failed(val reason: String) : State()

        /** Stopped before it was done; nothing was left behind. */
        data object Stopped : State()
    }

    /**
     * The list with [locations] added at its end: videos only, one already listed and still to run is not listed
     * twice; one listed as finished, failed or stopped is waiting again.
     */
    fun added(locations: List<String>): BatchQueue {
        var list = items
        var id = lastId
        for (location in locations) {
            if (!MediaFiles.isVideo(location.substringAfterLast('/').substringAfterLast('\\'))) continue
            val listed = list.firstOrNull { it.location == location }
            if (listed == null) {
                list = list + Item(++id, location)
            } else if (listed.state !is State.Waiting && listed.state !is State.Running) {
                list = list.map { if (it.id == listed.id) it.copy(state = State.Waiting) else it }
            }
        }
        return BatchQueue(list, id)
    }

    /** The list without [id]; a file under way stays. */
    fun removed(id: Long): BatchQueue =
        copy(items = items.filterNot { it.id == id && it.state !is State.Running })

    /** The list with [id]'s state [state]. */
    fun with(id: Long, state: State): BatchQueue =
        copy(items = items.map { if (it.id == id) it.copy(state = state) else it })

    /** The first file waiting; null where none is. */
    fun next(): Item? = items.firstOrNull { it.state is State.Waiting }
}

/**
 * How far a conversion is, for the progress window: [fraction] of the film read, the [framesWritten] and how many a
 * second the last seconds wrote ([fps]), the time it has taken ([elapsedMs]) and, once a little is done, the time left
 * ([etaMs]: the time so far stretched over the film still to come); the newest picture read ([original]) and the
 * newest written ([converted]), for the previews.
 */
data class BatchProgress(
    val fraction: Float,
    val framesWritten: Int,
    val fps: Float,
    val elapsedMs: Long,
    val etaMs: Long?,
    val original: PrepareFrame?,
    val converted: PrepareFrame?,
) {
    /**
     * Keeps a conversion's figures as its frames are [read] and [written], [now] the progress as it stands; [due] when
     * the next report is wanted (twice a second, [reported] after each). [durationUs]: the film's length, 0 unknown;
     * [clock] in ms.
     */
    class Meter(private val durationUs: Long, private val clock: () -> Long = System::currentTimeMillis) {
        private val began = clock()
        private var readUs = 0L
        private var written = 0
        private var original: PrepareFrame? = null
        private var converted: PrepareFrame? = null
        private val times = ArrayDeque<Long>()
        private var reportedAt = Long.MIN_VALUE

        /** A frame decoded, at [frame]'s time. */
        fun read(frame: PrepareFrame) {
            original = frame
            readUs = maxOf(readUs, frame.timeUs)
        }

        /** A frame written. */
        fun written(frame: PrepareFrame) {
            converted = frame
            written++
            val t = clock()
            times.addLast(t)
            while (times.size > 2 && t - times.first() > SPEED_WINDOW_MS) times.removeFirst()
            if (original == null) readUs = maxOf(readUs, frame.timeUs)
        }

        /** Whether a report is due: none yet, or the last [REPORT_MS] ago. */
        fun due(): Boolean = reportedAt == Long.MIN_VALUE || clock() - reportedAt >= REPORT_MS

        /** A report went out now. */
        fun reported() {
            reportedAt = clock()
        }

        /** The progress as it stands. */
        fun now(): BatchProgress {
            val t = clock()
            val elapsed = t - began
            val fraction = if (durationUs > 0) (readUs.toFloat() / durationUs).coerceIn(0f, 1f) else 0f
            val fps = if (times.size < 2) 0f else (times.size - 1) * 1000f / (times.last() - times.first()).coerceAtLeast(1)
            val eta = if (fraction >= MIN_FRACTION && fraction < 1f) (elapsed * (1 - fraction) / fraction).toLong() else null
            return BatchProgress(fraction, written, fps, elapsed, eta, original, converted)
        }

        private companion object {
            /** The seconds the speed is taken over. */
            const val SPEED_WINDOW_MS = 5_000L

            /** How often the window hears. */
            const val REPORT_MS = 500L

            /** Under this share done, the time left is a guess not worth showing. */
            const val MIN_FRACTION = 0.005f
        }
    }
}

/** The picture stage run over a batch's frames, one at a time, in order. */
interface BatchStage : AutoCloseable {
    /** [frame] as the stage's picture has it, at its own size. */
    fun process(frame: PrepareFrame): PrepareFrame
}

/**
 * Film for a batch: telecined video's pulldown undone, frames in, the film's own frames out — each [add] answering
 * with the frames a finished cycle keeps (none meanwhile), [finish] with what is left once the video ends.
 */
interface BatchFilm {
    fun add(frame: PrepareFrame): List<PrepareFrame>

    fun finish(): List<PrepareFrame>
}

/** What a platform brings to a batch: a preparation's media, the picture stage and Film. */
interface BatchMedia : PrepareMedia {
    /** The stage running [picture] over frames; null where it cannot be set up. */
    fun stage(picture: PictureAdjustment): BatchStage?

    /** Film's pulldown undoing, fresh for one video; null where the platform has none. */
    fun film(): BatchFilm? = null
}

/**
 * Converts one file after another as a batch's [BatchSettings] say, with [media]: auto-correct's frames measured
 * first, then every frame decoded, deinterlaced, run over the stage and through the networks and encoded into one
 * part, joined with the original's sound and subtitles into the file made. A file that fails, or is [stop]ped, leaves
 * nothing behind.
 */
class BatchRunner(private val media: BatchMedia) {
    /** A conversion asked to [stop]. */
    class Stopped : Exception("Stopped")

    @Volatile
    private var stopAsked = false

    /** Asks the conversion under way to stop after the frame it is on. */
    fun stop() {
        stopAsked = true
    }

    /**
     * [location] converted as [settings] say into [out]; [progress] hears how far it is twice a second (BatchProgress),
     * and once more when it is done.
     * Throws [Stopped] where stopped, PrepareFailed or another exception where it failed — [out] then not made.
     */
    fun convert(location: String, settings: BatchSettings, out: File, progress: (BatchProgress) -> Unit) {
        stopAsked = false
        val part = File(out.path + ".part.mkv").also { it.delete() }
        try {
            val meter = run(location, settings, out, part, progress)
            progress(meter.now().copy(fraction = 1f, etaMs = 0))
        } catch (e: Throwable) {
            out.delete()
            throw e
        } finally {
            part.delete()
        }
    }

    private fun run(
        location: String,
        settings: BatchSettings,
        out: File,
        part: File,
        progress: (BatchProgress) -> Unit,
    ): BatchProgress.Meter {
        val durationUs = runCatching { media.durationUs(location) }.getOrDefault(0L)
        val correction = if (settings.autoCorrect) AutoColour.measure(samples(location, durationUs)) else {
            AutoColour.Correction.None
        }
        val logos = if (settings.removeLogos) logos(location, durationUs) else null
        val unblend = if (settings.unblend) Unblend() else null
        // After a conversion that blended, the film's own rate back — not where Film rebuilds it anyway.
        val filmRate = if (settings.unblend && !settings.film) FilmRate() else null
        val picture = settings.stage(correction)
        val stage = picture?.let { media.stage(it) ?: throw PrepareFailed("The picture stage cannot run here.") }
        val film = if (settings.film) media.film() ?: throw PrepareFailed("Film cannot run here.") else null
        val networks = settings.networks
        val steps = networks?.let { media.steps(it) ?: throw PrepareFailed("The networks cannot run on this computer.") }
        var writer: PrepareWriter? = null
        var first: PrepareFrame? = null
        val meter = BatchProgress.Meter(durationUs)
        try {
            fun write(frame: PrepareFrame) {
                meter.written(frame)
                writer?.let {
                    it.write(frame)
                    return
                }
                val earlier = first
                if (earlier == null) {
                    first = frame
                    return
                }
                val step = (frame.timeUs - earlier.timeUs).coerceAtLeast(1)
                writer = media.writer(part, earlier.width, earlier.height, (1e6 / step).toFloat()).also {
                    it.write(earlier)
                    it.write(frame)
                }
            }
            val second = networks?.let { PrepareChain(it, steps!!, ::write) }
            val last: (PrepareFrame) -> Unit = second?.let { it::push } ?: ::write
            val staged: (PrepareFrame) -> Unit = if (stage == null) last else { f -> last(stage.process(f)) }
            val chain = settings.before?.let { PrepareChain(it, NO_STEPS, staged) }
            val restored: (PrepareFrame) -> Unit = { frame ->
                when {
                    film != null -> film.add(frame).forEach(staged)
                    chain != null -> chain.push(frame)
                    else -> staged(frame)
                }
            }
            val timed: (PrepareFrame) -> Unit = if (filmRate == null) restored else { f -> filmRate.add(f).forEach(restored) }
            media.frames(location, 0) { frame ->
                if (stopAsked) throw Stopped()
                meter.read(frame)
                val clean = logos?.at(frame.timeUs)?.fill(frame) ?: frame
                if (unblend == null) timed(clean) else unblend.add(clean).forEach(timed)
                if (meter.due()) {
                    meter.reported()
                    progress(meter.now().let { it.copy(fraction = it.fraction.coerceAtMost(0.99f)) })
                }
                true
            }
            unblend?.finish()?.forEach(timed)
            filmRate?.finish()?.forEach(restored)
            chain?.finish()
            film?.finish()?.forEach(staged)
            second?.finish()
            val lone = first
            if (writer == null && lone != null) {
                writer = media.writer(part, lone.width, lone.height, DEFAULT_RATE).also { it.write(lone) }
            }
            val done = writer ?: throw PrepareFailed("The video has no pictures.")
            done.finish()
        } finally {
            writer?.close()
            stage?.close()
            steps?.close()
        }
        if (stopAsked) throw Stopped()
        media.join(listOf(part), location, out)
        return meter
    }

    /**
     * The logos of the film, looked for in each of its parts on its own (LogoFinder.WINDOW frames spread over each
     * part, a part every [LOGO_PART_US], at least one and at most [LOGO_PARTS]) — a logo that moves, is swapped or comes
     * and goes is found where it is in each; then each logo found learned from every frame of its part (LogoMap's
     * figures hold over many frames, not a few). Part by part, so only one part's samples are held at a time.
     */
    private fun logos(location: String, durationUs: Long): LogoTrack {
        if (durationUs <= 0) return LogoTrack(listOf(0L to LogoFinder.find(samples(location, 0, 0, LogoFinder.WINDOW))))
        val count = (durationUs / LOGO_PART_US).toInt().coerceIn(1, LOGO_PARTS)
        return LogoTrack(
            (0 until count).map { i ->
                val from = durationUs * i / count
                val to = durationUs * (i + 1) / count
                from to LogoFinder.find(samples(location, from, to, LogoFinder.WINDOW))?.let { found ->
                    val learner = found.learner()
                    media.frames(location, from) { frame ->
                        if (stopAsked) throw Stopped()
                        if (frame.timeUs >= to) return@frames false
                        learner.add(frame)
                        true
                    }
                    learner.finish()
                }
            },
        )
    }

    /** [count] frames spread over the film, for auto-correct to measure. */
    private fun samples(location: String, durationUs: Long, count: Int = SAMPLES): List<PrepareFrame> =
        samples(location, 0, durationUs, count)

    /** [count] frames spread from [fromUs] to [toUs]; with no end known, the first [count]. */
    private fun samples(location: String, fromUs: Long, toUs: Long, count: Int): List<PrepareFrame> {
        val frames = mutableListOf<PrepareFrame>()
        if (toUs <= fromUs) {
            media.frames(location, fromUs) { frames += it; frames.size < count }
            return frames
        }
        for (i in 0 until count) {
            val at = fromUs + (toUs - fromUs) * (2 * i + 1) / (2 * count)
            media.frames(location, at) { frames += it; false }
        }
        return frames
    }

    companion object {
        /** The frames auto-correct measures. */
        const val SAMPLES = 12

        /** About how long a part of the film is that its logo is looked for in on its own. */
        const val LOGO_PART_US = 180_000_000L

        /** The most parts a film's logo is looked for in. */
        const val LOGO_PARTS = 12

        private const val DEFAULT_RATE = 25f

        /** The first chain runs no network. */
        private val NO_STEPS = object : PrepareSteps {
            override fun enlarge(frame: PrepareFrame) = frame
            override fun between(earlier: PrepareFrame, later: PrepareFrame, timeUs: Long) = earlier
        }
    }
}
