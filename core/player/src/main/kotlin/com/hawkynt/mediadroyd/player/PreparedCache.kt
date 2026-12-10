package com.hawkynt.mediadroyd.player

import java.io.File
import java.security.MessageDigest
import java.util.Properties

/**
 * The films rendered ahead (#456), in a folder beside the app ([dir]): one folder each, named by [key] — the video's
 * location, size and date and the recipe, so a changed file or a changed picture is rendered anew — holding its
 * [PrepareJob] (`job.properties`), the parts rendered so far (a minute each, so a preparation stopped by the device
 * going back into use loses at most the minute it was on) and, once all are there, the prepared file.
 */
class PreparedCache(val dir: File) {

    /** A job's folder. */
    fun folder(key: String): File = File(dir, key)

    /** The job kept under [key], or null. */
    fun job(key: String): PrepareJob? {
        val file = File(folder(key), JOB)
        if (!file.isFile) return null
        val props = Properties()
        runCatching { file.inputStream().use { props.load(it) } }.getOrElse { return null }
        return PrepareJob.from(key, props)
    }

    /** Every job kept, the oldest first: the order they are rendered in. */
    fun jobs(): List<PrepareJob> =
        dir.listFiles().orEmpty().filter { it.isDirectory }.mapNotNull { job(it.name) }.sortedBy { it.createdMs }

    /** Keeps [job] — written whole to a file beside it first, so a job is never read half-written. */
    fun save(job: PrepareJob) {
        val folder = folder(job.key).apply { mkdirs() }
        val temp = File(folder, "$JOB.new")
        temp.outputStream().use { job.properties().store(it, null) }
        val target = File(folder, JOB)
        if (!temp.renameTo(target)) {
            target.delete()
            temp.renameTo(target)
        }
    }

    /** Part [index] of [job] as it is once finished. */
    fun part(job: PrepareJob, index: Int): File = File(folder(job.key), "part-%04d.%s".format(index, job.extension))

    /** The prepared file of [job]. */
    fun output(job: PrepareJob): File = File(folder(job.key), "prepared.${job.extension}")

    /** The prepared file for [key] where it is ready, else null. */
    fun ready(key: String): File? {
        val job = job(key) ?: return null
        return output(job).takeIf { job.state == PrepareJob.State.READY && it.isFile }
    }

    /** The bytes the prepared films and their parts take. */
    fun usedBytes(): Long = dir.walkBottomUp().filter { it.isFile }.sumOf { it.length() }

    /** Forgets the job under [key], its parts and its file. */
    fun remove(key: String) {
        folder(key).deleteRecursively()
    }

    /** Forgets every prepared film. */
    fun clear() {
        dir.listFiles().orEmpty().forEach { it.deleteRecursively() }
    }

    companion object {
        private const val JOB = "job.properties"

        /**
         * The folder name of [recipe] over the video at [location] with [length] bytes, last changed at [modifiedMs]:
         * the first 20 hex digits of their SHA-1.
         */
        fun key(location: String, length: Long, modifiedMs: Long, recipe: PrepareRecipe): String {
            val digest = MessageDigest.getInstance("SHA-1")
                .digest("$location|$length|$modifiedMs|${recipe.key}".toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }.take(20)
        }
    }
}

/**
 * One film to render ahead: the video at [location] with [recipe], [durationUs] long, cut into [chunks] parts of
 * [chunkUs] of which [chunksDone] are rendered; [state] and, where it failed, [message]; the prepared file's
 * [extension] (mp4 on Android, mkv on the desktop), its [bytes] once ready, when it was asked for ([createdMs]) and the
 * video's [title] as the lists show it.
 */
data class PrepareJob(
    val key: String,
    val location: String,
    val title: String,
    val recipe: PrepareRecipe,
    val durationUs: Long,
    val chunkUs: Long = CHUNK_US,
    val chunksDone: Int = 0,
    val state: State = State.WAITING,
    val message: String? = null,
    val extension: String = "mkv",
    val bytes: Long = 0,
    val createdMs: Long = 0,
) {
    /** Where a job stands. */
    enum class State { WAITING, READY, FAILED }

    /** How many parts the film is cut into: one where its length is not known. */
    val chunks: Int get() = if (durationUs <= 0) 1 else ((durationUs + chunkUs - 1) / chunkUs).toInt().coerceAtLeast(1)

    /** The share rendered, 0..1, from the finished parts. */
    val fraction: Float get() = if (state == State.READY) 1f else chunksDone.toFloat() / chunks

    /** Where part [index] starts and ends on the video's clock; the last one runs to the end. */
    fun range(index: Int): LongRange {
        val from = index * chunkUs
        val to = if (index == chunks - 1) Long.MAX_VALUE else (index + 1) * chunkUs
        return from until to
    }

    internal fun properties(): Properties = Properties().apply {
        setProperty("location", location)
        setProperty("title", title)
        setProperty("deinterlace", recipe.deinterlace.name)
        setProperty("fieldRate", recipe.fieldRate.toString())
        setProperty("interpolation", recipe.interpolation.name)
        recipe.enlarger?.let { setProperty("enlarger", it.key) }
        setProperty("strength", recipe.strength.toString())
        setProperty("durationUs", durationUs.toString())
        setProperty("chunkUs", chunkUs.toString())
        setProperty("chunksDone", chunksDone.toString())
        setProperty("state", state.name)
        message?.let { setProperty("message", it) }
        setProperty("extension", extension)
        setProperty("bytes", bytes.toString())
        setProperty("createdMs", createdMs.toString())
    }

    companion object {
        /** A minute of the film per part. */
        const val CHUNK_US = 60_000_000L

        internal fun from(key: String, p: Properties): PrepareJob? = runCatching {
            val recipe = PrepareRecipe(
                deinterlace = PictureAdjustment.Deinterlace.valueOf(p.getProperty("deinterlace")),
                fieldRate = p.getProperty("fieldRate").toBoolean(),
                interpolation = PictureAdjustment.Interpolation.valueOf(p.getProperty("interpolation")),
                enlarger = p.getProperty("enlarger")?.let { NeuralEnlarging.choice(it) },
                strength = p.getProperty("strength", "1").toFloat(),
            )
            PrepareJob(
                key = key,
                location = p.getProperty("location"),
                title = p.getProperty("title", ""),
                recipe = recipe,
                durationUs = p.getProperty("durationUs").toLong(),
                chunkUs = p.getProperty("chunkUs", CHUNK_US.toString()).toLong(),
                chunksDone = p.getProperty("chunksDone", "0").toInt(),
                state = State.valueOf(p.getProperty("state", State.WAITING.name)),
                message = p.getProperty("message"),
                extension = p.getProperty("extension", "mkv"),
                bytes = p.getProperty("bytes", "0").toLong(),
                createdMs = p.getProperty("createdMs", "0").toLong(),
            )
        }.getOrNull()
    }
}
