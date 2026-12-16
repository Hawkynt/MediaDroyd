package com.hawkynt.mediadroyd.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.hawkynt.mediadroyd.engine.desktop.DesktopBatch
import com.hawkynt.mediadroyd.engine.desktop.DesktopNeural
import com.hawkynt.mediadroyd.engine.desktop.DesktopPrepare
import com.hawkynt.mediadroyd.engine.desktop.NeuralPrepareSteps
import com.hawkynt.mediadroyd.player.BatchProgress
import com.hawkynt.mediadroyd.player.BatchQueue
import com.hawkynt.mediadroyd.player.BatchRunner
import com.hawkynt.mediadroyd.player.BatchSettings
import com.hawkynt.mediadroyd.player.ModelFolder
import com.hawkynt.mediadroyd.player.NeuralModels
import com.hawkynt.mediadroyd.player.PictureAdjustment
import java.io.File

/**
 * The batch converter's state and its thread (BatchScreen): the list ([queue]) and what the batch does ([settings]),
 * kept for as long as the app runs; [start] converts the files waiting one after another on a low-priority thread —
 * the networks' files fetched first where the app does not carry them — each into BatchSettings.output beside it.
 */
class DesktopBatching(folder: File) {
    private val neural = DesktopNeural(File(folder, "models"))
    private val runner = BatchRunner(DesktopBatch(DesktopPrepare(steps = { NeuralPrepareSteps.open(neural, it) })))

    /** The files listed and how far each is. */
    var queue by mutableStateOf(BatchQueue())
        private set

    /** What the batch does to every file. */
    var settings by mutableStateOf(BatchSettings())

    /** Whether a batch runs now. */
    var running by mutableStateOf(false)
        private set

    /** What the batch is doing beyond the list (a network being fetched); null for nothing. */
    var status by mutableStateOf<String?>(null)
        private set

    /** The file under way and how far it is, for the progress window; null between files. */
    var current by mutableStateOf<Pair<BatchQueue.Item, BatchProgress?>?>(null)
        private set

    /** What the batch under way does: the settings it started with. */
    var batchSettings by mutableStateOf(BatchSettings())
        private set

    /** Whether the progress window is open; it opens with every batch started and can be closed meanwhile. */
    var progressShown by mutableStateOf(false)

    @Volatile
    private var stopAsked = false

    /** [files] added to the list: videos only, each once. */
    fun add(files: List<File>) = synchronized(this) { queue = queue.added(files.map { it.path }) }

    /** [id] taken off the list, unless it runs now. */
    fun remove(id: Long) = synchronized(this) { queue = queue.removed(id) }

    /** Converts every file waiting, one after another. */
    fun start() {
        if (running || settings.isEmpty) return
        running = true
        progressShown = true
        stopAsked = false
        val chosen = settings
        batchSettings = chosen
        Thread({
            try {
                val missing = fetchNetworks(chosen)
                if (missing != null) {
                    status = missing
                    return@Thread
                }
                status = null
                while (!stopAsked) {
                    val item = synchronized(this) { queue.next() } ?: break
                    convert(item, chosen)
                }
            } finally {
                current = null
                running = false
            }
        }, "batch-convert").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
            start()
        }
    }

    /** Stops the batch: the file under way is thrown away, the rest stay waiting. */
    fun stop() {
        stopAsked = true
        runner.stop()
    }

    private fun convert(item: BatchQueue.Item, chosen: BatchSettings) {
        val out = BatchSettings.output(File(item.location))
        update(item.id, BatchQueue.State.Running(0f))
        current = item to null
        val state = try {
            runner.convert(item.location, chosen, out) { progress ->
                current = item to progress
                update(item.id, BatchQueue.State.Running(progress.fraction))
            }
            BatchQueue.State.Done(out.path)
        } catch (e: BatchRunner.Stopped) {
            BatchQueue.State.Stopped
        } catch (e: Throwable) {
            BatchQueue.State.Failed(e.message ?: e.toString())
        }
        update(item.id, state)
    }

    private fun update(id: Long, state: BatchQueue.State) = synchronized(this) { queue = queue.with(id, state) }

    /** The networks [chosen] runs fetched where they are not in place; why not, where they could not be. */
    private fun fetchNetworks(chosen: BatchSettings): String? {
        val downloads = listOfNotNull(
            chosen.interpolation.takeIf { it != PictureAdjustment.Interpolation.OFF }?.let(NeuralModels::files),
            chosen.upscaler?.model?.files,
        )
        for (download in downloads) {
            if (neural.ready(download)) continue
            status = "Fetching ${download.folder}…"
            val fetched = ModelFolder.fetch(neural.folder(download), download, progress = {
                status = "Fetching ${download.folder}… ${(it * 100).toInt()} %"
            })
            if (!fetched) {
                return "${download.folder} could not be fetched."
            }
        }
        if (!neural.loaded && downloads.isNotEmpty()) return "The networks cannot run on this computer."
        return null
    }
}
