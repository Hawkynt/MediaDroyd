package com.hawkynt.mediadroyd.desktop

import kotlin.system.exitProcess

/**
 * Ends the app [afterMs] after its main window was closed, should anything in shutting down hang or fail and keep the
 * process alive; the shutdown hooks (the idle lock, the monitor's own mode) still run. A process that ends in time
 * takes the deadline with it, being a daemon thread.
 */
object ClosingDeadline {

    /** How long shutting down may take before the app is ended anyway. */
    const val AFTER_MS = 5_000L

    /** Starts the deadline; [end] is what ends the app (the process, unless a test says otherwise). */
    fun start(afterMs: Long = AFTER_MS, end: () -> Unit = { exitProcess(0) }): Thread =
        Thread({
            try {
                Thread.sleep(afterMs)
                end()
            } catch (_: InterruptedException) {
                // Called off.
            }
        }, "mediadroyd-closing").apply {
            isDaemon = true
            start()
        }
}
