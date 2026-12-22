package ru.ozero.desktop.vpn.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class KaringSchemeTest {
    @Test
    fun `dispatch selects only the platform handler and contains launcher failures`() {
        val unexpected = { error("Unexpected platform handler") }
        assertTrue(KaringScheme.dispatch("linux", { true }, unexpected))
        assertTrue(KaringScheme.dispatch("Windows 11", unexpected, { true }))
        assertFalse(KaringScheme.dispatch("Darwin", unexpected, unexpected))
        assertFalse(KaringScheme.dispatch("Linux", { error("Launch failed") }, unexpected))
        assertFalse(KaringScheme.dispatch("Windows", unexpected, { false }))
    }

    private fun linux(
        exec: String,
        connect: Boolean = true,
        handler: String = "karing.desktop",
        launch: (String, String) -> Boolean = { _, _ -> true },
    ): Boolean = KaringScheme.linux(
        connect,
        queryHandler = { handler },
        readDesktop = {
            assertEquals("karing.desktop", it)
            KaringScheme.DesktopEntry(
                "/test/karing.desktop",
                "[Desktop Entry]\nType=Application\nMimeType=x-scheme-handler/karing;\n$exec\n",
            )
        },
        launch = launch,
    )

    @Test
    fun `standard desktop entry sends background commands`() {
        val calls = mutableListOf<Pair<String, String>>()
        for (connect in listOf(true, false)) {
            assertTrue(
                linux("Exec=karing %U", connect) { path, uri ->
                    calls += path to uri
                    true
                },
            )
        }
        assertEquals(
            listOf(
                "/test/karing.desktop" to "karing://connect?background=true",
                "/test/karing.desktop" to "karing://disconnect?background=true",
            ),
            calls,
        )
        assertTrue(linux("""Exec="/opt/Karing App/karing" %U""") { _, _ -> true })
        assertTrue(linux("Exec=/usr/bin/karing %U") { _, _ -> true })
        assertTrue(linux("Exec=karing %u") { _, _ -> true })
    }

    @Test
    fun `linux rejects other executables arguments and desktop actions`() {
        for (exec in listOf(
            "Exec=sh -c karing",
            "Exec=env karing %U",
            "Exec=/usr/bin/other /usr/bin/karing",
            "Exec=notkaring %U",
            "Exec=relative/karing %U",
            "Exec=karing",
            "Exec=karing --background %U",
            "Exec=karing %U --extra",
            "Exec=karing %F",
            "Exec=karing %U %u",
            "Exec=other\n[Desktop Action Connect]\nExec=karing %U",
            "Exec=karing\nExec=other",
            "Name=Karing",
        )) {
            assertFalse(linux(exec))
        }
        assertFalse(linux("Exec=karing %U", handler = "other.desktop"))
        assertFalse(linux("Exec=karing %U") { _, _ -> false })
        assertFalse(linux("Exec=karing %U") { _, _ -> error("launch failed") })
        assertFalse(
            KaringScheme.linux(true, { "karing.desktop" }, { null }) { _, _ -> error("Unexpected launch") },
        )
        assertFalse(
            KaringScheme.linux(true, { error("query failed") }, { error("Unexpected read") }) { _, _ -> true },
        )
    }

    @Test
    fun `linux requires an active scheme association and validates both desktop variants`() {
        val system = "/usr/share/applications/karing.desktop"
        val bundled = "/opt/karing/data/applications/karing.desktop"
        val base = "[Desktop Entry]\nType=Application\nExec=karing %U\n"
        val mime = "MimeType=x-scheme-handler/karing;\n"
        fun attempt(
            path: String,
            content: String,
            handler: String = "karing.desktop",
            ready: Boolean = true,
            packageReady: Boolean = true,
        ): Boolean {
            var launched = false
            val result = KaringScheme.linux(
                true,
                { handler },
                { KaringScheme.DesktopEntry(path, content) },
                ready = { token ->
                    assertEquals("karing", token)
                    ready
                },
                packageReady = { packageReady },
                launch = { _, _ ->
                    launched = true
                    true
                },
            )
            assertEquals(result, launched)
            return result
        }
        assertTrue(attempt(system, base))
        assertTrue(attempt(bundled, base + mime))
        assertFalse(attempt(system, base, packageReady = false))
        assertTrue(attempt(system, base + mime, packageReady = false))
        assertFalse(attempt(bundled, base))
        assertFalse(attempt(system, base, handler = ""))
        assertFalse(attempt(system, base, handler = "other.desktop"))
        assertFalse(attempt(system, base, ready = false))
        assertFalse(attempt(bundled, base + mime, ready = false))
        for (invalid in listOf(
            base.replace("Type=Application", "Type=Link") + mime,
            base.replace("Type=Application\n", "") + mime,
            base + mime + "Hidden=true\n",
            base + mime + "DBusActivatable=true\n",
            base + "MimeType=text/plain;\n",
            base + "MimeType=\n",
            base + mime + "Exec=other\n",
            base + mime + "[Desktop Entry]\n",
        )) {
            assertFalse(attempt(bundled, invalid))
        }
    }

    @Test
    fun `windows resolves registered executable before sending`() {
        val calls = mutableListOf<String>()
        val path = """C:\Program Files\Karing\karing.exe"""
        for (connect in listOf(true, false)) {
            assertTrue(
                KaringScheme.windows(
                    connect,
                    choice = { "Karing.Url" },
                    command = {
                        assertEquals("Karing.Url", it)
                        "\"$path\" \"%1\""
                    },
                    fileExists = {
                        assertEquals(path, it)
                        true
                    },
                    running = {
                        assertEquals(path, it)
                        true
                    },
                    launch = { executable, uri ->
                        assertEquals(path, executable)
                        calls += uri
                        33
                    },
                ),
            )
        }
        assertEquals(listOf("karing://connect?background=true", "karing://disconnect?background=true"), calls)
        assertTrue(
            KaringScheme.windows(
                true,
                choice = { null },
                command = {
                    if (it == "karing") error("missing association")
                    assertEquals("clash", it)
                    """C:\Karing\karing.exe "%1""""
                },
                fileExists = { true },
                running = { true },
                launch = { _, _ -> 33 },
            ),
        )
    }

    @Test
    fun `windows refuses invalid registrations missing files and shell errors`() {
        fun attempt(choice: String?, command: String, exists: Boolean = true, result: Long = 33): Boolean =
            KaringScheme.windows(
                true, { choice }, { command }, { exists }, { true }, { _, _ -> result },
            )
        assertFalse(attempt("../bad", """C:\Karing\karing.exe "%1""""))
        assertFalse(attempt("karing", """C:\Windows\other.exe karing.exe"""))
        assertFalse(attempt("karing", """karing.exe "%1""""))
        assertFalse(attempt("karing", """"C:\Karing\karing.exe" "%1"""", exists = false))
        assertFalse(attempt("karing", """"C:\Karing\karing.exe" "%1"""", result = 32))
        assertFalse(
            KaringScheme.windows(
                true, { error("registry denied") }, { error("unexpected") }, { false }, { false }, { _, _ -> 33 },
            ),
        )
        assertFalse(
            KaringScheme.windows(
                true, { null }, { error("missing key") }, { false }, { false }, { _, _ -> 33 },
            ),
        )
    }

    @Test
    fun `windows never launches a different handler or a stopped instance`() {
        val commands = mutableListOf<String>()
        assertFalse(
            KaringScheme.windows(
                true,
                choice = { null },
                command = {
                    if (it == "karing") """C:\Windows\other.exe "%1"""" else """C:\Karing\karing.exe "%1""""
                },
                fileExists = { true },
                running = { false },
                launch = { _, uri ->
                    commands += uri
                    33
                },
            ),
        )
        assertEquals(emptyList<String>(), commands)
    }

    @Test
    fun `windows rejects network paths before checking files or processes`() {
        val checked = mutableListOf<String>()
        for (command in listOf(
            """ "\\server\share\karing.exe" "%1" """,
            """ "//server/share/karing.exe" "%1" """,
            """ "\\?\C:\Karing\karing.exe" "%1" """,
        )) {
            assertFalse(
                KaringScheme.windows(
                    true,
                    choice = { null },
                    command = { command },
                    fileExists = {
                        checked += it
                        true
                    },
                    running = {
                        checked += it
                        true
                    },
                    launch = { _, _ -> error("unexpected launch") },
                ),
            )
        }
        assertEquals(emptyList<String>(), checked)
    }

    private class FakeProcess(
        private val completed: Boolean,
        private val code: Int,
        private val interrupted: Boolean = false,
    ) : Process() {
        var destroyed = false
        var waited = false
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int = error("Unbounded wait")
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            assertEquals(5L, timeout)
            assertEquals(TimeUnit.SECONDS, unit)
            waited = true
            if (interrupted) throw InterruptedException()
            return completed
        }
        override fun exitValue(): Int {
            check(completed)
            return code
        }
        override fun destroy() {
            destroyed = true
        }
    }

    @Test
    fun `launch wait is bounded and handles failure`() {
        val success = FakeProcess(true, 0)
        val failed = FakeProcess(true, 1)
        val timeout = FakeProcess(false, 0)
        assertTrue(KaringScheme.awaitLaunch(success))
        assertFalse(KaringScheme.awaitLaunch(failed))
        assertTrue(KaringScheme.awaitLaunch(timeout))
        assertTrue(success.waited && failed.waited && timeout.waited)
        assertFalse(success.destroyed || failed.destroyed)
        assertTrue(timeout.destroyed)
    }

    @Test
    fun interruptedWaitDestroysProcessAndPreservesInterrupt() {
        val process = FakeProcess(false, 0, interrupted = true)
        try {
            assertTrue(KaringScheme.awaitLaunch(process))
            assertTrue(process.destroyed)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }
}
