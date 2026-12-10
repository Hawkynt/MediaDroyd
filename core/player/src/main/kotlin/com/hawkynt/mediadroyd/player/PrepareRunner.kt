package com.hawkynt.mediadroyd.player

import java.io.File

/**
 * When a preparation (#456) may run: on Android only while the device charges and lies unused (the scheduler's own
 * conditions, checked again here as it runs), never while it is hot, and only with room for what is left of the film.
 */
object PrepareConditions {

    /** How the device stands: [charging], [inUse] (the screen on, a film playing), [hot], [freeBytes] on its storage. */
    data class Device(val charging: Boolean, val inUse: Boolean, val hot: Boolean, val freeBytes: Long)

    /** Why a preparation waits, as the gear and Settings say it. */
    enum class Pause(val label: String) {
        NOT_CHARGING("Waits for the charger"),
        IN_USE("Waits until the device is not in use"),
        HOT("Waits for the device to cool down"),
        NO_SPACE("Waits for free space"),
    }

    /** Free space kept beyond what the film needs, for the rest of the device. */
    const val SPARE_BYTES = 512L * 1024 * 1024

    /** Why a preparation needing [neededBytes] more cannot go on with [device] as it is; null where it can. */
    fun pause(device: Device, neededBytes: Long): Pause? = when {
        device.hot -> Pause.HOT
        !device.charging -> Pause.NOT_CHARGING
        device.inUse -> Pause.IN_USE
        device.freeBytes < neededBytes + SPARE_BYTES -> Pause.NO_SPACE
        else -> null
    }

    /**
     * The bitrate a prepared picture of [width] × [height] at [frameRate] is encoded at: a tenth of a bit per pixel
     * shown — H.264's usual quality for film — between 2 and 80 Mbit/s.
     */
    fun bitrate(width: Int, height: Int, frameRate: Float): Int =
        (width.toDouble() * height * frameRate.coerceAtLeast(1f) * 0.1).toLong()
            .coerceIn(2_000_000L, 80_000_000L).toInt()

    /**
     * The bytes [durationUs] of a video [width] × [height] at [frameRate] take once [recipe] has enlarged it and made its
     * in-betweens: at [bitrate], the sound and container a small share on top.
     */
    fun estimateBytes(durationUs: Long, width: Int, height: Int, frameRate: Float, recipe: PrepareRecipe): Long {
        val rate = bitrate(width * recipe.scale, height * recipe.scale, frameRate * recipe.picturesPerFrame)
        return (rate / 8.0 * durationUs / 1e6 * 1.05).toLong()
    }
}

/** The pictures a preparation writes: one part of a film, encoded as they come. */
interface PrepareWriter : AutoCloseable {
    /** The next picture, in order. */
    fun write(frame: PrepareFrame)

    /** All written: the part is complete once this returns. */
    fun finish()
}

/** What a platform brings to a preparation: the video's frames, the networks, the encoder and the joining. */
interface PrepareMedia {
    /** How long the video at [location] is, in µs; 0 where it is not known. */
    fun durationUs(location: String): Long

    /**
     * The video at [location]'s frames in order from [fromUs] on (or from a little before: earlier frames are passed
     * over), each handed to [onFrame] until it answers false or the video ends.
     */
    fun frames(location: String, fromUs: Long, onFrame: (PrepareFrame) -> Boolean)

    /** The networks [recipe] runs, opened on the best unit there is; null where they cannot run here. */
    fun steps(recipe: PrepareRecipe): PrepareStepsHandle?

    /** A writer of a part to [file]: [width] × [height] pictures at about [frameRate] a second. */
    fun writer(file: File, width: Int, height: Int, frameRate: Float): PrepareWriter

    /** The [parts] one after another into [out], with the sound (and where the platform can, subtitles) of [location]. */
    fun join(parts: List<File>, location: String, out: File)
}

/** Networks opened for a preparation, closed once it stops. */
interface PrepareStepsHandle : PrepareSteps, AutoCloseable

/**
 * Renders the films in [cache] one after another, a part at a time, with [media]: frames decoded, run through the
 * recipe's [PrepareChain] and encoded into the part; each part kept once whole, so the next run goes on where this one
 * stopped. Before each part and every couple of seconds while it renders, [device] is asked how the device stands
 * (PrepareConditions); where it may not go on, the part begun is thrown away and the run says why. [progress] hears
 * how far the film is, part by part and within one.
 */
