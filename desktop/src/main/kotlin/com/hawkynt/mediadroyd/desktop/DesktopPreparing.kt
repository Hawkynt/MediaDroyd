package com.hawkynt.mediadroyd.desktop

import com.hawkynt.mediadroyd.engine.desktop.DesktopNeural
import com.hawkynt.mediadroyd.engine.desktop.DesktopPrepare
import com.hawkynt.mediadroyd.engine.desktop.NeuralPrepareSteps
import com.hawkynt.mediadroyd.library.FsFile
import com.hawkynt.mediadroyd.player.PrepareConditions
import com.hawkynt.mediadroyd.player.PrepareRunner
import com.hawkynt.mediadroyd.player.PreparedCache
import com.hawkynt.mediadroyd.ui.Preparations
import java.io.File

/**
 * The films rendered ahead on the desktop (#456): the one [Preparations] of the app, in the app-data folder's
 * `prepared`, rendered on a low-priority thread of its own as soon as one is asked for — never while a film plays in
 * the app, and on a laptop only while it is plugged in (Linux: a mains supply online in /sys/class/power_supply; where
 * that cannot be told, as on Windows, the computer counts as plugged in). A run that has to wait looks again every half
 * minute.
 */
object DesktopPreparing {
    /** The file behind a network source's location; Main points this at its sources. */
    @Volatile
    var files: (String) -> FsFile? = { null }

    /** Whether a film plays in the app now. */
    @Volatile
    var playing = false

    private val lock = Object()
    private var woken = false
    private var preparations: Preparations? = null

    /** The app's one [Preparations], kept in [folder]'s `prepared`, its thread started with it. */
    fun of(folder: File): Preparations = synchronized(lock) {
        preparations ?: run {
            val dir = File(folder, "prepared").apply { mkdirs() }
            val neural = DesktopNeural(File(folder, "models"))
            Preparations(
                cache = PreparedCache(dir),
                facts = ::facts,
                wake = ::wake,
                extension = "mkv",
                whenRun = "On this computer while no film plays",
            ).also { made ->
                preparations = made
                start(made, neural)
                // Films left waiting from before go on.
                wake()
            }
        }
    }

    private fun facts(location: String): Pair<Long, Long>? {
        val file = File(location)
        if (file.isAbsolute) return file.takeIf { it.isFile }?.let { it.length() to it.lastModified() }
        return files(location)?.let { it.length() to it.lastModified() }
    }

    private fun wake() = synchronized(lock) {
        woken = true
        lock.notifyAll()
    }

    private fun start(preparations: Preparations, neural: DesktopNeural) {
        val cache = preparations.cache
        val runner = PrepareRunner(
            cache,
            DesktopPrepare({ files(it) }) { NeuralPrepareSteps.open(neural, it) },
            { PrepareConditions.Device(pluggedIn(), playing, hot = false, freeBytes = cache.dir.usableSpace) },
            progress = preparations::progress,
        )
        Thread({
            while (true) {
                synchronized(lock) {
                    while (!woken) lock.wait()
                    woken = false
                }
                val outcome = runCatching { runner.run() }.getOrDefault(PrepareRunner.Outcome.Done)
                preparations.waiting((outcome as? PrepareRunner.Outcome.Paused)?.reason)
                if (outcome != PrepareRunner.Outcome.Done) {
                    Thread.sleep(RETRY_MS)
                    wake()
                }
            }
        }, "prepare-ahead").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
            start()
        }
    }

    /** Whether the computer runs on mains power: false only where Linux says a mains supply is offline. */
    fun pluggedIn(supplies: File = File("/sys/class/power_supply")): Boolean {
        val mains = supplies.listFiles().orEmpty().filter {
            runCatching { File(it, "type").readText().trim() }.getOrNull() == "Mains"
        }
        if (mains.isEmpty()) return true
        return mains.any { runCatching { File(it, "online").readText().trim() }.getOrNull() == "1" }
    }

    private const val RETRY_MS = 30_000L
}
