package ru.ozero.desktop.engines.masque

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

class MasqueCancellationRecoveryTest {
    @TempDir
    lateinit var directory: Path
    private val children = mutableListOf<Child>()
    private val workspaces = mutableListOf<Path>()

    @Test
    fun `automatic transport reports each failed endpoint and removes every workspace`() {
        val adapter = adapter(launch = { throw IOException("launch refused") })
        val profile = JSONObject(PROFILE)
            .put("endpoint_v6", "2001:db8::1")
            .put("endpoint_h2_v6", "2001:db8::3")
            .toString()

        val failure = assertThrows(MasqueException::class.java) {
            adapter.start(profile, MasqueTransport.AUTO, ipv6Enabled = true)
        }

        val message = failure.message.orEmpty()
        listOf("H3/IPv4", "H3/IPv6", "H2/IPv4", "H2/IPv6").forEach {
            assertTrue(message.contains("$it: could not launch usque: launch refused"))
        }
        assertEquals(4, workspaces.distinct().size)
        assertTrue(workspaces.none { Files.exists(it) })
        assertFalse(adapter.isReady())
    }

    private fun adapter(
        root: Path = directory.resolve("private"),
        marker: Boolean = true,
        probe: () -> Boolean = { true },
        afterConfigWrite: () -> Unit = {},
        launch: () -> Child = { Child() },
    ): DesktopMasqueAdapter {
        val binary = Files.createFile(directory.resolve("usque"))
        if (Files.getFileStore(binary).supportsFileAttributeView("posix")) {
            assertTrue(binary.toFile().setExecutable(true, true))
        }
        val runtime = DesktopMasqueRuntime(
            launch = { _, workspace, readyFile ->
                workspaces.add(workspace)
                if (marker) publishTestMasqueReady(readyFile)
                launch().also(children::add)
            },
            allocateLoopbackPort = { 43821 },
            nanoTime = System::nanoTime,
            sleep = { throw InterruptedException("cancelled during start") },
            readinessProbe = { probe() },
            afterConfigWrite = afterConfigWrite,
        )
        return DesktopMasqueAdapter(binary, root, runtime)
    }

    @Test
    fun `cancelled readiness polling preserves interruption and skips transport fallback`() {
        val adapter = adapter(marker = false)
        val failure = checkInterrupt {
            assertThrows(MasqueException::class.java) { adapter.start(profileJson = PROFILE) }
        }
        assertEquals("MASQUE startup interrupted", failure.message)
        assertTrue(failure.cause is InterruptedException)
        assertFalse(adapter.isReady())
        assertFalse(children.single().isAlive)
        assertFalse(Files.exists(workspaces.single()))
    }

    @Test
    fun `interrupted startup does not launch either transport and removes its workspace`() {
        var written = 0
        val adapter = adapter(afterConfigWrite = {
            Files.list(directory.resolve("private")).use { paths ->
                val workspace = paths.toList().single()
                assertTrue(Files.isRegularFile(workspace.resolve("config.json")))
            }
            written++
            Thread.currentThread().interrupt()
        })
        for (transport in listOf(MasqueTransport.H2, MasqueTransport.H3)) {
            val failure = checkInterrupt {
                assertThrows(MasqueException::class.java) { adapter.start(PROFILE, transport) }
            }
            assertEquals("MASQUE startup interrupted", failure.message)
            assertTrue(failure.cause is InterruptedException)
            assertTrue(children.isEmpty())
            assertTrue(workspaces.isEmpty())
            assertEquals(0L, Files.list(directory.resolve("private")).use { it.count() })
            assertFalse(adapter.isReady())
        }
        assertEquals(2, written)
    }

    @Test
    fun `registration cancellation terminates the child even if the second wait is interrupted`() {
        val adapter = adapter(launch = { Child(interrupted = true) })
        val failure = checkInterrupt { assertThrows(MasqueException::class.java) { adapter.register(true) } }
        assertEquals("MASQUE registration interrupted", failure.message)
        assertEquals(1, children.single().forced)
        assertFalse(children.single().isAlive)
        assertFalse(Files.exists(workspaces.single()))
    }

