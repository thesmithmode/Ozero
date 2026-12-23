package ru.ozero.desktop.vpn.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class KaringExplicitDesktopEntryTest {
    @Test
    fun `explicit false flags and ignored blank or comment lines preserve legitimate registered launcher`() {
        val content =
            "[Desktop Entry]\n# Hidden=true\n\nType=Application\n" +
                "Hidden=FALSE\nDBusActivatable=false\nMimeType=x-scheme-handler/karing;\n" +
                "Exec=karing %U\n"
        val candidate = KaringLinuxDesktop.candidate(KaringScheme.DesktopEntry("/fixture/karing.desktop", content))
        assertEquals(KaringLinuxDesktop.Candidate("karing", false), candidate)
        assertNull(
            KaringLinuxDesktop.candidate(
                KaringScheme.DesktopEntry(
                    "/fixture/karing.desktop",
                    content.replace("Exec=karing", "Exec=/tmp/notkaring"),
                ),
            ),
        )
    }

    @Test
    fun `absent PATH is not resolved using the current directory`() {
        assertNull(KaringLinuxExecutable.resolveLinuxExecutable("karing", null))
    }

    @Test
    fun `unavailable desktop association fails without advancing to native launch or filesystem queries`() {
        assertFalse(
            KaringScheme.windowsReady(
                choice = { error("Registry access unavailable") },
                command = { error("Must not resolve a command") },
                fileExists = { error("Must not inspect a file") },
                running = { error("Must not inspect a process") },
            ),
        )
    }
}
