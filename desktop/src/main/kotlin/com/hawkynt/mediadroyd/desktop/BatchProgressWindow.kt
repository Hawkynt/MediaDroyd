package com.hawkynt.mediadroyd.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hawkynt.mediadroyd.player.BatchProgress
import com.hawkynt.mediadroyd.player.BatchQueue
import com.hawkynt.mediadroyd.player.PrepareFrame
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image as SkiaImage
import org.jetbrains.skia.ImageInfo

/**
 * The batch converter's progress window, open while a batch runs: which file of how many, how far it is, how fast
 * (frames a second, the film's seconds per second), the time taken and the time left, what the batch does, and the
 * newest picture read beside the same moment converted.
 */
@Composable
fun BatchProgressWindow(batching: DesktopBatching) {
    val queue = batching.queue
    val current = batching.current
    val index = current?.first?.let { item -> queue.items.indexOfFirst { it.id == item.id } + 1 }
    val done = queue.items.count { it.state is BatchQueue.State.Done }
    BatchProgressPanel(
        name = current?.first?.name ?: batching.status ?: "Starting…",
        where = listOfNotNull(
            index?.let { "File $it of ${queue.items.size}" },
            "$done done".takeIf { done > 0 },
            batching.batchSettings.label,
        ).joinToString("  ·  "),
        progress = current?.second,
        running = batching.running,
        onStop = batching::stop,
    )
}

/** The progress window's content: [name] under way, [where] it stands in the batch, its [progress]. */
@Composable
fun BatchProgressPanel(name: String, where: String, progress: BatchProgress?, running: Boolean, onStop: () -> Unit) {
    Column(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(name, fontSize = 20.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(where, color = MaterialTheme.colorScheme.onSurfaceVariant)
        LinearProgressIndicator(progress = { progress?.fraction ?: 0f }, modifier = Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            Figure("Done", progress?.let { "${(it.fraction * 100).toInt()} %" })
            Figure("Speed", progress?.takeIf { it.fps > 0 }?.let { "%.2f fps".format(it.fps) })
            Figure("Frames", progress?.framesWritten?.toString())
            Figure("Elapsed", progress?.let { duration(it.elapsedMs) })
            Figure("Time left", progress?.etaMs?.let(::duration))
        }
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Preview("Original", progress?.original, Modifier.weight(1f))
            Preview("Converted", progress?.converted, Modifier.weight(1f))
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = onStop, enabled = running) { Text("Stop") }
            Text(
                "Stopping throws away only the file under way.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 13.sp,
            )
        }
    }
}

@Composable
private fun Figure(label: String, value: String?) {
    Column {
        Text(label, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value ?: "–", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun Preview(label: String, frame: PrepareFrame?, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            label + (frame?.let { "  ${it.width} × ${it.height}" } ?: ""),
            fontSize = 13.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Box(Modifier.fillMaxWidth().weight(1f).background(Color.Black), contentAlignment = Alignment.Center) {
            val bitmap = remember(frame) { frame?.let(::bitmap) }
            if (bitmap != null) {
                Image(
                    bitmap,
                    contentDescription = label,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize().aspectRatio(bitmap.width.toFloat() / bitmap.height, true),
                )
            }
        }
    }
}

/** [frame]'s RGBA as a picture Compose draws. */
private fun bitmap(frame: PrepareFrame): ImageBitmap {
    val info = ImageInfo(frame.width, frame.height, ColorType.RGBA_8888, ColorAlphaType.OPAQUE)
    return SkiaImage.makeRaster(info, frame.rgba, frame.width * 4).toComposeImageBitmap()
}

/** [ms] as "1:02:03" or "2:03". */
internal fun duration(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}
