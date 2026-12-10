package com.hawkynt.mediadroyd.desktop

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DesktopPreparingTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun supply(root: File, name: String, type: String, online: String?) {
        File(root, name).apply {
            mkdirs()
            File(this, "type").writeText("$type\n")
            online?.let { File(this, "online").writeText("$it\n") }
        }
    }

    @Test
    fun `a laptop on its battery waits, plugged in it renders`() {
        val root = folder.newFolder()
        supply(root, "BAT0", "Battery", null)
        supply(root, "AC", "Mains", "0")
        assertFalse(DesktopPreparing.pluggedIn(root))
        File(root, "AC/online").writeText("1\n")
        assertTrue(DesktopPreparing.pluggedIn(root))
    }

    @Test
    fun `a computer that says nothing of its power counts as plugged in`() {
        assertTrue(DesktopPreparing.pluggedIn(folder.newFolder()))
        assertTrue(DesktopPreparing.pluggedIn(File(folder.root, "missing")))
    }
}
