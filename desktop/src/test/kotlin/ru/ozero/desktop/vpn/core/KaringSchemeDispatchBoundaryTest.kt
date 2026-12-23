package ru.ozero.desktop.vpn.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class KaringSchemeDispatchBoundaryTest {
    @Test
    fun `each Linux inspection failure prevents dispatch and preserves launch ordering`() {
        val stages = listOf("query", "read", "ready", "package", "launch")
        for (failed in stages + "none") {
            val calls = mutableListOf<String>()
            fun visit(stage: String) {
                calls += stage
                if (stage == failed) throw IllegalStateException(stage)
            }
            val result = KaringScheme.linux(
                connect = false,
                queryHandler = {
                    visit("query")
                    "karing.desktop"
                },
                readDesktop = {
                    visit("read")
                    KaringScheme.DesktopEntry(
                        "/usr/share/applications/karing.desktop",
                        "[Desktop Entry]\nType=Application\nExec=/opt/karing/karing %U\n",
                    )
                },
                ready = {
                    assertEquals("/opt/karing/karing", it)
                    visit("ready")
                    true
                },
                packageReady = {
                    assertEquals("/opt/karing/karing", it)
                    visit("package")
                    true
                },
                launch = { path, uri ->
                    assertEquals("/usr/share/applications/karing.desktop", path)
                    assertEquals("karing://disconnect?background=true", uri)
                    visit("launch")
                    true
                },
            )
            assertEquals(failed == "none", result, failed)
            val index = stages.indexOf(failed)
            assertEquals(if (index < 0) stages else stages.take(index + 1), calls, failed)
        }
    }

    @Test
    fun `explicit MIME registration skips package proof but still requires a running executable`() {
        for (ready in listOf(false, true)) {
            var launches = 0
            val result = KaringScheme.linux(
                connect = true,
                queryHandler = { "karing.desktop" },
                readDesktop = {
                    KaringScheme.DesktopEntry(
                        "/home/user/.local/share/applications/karing.desktop",
                        "[Desktop Entry]\nType=Application\nExec=karing %u\nMimeType=x-scheme-handler/karing;\n",
                    )
                },
                ready = { ready },
                packageReady = { error("Package proof is not required for an explicit registration") },
                launch = { _, _ ->
                    launches++
                    true
                },
            )
            assertEquals(ready, result)
            assertEquals(if (ready) 1 else 0, launches)
        }
    }

    @Test
    fun `untrusted desktop command forms never dispatch`() {
        val commands = listOf(
            "karing %U --extra", "env karing %U", "karing %f", "karing %U %u",
            "karing;other %U", "relative/karing %U", "\"/opt/karing\\evil\" %U",
        )
        for (command in commands) {
            val candidate = KaringLinuxDesktop.candidate(
                KaringScheme.DesktopEntry(
                    "/usr/share/applications/karing.desktop",
                    "[Desktop Entry]\nType=Application\nExec=$command\n",
                ),
            )
            assertFalse(candidate != null, command)
        }
        assertTrue(
            KaringLinuxDesktop.candidate(
                KaringScheme.DesktopEntry(
                    "/usr/share/applications/karing.desktop",
                    "[Desktop Entry]\nType=Application\nExec=\"/opt/Karing App/karing\" %U\n",
                ),
            ) != null,
        )
    }
}
