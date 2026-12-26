package ru.ozero.desktop.vpn.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class KaringSchemeFailureMatrixTest {
    @Test
    fun `windows readiness requires a registered running Karing and handles inspection failure`() {
        val path = """C:\Apps\Karing\karing.exe"""
        for ((exists, active, expected) in listOf(
            Triple(false, true, false),
            Triple(true, false, false),
            Triple(true, true, true),
        )) {
            assertEquals(
                expected,
                KaringScheme.windowsReady(
                    choice = { "Karing.Url" },
                    command = { "\"$path\" \"%1\"" },
                    fileExists = { exists },
                    running = { active },
                ),
            )
        }
        assertFalse(
            KaringScheme.windowsReady(
                choice = { error("registry unavailable") },
                command = { error("Unexpected command") },
                fileExists = { error("Unexpected file check") },
                running = { error("Unexpected process check") },
            ),
        )
    }

    @Test
    fun `windows tries the next registration when a candidate cannot be inspected`() {
        val calls = mutableListOf<String>()
        val path = """C:\Apps\Karing\karing.exe"""
        val result = KaringScheme.windows(
            connect = false,
            choice = { scheme ->
                calls += "choice:$scheme"
                if (scheme == "karing") "Karing.Url" else null
            },
            command = { id ->
                calls += "command:$id"
                "\"$path\" \"%1\""
            },
            fileExists = {
                calls += "exists:$it"
                true
            },
            running = {
                calls += "running:$it"
                if (calls.count { call -> call.startsWith("running:") } == 1) error("access denied")
                true
            },
            launch = { executable, uri ->
                calls += "launch:$executable:$uri"
                33
            },
        )
        assertTrue(result)
        assertEquals(
            listOf(
                "choice:karing", "command:Karing.Url", "exists:$path", "running:$path",
                "choice:clash", "command:clash", "exists:$path", "running:$path",
                "launch:$path:karing://disconnect?background=true",
            ),
            calls,
        )
    }

    @Test
    fun `windows rejects malformed commands and contains launch exceptions`() {
        val inspected = mutableListOf<String>()
        val malformed = listOf(
            "" to false,
            "\"unterminated" to false,
            """C:\Apps\notkaring.exe "%1"""" to false,
            """"C:\Apps\karing.exe" "%1"""" to true,
        )
        for ((command, valid) in malformed) {
            inspected.clear()
            val result = KaringScheme.windows(
                connect = true,
                choice = { "Karing.Url" },
                command = { command },
                fileExists = {
                    inspected += "exists"
                    true
                },
                running = {
                    inspected += "running"
                    true
                },
                launch = { _, _ -> error("launch denied") },
            )
            assertFalse(result)
            assertEquals(if (valid) listOf("exists", "running") else emptyList<String>(), inspected)
        }
    }

    @Test
    fun `linux only accepts executable in the desktop entry and handles read errors`() {
        val launches = mutableListOf<String>()
        val entries = listOf(
            "[Desktop Action Connect]\nExec=karing %U",
            "[Desktop Entry]\nExec=\"unterminated",
            "[Desktop Entry]\nExec=karing-other %U",
            "[Desktop Entry]\nExec=karing\n[Desktop Entry]\nExec=karing",
            "[Desktop Entry]\nType=Application\nMimeType=x-scheme-handler/karing;\n" +
                "Exec=\"/opt/Karing App/karing\" %U\n[Desktop Action Other]\nExec=other",
        )
        for ((index, content) in entries.withIndex()) {
            val result = KaringScheme.linux(
                connect = true,
                queryHandler = { " karing.desktop\n" },
                readDesktop = { KaringScheme.DesktopEntry("/test/karing.desktop", content) },
                launch = { path, uri ->
                    launches += "$path:$uri"
                    true
                },
            )
            assertEquals(index == entries.lastIndex, result)
        }
        assertEquals(listOf("/opt/Karing App/karing:karing://connect?background=true"), launches)
        assertFalse(
            KaringScheme.linux(true, { "karing.desktop" }, { error("read denied") }) { _, _ ->
                error("Unexpected launch")
            },
        )
    }
}