    @Test
    fun `registration cleans up after launch failure and a successful child missing its profile`() {
        var attempts = 0
        val adapter = adapter(launch = {
            if (++attempts == 1) throw IOException("launch refused")
            Child(alive = false)
        })
        repeat(2) {
            val failure = assertThrows(MasqueException::class.java) { adapter.register(true) }
            assertEquals("MASQUE registration could not access its private workspace", failure.message)
            assertTrue(failure.cause is IOException)
            assertFalse(Files.exists(workspaces.last()))
        }
        assertEquals(2, workspaces.distinct().size)
    }

    @Test
    fun `stop escalates refused graceful termination once and a fresh start can reuse the port`() {
        val adapter = adapter(launch = { Child(refuseDestroy = true) })
        repeat(2) {
            val session = adapter.start(profileJson = PROFILE)
            assertEquals(43821, session.port)
            assertTrue(adapter.isReady())
            adapter.close()
            adapter.close()
            assertFalse(adapter.isReady())
            assertEquals(1, children.last().forced)
            assertFalse(Files.exists(workspaces.last()))
        }
        assertEquals(2, workspaces.distinct().size)
    }

    @Test
    fun `stop waits for the final forced termination before removing the workspace`() {
        val adapter = adapter(launch = { Child(delayedForce = true) })
        adapter.start(profileJson = PROFILE)

        adapter.stop()

        assertEquals(3, children.single().forced)
        assertFalse(children.single().isAlive)
        assertFalse(Files.exists(workspaces.single()))
    }

    @Test
    fun `a child dying inside the probe cannot remain ready despite a successful response`() {
        var count = 0
        val adapter = adapter(probe = {
            if (++count == 2) children.single().alive = false
            true
        })
        adapter.start(profileJson = PROFILE)
        assertFalse(adapter.isReady())
        assertFalse(adapter.isReady())
        assertEquals(2, count)
        adapter.close()
        assertFalse(Files.exists(workspaces.single()))
    }

    @Test
    fun `missing executable fails before allocating a workspace`() {
        val adapter = adapter()
        Files.delete(directory.resolve("usque"))
        val failure = assertThrows(MasqueException::class.java) { adapter.register(true) }
        assertEquals("usque executable not found", failure.message)
        assertTrue(workspaces.isEmpty())
        assertFalse(Files.exists(directory.resolve("private")))
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `a symlink cannot redirect a private registration or tunnel workspace`() {
        val target = Files.createDirectory(directory.resolve("external"))
        val link = Files.createSymbolicLink(directory.resolve("link"), target)
        val adapter = adapter(root = link)
        assertThrows(IllegalArgumentException::class.java) { adapter.register(true) }
        assertThrows(IllegalArgumentException::class.java) { adapter.start(profileJson = PROFILE) }
        assertTrue(workspaces.isEmpty())
        assertEquals(0L, Files.list(target).use { it.count() })
    }

    private fun <T> checkInterrupt(action: () -> T): T = try {
        action().also { assertTrue(Thread.currentThread().isInterrupted) }
    } finally {
        Thread.interrupted()
    }

    private class Child(
        var alive: Boolean = true,
        private val interrupted: Boolean = false,
        private val refuseDestroy: Boolean = false,
        private val delayedForce: Boolean = false,
    ) : Process() {
        var forced = 0

        override fun isAlive() = alive
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = InputStream.nullInputStream()
        override fun getErrorStream(): InputStream = InputStream.nullInputStream()
        override fun exitValue() = if (alive) throw IllegalThreadStateException() else 0
        override fun waitFor() = exitValue()

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            if (interrupted) throw InterruptedException("cancelled")
            if (delayedForce && forced >= 3) alive = false
            return !alive
        }

        override fun destroy() {
            if (refuseDestroy) throw IOException("shutdown refused")
            if (!interrupted && !delayedForce) alive = false
        }

        override fun destroyForcibly(): Process {
            forced++
            if (!delayedForce) alive = false
            return this
        }
    }

    private companion object {
        const val PROFILE =
            """{"private_key":"private","endpoint_pub_key":"public","endpoint_v4":"192.0.2.1","ipv4":"172.16.0.2",""" +
                """"ipv6":"2001:db8::2","id":"account-id","access_token":"token"}"""
    }
}
