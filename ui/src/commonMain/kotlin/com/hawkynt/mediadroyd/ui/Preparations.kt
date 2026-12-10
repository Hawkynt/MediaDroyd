package com.hawkynt.mediadroyd.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hawkynt.mediadroyd.player.PictureAdjustment
import com.hawkynt.mediadroyd.player.PrepareConditions
import com.hawkynt.mediadroyd.player.PrepareJob
import com.hawkynt.mediadroyd.player.PrepareRecipe
import com.hawkynt.mediadroyd.player.PreparedCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The films rendered ahead (#456) as the screens see them: which film with which picture has a job ([cache]), how far
 * the one rendering now is, why it waits — the platform runs them ([wake] asks it to, when it may) and tells
 * [progress] and [waiting] as it goes. [facts] gives a location's size and last change (null where it cannot be
 * reached), so a changed file is rendered anew; [extension] is the prepared files' container; [whenRun] says when the
 * platform renders them.
 */
class Preparations(
    val cache: PreparedCache,
    private val facts: (String) -> Pair<Long, Long>?,
    private val wake: () -> Unit,
    private val extension: String,
    val whenRun: String,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Counts every change, so what shows the jobs reads them again. */
    var changes by mutableStateOf(0)
        private set

    /** The job rendering now and how far it is, 0..1; null while none renders. */
    var live by mutableStateOf<Pair<String, Float>?>(null)
        private set

    /** Why the jobs wait, where they do. */
    var waitingFor by mutableStateOf<PrepareConditions.Pause?>(null)
        private set

    /** The job's key for [video] with [picture]; null where nothing of the picture is prepared or it is unreachable. */
    fun key(video: String, picture: PictureAdjustment): String? {
        val recipe = PrepareRecipe.of(picture) ?: return null
        val (length, modified) = facts(video) ?: return null
        return PreparedCache.key(video, length, modified, recipe)
    }

    /** The job for [video] with [picture], or null. Blocks: it may ask a network source for the file's facts. */
    fun job(video: String, picture: PictureAdjustment): PrepareJob? = key(video, picture)?.let(cache::job)

    /** The prepared file for [video] with [picture] where it is ready, else null. Blocks like [job]. */
    fun ready(video: String, picture: PictureAdjustment): File? = key(video, picture)?.let(cache::ready)

    /** Asks for [video] (named [title]) to be rendered ahead with [picture]; false where nothing of it is heavy. */
    fun prepare(video: String, title: String, picture: PictureAdjustment): Boolean {
        val recipe = PrepareRecipe.of(picture) ?: return false
        val key = key(video, picture) ?: return false
        cache.job(key)?.takeIf { it.state != PrepareJob.State.FAILED }?.let { return true }
        cache.remove(key)
        cache.save(
            PrepareJob(
                key = key, location = video, title = title, recipe = recipe, durationUs = 0,
                extension = extension, createdMs = clock(),
            ),
        )
        changes++
        wake()
        return true
    }

    /** Forgets the job under [key] and what it rendered. */
    fun remove(key: String) {
        cache.remove(key)
        if (live?.first == key) live = null
        changes++
    }

    /** Forgets every prepared film. */
    fun clear() {
        cache.clear()
        live = null
        changes++
    }

    /** What the platform's runner hears as it renders: [job] at [fraction]. From any thread. */
    fun progress(job: PrepareJob, fraction: Float) {
        live = if (fraction >= 1f || job.state != PrepareJob.State.WAITING) null else job.key to fraction
        waitingFor = null
        // The jobs are read again only when one has a part more, or is done: not for every picture rendered.
        val step = job.key to job.chunksDone
        if (fraction >= 1f || step != lastStep) {
            lastStep = step
            changes++
        }
    }

    @Volatile
    private var lastStep: Pair<String, Int>? = null

    /** Why the runner stopped and waits; null once it goes on. From any thread. */
    fun waiting(pause: PrepareConditions.Pause?) {
        waitingFor = pause
        changes++
    }

    /** Asks the platform to go on with the jobs waiting, where it may. */
    fun resume() = wake()
}

/** The size of [bytes] as people read it: "1.4 GB", "350 MB". */
fun sizeLabel(bytes: Long): String = when {
    bytes >= 1L shl 30 -> String.format(java.util.Locale.ROOT, "%.1f GB", bytes / (1L shl 30).toDouble())
    else -> "${bytes / (1L shl 20)} MB"
}

/**
 * The gear's rows for rendering this [video] ahead with its [picture] (#456): what would be rendered and a button to
 * ask for it; once asked, how far it is and why it waits; once ready, that it plays from the prepared file and the room
 * it takes — each with a way to forget it.
 */
