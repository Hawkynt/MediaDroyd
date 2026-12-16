package com.hawkynt.mediadroyd.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class ScreenKeeperTest {

    private fun locks(): String =
        ProcessBuilder("systemd-inhibit", "--list", "--no-pager").redirectErrorStream(true).start()
            .inputStream.bufferedReader().readText()

    private fun waitFor(condition: () -> Boolean): Boolean {
        val until = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < until) {
            if (condition()) return true
            Thread.sleep(20)
        }
        return false
    }

    @Test
    fun `on Linux, while something plays the system holds an idle lock in MediaDroyd's name, and lets go after`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux") && File("/usr/bin/systemd-inhibit").canExecute())
        assumeTrue(runCatching { locks() }.getOrNull()?.contains("WHO") == true)
        // A machine without a user session (a CI runner) may grant a lock and still list none: the test then has
        // nothing to look at. A probe lock, held a moment, shows which kind of machine this is.
        val probe = runCatching {
            ProcessBuilder("systemd-inhibit", "--what=idle", "--who=MediaDroyd-probe", "--why=probe", "sleep", "5")
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        }.getOrNull()
        val listed = probe != null && waitFor { locks().contains("MediaDroyd-probe") }
        probe?.descendants()?.forEach { it.destroy() }
        probe?.destroy()
        probe?.waitFor()
        assumeTrue(listed)
        waitFor { !locks().contains("MediaDroyd-probe") }
        ScreenKeeper.forThisSystem().use { keeper ->
            keeper.keepOn(true)
            assertTrue(waitFor { locks().lines().any { it.startsWith("MediaDroyd ") } })
            keeper.keepOn(false)
            assertTrue(waitFor { !locks().lines().any { it.startsWith("MediaDroyd ") } })
        }
    }

    @Test
    fun `given the app's process dies without letting go, the idle lock's holder ends with it`() {
        val command = ScreenKeeper.holdCommand("idle", ProcessHandle.current().pid())
        assertEquals(listOf("systemd-inhibit", "--what=idle"), command.take(2))
        // The held command ends when the given process is gone: shown here with a process that is already gone.
        assumeTrue(System.getProperty("os.name").startsWith("Linux"))
        val gone = ProcessBuilder("true").start().apply { waitFor() }.pid()
        val held = ScreenKeeper.holdCommand("idle", gone).dropWhile { !it.startsWith("--mode") }.drop(1)
        val process = ProcessBuilder(held).redirectErrorStream(true).start()
        assertTrue(process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS))
    }
}