class PrepareRunner(
    private val cache: PreparedCache,
    private val media: PrepareMedia,
    private val device: () -> PrepareConditions.Device,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val progress: (PrepareJob, Float) -> Unit = { _, _ -> },
) {
    /** How a run ended. */
    sealed class Outcome {
        /** Every film waiting is prepared. */
        data object Done : Outcome()

        /** Stopped for [reason]; to be run again once it no longer holds. */
        data class Paused(val reason: PrepareConditions.Pause) : Outcome()

        /** A stop asked for from outside (the scheduler took the time back). */
        data object Stopped : Outcome()
    }

    @Volatile
    private var stopAsked = false

    /** Asks a run under way to stop after the frame it is on; what it rendered of the part is thrown away. */
    fun stop() {
        stopAsked = true
    }

    /** Runs every film waiting, oldest first, until all are prepared or the device or a [stop] says otherwise. */
    fun run(): Outcome {
        stopAsked = false
        for (job in cache.jobs().filter { it.state == PrepareJob.State.WAITING }) {
            val outcome = run(job)
            if (outcome != Outcome.Done) return outcome
        }
        return Outcome.Done
    }

    private fun run(start: PrepareJob): Outcome {
        var job = start
        if (job.durationUs == 0L) {
            val duration = runCatching { media.durationUs(job.location) }.getOrDefault(0L)
            if (duration > 0) job = job.copy(durationUs = duration).also(cache::save)
        }
        val steps = media.steps(job.recipe) ?: return failed(job, "The networks cannot run on this device.")
        steps.use {
            while (job.chunksDone < job.chunks) {
                val outcome = try {
                    part(job, steps)
                } catch (e: PrepareFailed) {
                    return failed(job, e.message ?: "Failed")
                } catch (e: Exception) {
                    return failed(job, e.message ?: e.toString())
                }
                if (outcome != null) return outcome
                job = job.copy(chunksDone = job.chunksDone + 1)
                cache.save(job)
                progress(job, job.fraction)
            }
        }
        val parts = (0 until job.chunks).map { cache.part(job, it) }
        val out = cache.output(job)
        try {
            media.join(parts, job.location, out)
        } catch (e: Exception) {
            out.delete()
            return failed(job, "Joining the parts failed: ${e.message ?: e}")
        }
        parts.forEach { it.delete() }
        job = job.copy(state = PrepareJob.State.READY, bytes = out.length())
        cache.save(job)
        progress(job, 1f)
        return Outcome.Done
    }

    /** Renders part [job].chunksDone; null when it is whole, else why it stopped. */
    private fun part(job: PrepareJob, steps: PrepareSteps): Outcome? {
        val index = job.chunksDone
        val range = job.range(index)
        val target = cache.part(job, index)
        val temp = File(target.path + ".new").also { it.delete() }
        var writer: PrepareWriter? = null
        var first: PrepareFrame? = null
        var stoppedBy: Outcome? = null
        var checkedAt = Long.MIN_VALUE
        var after = 0
        val partUs = if (range.last >= Long.MAX_VALUE - 1) job.chunkUs else range.last + 1 - range.first

        fun write(frame: PrepareFrame) {
            if (frame.timeUs !in range) return
            val open = writer
            if (open != null) {
                open.write(frame)
                return
            }
            val earlier = first
            if (earlier == null) {
                first = frame
                return
            }
            val step = (frame.timeUs - earlier.timeUs).coerceAtLeast(1)
            writer = media.writer(temp, earlier.width, earlier.height, (1e6 / step).toFloat()).also {
                it.write(earlier)
                it.write(frame)
            }
        }

        fun mayGoOn(): Outcome? {
            if (stopAsked) return Outcome.Stopped
            val now = clock()
            if (checkedAt != Long.MIN_VALUE && now - checkedAt < CHECK_EVERY_MS) return null
            checkedAt = now
            return PrepareConditions.pause(device(), 0)?.let { Outcome.Paused(it) }
        }

        // Room for the rest of the film is asked for once, before the part.
        val left = (job.chunks - index).toLong() * job.chunkUs
        PrepareConditions.pause(device(), neededBytes(job, left))?.let { return Outcome.Paused(it) }

        val chain = PrepareChain(job.recipe, steps, ::write)
        media.frames(job.location, (range.first - LEAD_US).coerceAtLeast(0)) { frame ->
            stoppedBy = mayGoOn()
            if (stoppedBy != null) return@frames false
            chain.push(frame)
            if (frame.timeUs > range.last) after++
            val within = ((frame.timeUs - range.first).toFloat() / partUs).coerceIn(0f, 1f)
            progress(job, (index + within) / job.chunks)
            after < FRAMES_PAST_END
        }
        stoppedBy?.let {
            writer?.close()
            temp.delete()
            return it
        }
        chain.finish()
        val lone = first
        val open = writer ?: lone?.let { media.writer(temp, it.width, it.height, DEFAULT_RATE).apply { write(it) } }
        if (open == null) {
            // No picture fell into the part (the film shorter than it was said to be): an empty part, skipped when joined.
            temp.writeBytes(ByteArray(0))
        } else {
            open.use { it.finish() }
        }
        if (!temp.renameTo(target)) throw PrepareFailed("Could not keep part $index")
        return null
    }

    // What the rest of the film takes, estimated from the parts already rendered, else from a guess of 4 Mbit/s.
    private fun neededBytes(job: PrepareJob, leftUs: Long): Long {
        val done = (0 until job.chunksDone).sumOf { cache.part(job, it).length() }
        val perUs = if (job.chunksDone > 0) done.toDouble() / (job.chunksDone * job.chunkUs) else 4_000_000 / 8e6
        return (perUs * leftUs).toLong()
    }

    private fun failed(job: PrepareJob, message: String): Outcome {
        cache.save(job.copy(state = PrepareJob.State.FAILED, message = message))
        progress(job, job.fraction)
        return Outcome.Done
    }

    private companion object {
        /** How often the device is asked again while a part renders. */
        const val CHECK_EVERY_MS = 2_000L

        /** How far before a part its frames are read from, so its first fields and in-betweens have the ones before. */
        const val LEAD_US = 250_000L

        /** The frame rate a part of a single picture is written at. */
        const val DEFAULT_RATE = 25f

        /** Frames decoded past a part's end, so its last in-betweens and fields have the frames after them. */
        const val FRAMES_PAST_END = 3
    }
}
