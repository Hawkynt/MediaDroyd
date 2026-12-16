package com.hawkynt.mediadroyd.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.awtTransferable
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hawkynt.mediadroyd.player.BatchQueue
import com.hawkynt.mediadroyd.player.BatchSettings
import com.hawkynt.mediadroyd.player.NeuralEnlarging
import com.hawkynt.mediadroyd.player.PictureAdjustment
import java.awt.datatransfer.DataFlavor
import java.io.File
import javax.swing.JFileChooser

/**
 * The batch converter (desktop only): files dropped onto it, or picked, queue up; what the batch does is chosen once
 * for all of them (BatchSettings); Start converts them one after another (DesktopBatching) into new files beside the
 * originals, the list showing how far each is.
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)
@Composable
fun BatchScreen(batching: DesktopBatching, onBack: () -> Unit) {
    val queue = batching.queue
    val settings = batching.settings
    val running = batching.running
    val target = remember(batching) {
        object : DragAndDropTarget {
            override fun onDrop(event: DragAndDropEvent): Boolean {
                val files = droppedFiles(event)
                if (files.isEmpty()) return false
                batching.add(files)
                return true
            }
        }
    }
    Column(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
            .dragAndDropTarget(shouldStartDragAndDrop = { true }, target = target)
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }
            Spacer(Modifier.width(8.dp))
            Text("Batch convert", fontSize = 24.sp, fontWeight = FontWeight.Bold)
        }

        Toggle(
            "Remove logos",
            settings.removeLogos,
            !running,
            "Station logos found in the film by themselves, moving ones too, and taken out",
        ) { batching.settings = settings.copy(removeLogos = it) }
        Toggle(
            "Unblend",
            settings.unblend,
            !running,
            "Ghosted frames replaced by a clean one, the film back at its own rate",
        ) { batching.settings = settings.copy(unblend = it) }
        Choice("Deinterlace") {
            Chip("Off", settings.deinterlace == PictureAdjustment.Deinterlace.OFF, !running) {
                batching.settings = settings.copy(deinterlace = PictureAdjustment.Deinterlace.OFF)
            }
            BatchSettings.deinterlacers.forEach { d ->
                Chip(d.label, settings.deinterlace == d, !running) { batching.settings = settings.copy(deinterlace = d) }
            }
        }
        Choice("Denoise") {
            BatchSettings.Denoise.entries.forEach { d ->
                Chip(d.label, settings.denoise == d, !running) { batching.settings = settings.copy(denoise = d) }
            }
        }
        Toggle(
            "Auto-correct",
            settings.autoCorrect,
            !running,
            "Levels and colour set right from the film itself",
        ) { batching.settings = settings.copy(autoCorrect = it) }
        Choice("Smooth motion") {
            Chip("Off", settings.interpolation == PictureAdjustment.Interpolation.OFF, !running) {
                batching.settings = settings.copy(interpolation = PictureAdjustment.Interpolation.OFF)
            }
            BatchSettings.interpolations.forEach { i ->
                Chip(i.label, settings.interpolation == i, !running) {
                    batching.settings = settings.copy(interpolation = i)
                }
            }
        }
        Choice("Upscale") {
            Chip("Off", settings.upscaler == null, !running) { batching.settings = settings.copy(upscaler = null) }
            upscalers.forEach { upscaler ->
                Chip(upscaler.label, settings.upscaler?.upscaler == upscaler, !running) {
                    val first = NeuralEnlarging.models(upscaler).let { m -> m.firstOrNull { it.isDefault } ?: m.first() }
                    batching.settings = settings.copy(upscaler = NeuralEnlarging.Choice(first))
                }
            }
        }
        settings.upscaler?.let { chosen ->
            val models = NeuralEnlarging.models(chosen.upscaler)
            if (models.size > 1) {
                Choice("Model") {
                    models.forEach { model ->
                        val name = if (model.isDefault) "Default" else model.label
                        Chip("$name (×${model.scale})", chosen.model == model, !running) {
                            batching.settings = settings.copy(upscaler = NeuralEnlarging.Choice(model))
                        }
                    }
                }
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = { pickFiles()?.let(batching::add) }) { Text("Add files…") }
            if (running) {
                Button(onClick = batching::stop) { Text("Stop") }
                OutlinedButton(onClick = { batching.progressShown = true }) { Text("Show progress") }
            } else {
                Button(
                    onClick = batching::start,
                    enabled = !settings.isEmpty && queue.next() != null,
                ) { Text("Start") }
            }
            val hint = batching.status ?: when {
                running -> null
                settings.isEmpty -> "Choose what to do to the files first."
                queue.next() == null -> "Drop the videos to convert below, or add them."
                else -> null
            }
            hint?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }

        Box(
            Modifier.fillMaxWidth().heightIn(min = 200.dp)
                .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(12.dp))
                .padding(12.dp),
        ) {
            if (queue.items.isEmpty()) {
                Text(
                    "Drop video files here",
                    Modifier.align(Alignment.Center),
                    fontSize = 18.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    queue.items.forEach { item -> key(item.id) { QueueRow(item) { batching.remove(item.id) } } }
                }
            }
        }
    }
}

@Composable
private fun QueueRow(item: BatchQueue.Item, onRemove: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(item.name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 16.sp)
            when (val s = item.state) {
                BatchQueue.State.Waiting -> Hint("Waiting")
                is BatchQueue.State.Running -> {
                    Spacer(Modifier.height(4.dp))
                    LinearProgressIndicator(progress = { s.fraction }, modifier = Modifier.fillMaxWidth())
                }
                is BatchQueue.State.Done -> Hint("Done: ${File(s.output).name}")
                is BatchQueue.State.Failed -> Text(s.reason, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
                BatchQueue.State.Stopped -> Hint("Stopped")
            }
        }
        if (item.state !is BatchQueue.State.Running) {
            IconButton(onClick = onRemove) { Icon(Icons.Filled.Close, contentDescription = "Take off the list") }
        }
    }
}

@Composable
private fun Toggle(label: String, checked: Boolean, enabled: Boolean, hint: String, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.width(LABEL_WIDTH), fontSize = 16.sp)
        Switch(checked = checked, enabled = enabled, onCheckedChange = onChange)
        Spacer(Modifier.width(12.dp))
        Text(hint, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun Hint(text: String) = Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Choice(label: String, chips: @Composable () -> Unit) {
    Row {
        Text(label, Modifier.width(LABEL_WIDTH).padding(top = 6.dp), fontSize = 16.sp)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { chips() }
    }
}

@Composable
private fun Chip(label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) =
    FilterChip(selected = selected, onClick = onClick, enabled = enabled, label = { Text(label) })

private val LABEL_WIDTH = 140.dp

/** The neural upscalers a batch offers, each with its models. */
private val upscalers: List<PictureAdjustment.Upscaler> =
    PictureAdjustment.Upscaler.entries.filter { it.isEnlarger || it == PictureAdjustment.Upscaler.NEURAL }
        .filter { NeuralEnlarging.models(it).isNotEmpty() }

/** The files of a drop: folders opened, their videos taken in name order. */
@OptIn(ExperimentalComposeUiApi::class)
private fun droppedFiles(event: DragAndDropEvent): List<File> {
    val transferable = event.awtTransferable
    if (!transferable.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) return emptyList()
    @Suppress("UNCHECKED_CAST")
    val files = runCatching { transferable.getTransferData(DataFlavor.javaFileListFlavor) as List<File> }
        .getOrDefault(emptyList())
    return expand(files)
}

private fun pickFiles(): List<File>? {
    val chooser = JFileChooser().apply {
        fileSelectionMode = JFileChooser.FILES_AND_DIRECTORIES
        isMultiSelectionEnabled = true
        dialogTitle = "Add videos to convert"
    }
    return if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) expand(chooser.selectedFiles.toList()) else null
}

/** [files] with each folder replaced by the files under it, in name order. */
internal fun expand(files: List<File>): List<File> = files.flatMap { f ->
    if (f.isDirectory) f.walkTopDown().filter { it.isFile }.sortedBy { it.path.lowercase() }.toList() else listOf(f)
}