@Composable
fun ColumnScope.PrepareRows(preparations: Preparations, video: String, title: String, picture: PictureAdjustment) {
    val recipe = PrepareRecipe.of(picture)
    val why = PrepareRecipe.why(picture)
    if (recipe == null) {
        // Only where a heavy network is chosen but cannot be prepared with this deinterlacing is there anything to say.
        val heavy = picture.interpolation.isNeural || (picture.upscales && com.hawkynt.mediadroyd.player.NeuralEnlarging
            .choice(picture) != null)
        if (heavy && why != null) Note(why)
        return
    }
    val changes = preparations.changes
    val job by produceState<PrepareJob?>(null, video, picture, changes) {
        value = withContext(Dispatchers.IO) { runCatching { preparations.job(video, picture) }.getOrNull() }
    }
    Text(
        "Prepared ahead",
        fontSize = 18.sp,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(top = 20.dp),
    )
    val current = job
    when (current?.state) {
        null -> {
            Note(
                "${recipe.label} rendered into a file ${preparations.whenRun.lowercase()}, then played instead of the " +
                    "original — for networks too heavy to run while it plays.",
            )
            OutlinedButton(
                onClick = { preparations.prepare(video, title, picture) },
                modifier = Modifier.padding(top = 4.dp),
            ) { Text("Prepare ahead", fontSize = 16.sp) }
        }
        PrepareJob.State.WAITING -> {
            val fraction = preparations.live?.takeIf { it.first == current.key }?.second ?: current.fraction
            LinearProgressIndicator(
                progress = { fraction },
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            )
            val used = sizeLabel(preparations.cache.folder(current.key).walkBottomUp().filter { it.isFile }
                .sumOf { it.length() })
            Note(
                "${(fraction * 100).toInt()} % of ${recipe.label}, $used so far — " +
                    (preparations.waitingFor?.label ?: preparations.whenRun) + ".",
            )
            TextButton(onClick = { preparations.remove(current.key) }) { Text("Stop and forget", fontSize = 16.sp) }
        }
        PrepareJob.State.READY -> {
            Note("Plays from the prepared file (${recipe.label}, ${sizeLabel(current.bytes)}).")
            TextButton(onClick = { preparations.remove(current.key) }) { Text("Forget it", fontSize = 16.sp) }
        }
        PrepareJob.State.FAILED -> {
            Note("Could not be prepared: ${current.message ?: "it failed"}.")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    preparations.remove(current.key)
                    preparations.prepare(video, title, picture)
                }) { Text("Try again", fontSize = 16.sp) }
                TextButton(onClick = { preparations.remove(current.key) }) { Text("Forget it", fontSize = 16.sp) }
            }
        }
    }
}

/**
 * Settings' list of the films rendered ahead (#456): each with its picture, how far it is or the room it takes, and
 * a way to forget it; the room all of them take, and a way to forget them all.
 */
@Composable
fun PreparedSection(preparations: Preparations) {
    val changes = preparations.changes
    val listed by produceState(emptyList<PrepareJob>() to 0L, changes) {
        value = withContext(Dispatchers.IO) { preparations.cache.jobs() to preparations.cache.usedBytes() }
    }
    val (jobs, used) = listed
    Text("Prepared ahead", fontSize = 22.sp, fontWeight = FontWeight.Bold)
    androidx.compose.foundation.layout.Column(Modifier.padding(top = 8.dp)) {
        Text(
            "Films rendered ahead with a heavy upscaler or smooth motion (Prepare ahead in the player's picture), " +
                "${preparations.whenRun.lowercase()}. " +
                if (jobs.isEmpty()) "None yet." else "${jobs.size} taking ${sizeLabel(used)}.",
            fontSize = 16.sp,
        )
        preparations.waitingFor?.let { Note(it.label + ".") }
        for (job in jobs) {
            Row(
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            ) {
                androidx.compose.foundation.layout.Column(Modifier.weight(1f)) {
                    Text(job.title.ifEmpty { job.location.substringAfterLast('/') }, fontSize = 16.sp)
                    val fraction = preparations.live?.takeIf { it.first == job.key }?.second ?: job.fraction
                    Note(
                        job.recipe.label + " — " + when (job.state) {
                            PrepareJob.State.WAITING -> "${(fraction * 100).toInt()} %"
                            PrepareJob.State.READY -> "ready, ${sizeLabel(job.bytes)}"
                            PrepareJob.State.FAILED -> "failed: ${job.message.orEmpty()}"
                        },
                    )
                }
                TextButton(onClick = { preparations.remove(job.key) }) { Text("Forget", fontSize = 16.sp) }
            }
        }
        if (jobs.isNotEmpty()) {
            OutlinedButton(onClick = preparations::clear, modifier = Modifier.padding(top = 8.dp)) {
                Text("Forget all", fontSize = 16.sp)
            }
        }
    }
}

@Composable
private fun Note(text: String) {
    Text(text, fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
