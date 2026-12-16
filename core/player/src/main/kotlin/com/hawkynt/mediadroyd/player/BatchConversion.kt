package com.hawkynt.mediadroyd.player

import com.hawkynt.mediadroyd.library.MediaFiles
import java.io.File

/**
 * What a batch of the desktop's batch converter does to each of its files, any mix of: [deinterlace] (one the
 * preparation bakes in, by its CPU reference), [denoise] (the stage's edge-preserving filter), [autoCorrect] (levels
 * and colour measured from the film, AutoColour), [interpolation] (an in-between network, doubling the frame rate) and
 * [upscaler] (a neural upscaler). They run in that order: deinterlaced first ([before]), cleaned and corrected on the
 * picture stage ([stage]), then the in-betweens made and every picture enlarged ([networks]).
 */
data class BatchSettings(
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
        get() = deinterlace == PictureAdjustment.Deinterlace.OFF && denoise == Denoise.OFF && !autoCorrect &&
            interpolation == PictureAdjustment.Interpolation.OFF && upscaler == null

    /** The first chain: the deinterlacing alone; null without one. */
    val before: PrepareRecipe?
        get() = if (deinterlace == PictureAdjustment.Deinterlace.OFF) {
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
            deinterlace.takeIf { it != PictureAdjustment.Deinterlace.OFF }?.label,
            denoise.takeIf { it != Denoise.OFF }?.let { "Denoise ${it.label.lowercase()}" },
            "Auto-correct".takeIf { autoCorrect },
            interpolation.takeIf { it != PictureAdjustment.Interpolation.OFF }?.label,
            upscaler?.label,
        ).joinToString(", ")

    companion object {
        /** The deinterlacers a batch offers: those the preparation bakes in. */
        val deinterlacers: List<PictureAdjustment.Deinterlace> =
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

/** The picture stage run over a batch's frames, one at a time, in order. */
interface BatchStage : AutoCloseable {
    /** [frame] as the stage's picture has it, at its own size. */
    fun process(frame: PrepareFrame): PrepareFrame
}

/** What a platform brings to a batch: a preparation's media and the picture stage. */
interface BatchMedia : PrepareMedia {
    /** The stage running [picture] over frames; null where it cannot be set up. */
    fun stage(picture: PictureAdjustment): BatchStage?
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
     * [location] converted as [settings] say into [out]; [progress] hears how much of the film is done (1 once it is).
     * Throws [Stopped] where stopped, PrepareFailed or another exception where it failed — [out] then not made.
     */
    fun convert(location: String, settings: BatchSettings, out: File, progress: (Float) -> Unit) {
        stopAsked = false
        val part = File(out.path + ".part.mkv").also { it.delete() }
        try {
            run(location, settings, out, part, progress)
        } catch (e: Throwable) {
            out.delete()
            throw e
        } finally {
            part.delete()
        }
        progress(1f)
    }

    private fun run(location: String, settings: BatchSettings, out: File, part: File, progress: (Float) -> Unit) {
        val durationUs = runCatching { media.durationUs(location) }.getOrDefault(0L)
        val correction = if (settings.autoCorrect) AutoColour.measure(samples(location, durationUs)) else {
            AutoColour.Correction.None
        }
        val picture = settings.stage(correction)
        val stage = picture?.let { media.stage(it) ?: throw PrepareFailed("The picture stage cannot run here.") }
        val networks = settings.networks
        val steps = networks?.let { media.steps(it) ?: throw PrepareFailed("The networks cannot run on this computer.") }
        var writer: PrepareWriter? = null
        var first: PrepareFrame? = null
        try {
            fun write(frame: PrepareFrame) {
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
            media.frames(location, 0) { frame ->
                if (stopAsked) throw Stopped()
                if (chain == null) staged(frame) else chain.push(frame)
                if (durationUs > 0) progress((frame.timeUs.toFloat() / durationUs).coerceIn(0f, 0.99f))
                true
            }
            chain?.finish()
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
    }

    /** [SAMPLES] frames spread over the film, for auto-correct to measure. */
    private fun samples(location: String, durationUs: Long): List<PrepareFrame> {
        val frames = mutableListOf<PrepareFrame>()
        if (durationUs <= 0) {
            media.frames(location, 0) { frames += it; frames.size < SAMPLES }
            return frames
        }
        for (i in 0 until SAMPLES) {
            val at = durationUs * (2 * i + 1) / (2 * SAMPLES)
            media.frames(location, at) { frames += it; false }
        }
        return frames
    }

    companion object {
        /** The frames auto-correct measures. */
        const val SAMPLES = 12

        private const val DEFAULT_RATE = 25f

        /** The first chain runs no network. */
        private val NO_STEPS = object : PrepareSteps {
            override fun enlarge(frame: PrepareFrame) = frame
            override fun between(earlier: PrepareFrame, later: PrepareFrame, timeUs: Long) = earlier
        }
    }
}
