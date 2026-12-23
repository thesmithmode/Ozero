package ru.ozero.desktop.engines.masque

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import org.junit.jupiter.api.io.TempDir

internal class DesktopMasqueAdapterLifecycleTest : DesktopMasqueLifecycleFixture() {
    @Test
    fun `only complete revisions from the session workspace are accepted`(@TempDir directory: Path) {
        val marker = directory.resolve("ready")
        val revision = directory.resolve("ready.revision")
        assertEquals(null, readMasqueRevision(marker))
        for (invalid in listOf("", "a".repeat(31), "a".repeat(33), "A".repeat(32), "a".repeat(32) + "\n")) {
            Files.writeString(revision, invalid)
            assertEquals(null, readMasqueRevision(marker))
        }
        val valid = "0123456789abcdef".repeat(2)
        Files.writeString(revision, valid)
        assertEquals(null, readMasqueRevision(marker))
        Files.writeString(marker, "ready")
        assertEquals(valid, readMasqueRevision(marker))
        Files.delete(revision)
        Files.createDirectory(revision)
        assertEquals(null, readMasqueRevision(marker))
    }

    @Test
    fun `a child that exits during the grace wait never receives a forced stop`() {
        val children = listOf(true, false).map { waitResult ->
            object : FakeProcess() {
                override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
                    assertEquals(1L, unit.toSeconds(timeout))
                    finish()
                    return waitResult
                }
            }
        }
        var index = 0
        val runtime = DesktopMasqueRuntime(
            launch = { _, _, marker ->
                publishTestMasqueReady(marker)
                children[index++]
            },
            allocateLoopbackPort = { 43_124 },
            nanoTime = { 0L },
            sleep = { error("Unexpected readiness delay") },
            readinessProbe = { true },
        )
        val adapter = adapter(runtime)
        val config = JSONObject().put("profileJson", DesktopMasqueLifecycleFixture.PROFILE_JSON).put("transport", "H2")
            .put("ipv6Enabled", false).toString()
        children.forEach { child ->
            val session = adapter.start(config)
            adapter.stop()
            session.close()
            assertFalse(session.isAlive())
            assertFalse(child.isAlive)
            assertEquals(0, child.forcibleStops)
            assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
        }
    }

    @Test
    fun `invalid IPv4 octets are rejected in all endpoint fields before workspace creation`() {
        val process = FakeProcess()
        val adapter = adapter(runtime(process, ready = true, onLaunch = { error("Unexpected launch") }))
        for (field in listOf("endpoint_v4", "ipv4", "endpoint_h2_v4")) {
            for (value in listOf("192.0.2.-1", "192.0.2.256", "192.0.2.01", "192.0.2.x")) {
                val profile = JSONObject(DesktopMasqueLifecycleFixture.PROFILE_JSON).put(field, value)
                assertThrows(IllegalArgumentException::class.java) {
                    adapter.start(profile.toString(), MasqueTransport.H2, true)
                }
            }
        }
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `system launch supplies a private readiness path without inherited proxy settings`() {
        val runtime = DesktopMasqueRuntime.system { error("Unexpected readiness probe") }
        val port = runtime.allocateLoopbackPort()
        assertTrue(port in 1..65535)
        val marker = directory.resolve("ready")
        val script = """
            set -e
            test -z "${'$'}HTTP_PROXY${'$'}HTTPS_PROXY${'$'}ALL_PROXY${'$'}http_proxy${'$'}https_proxy${'$'}all_proxy"
            pwd > "${'$'}OZERO_MASQUE_READY_FILE"
        """.trimIndent()
        val child = runtime.launch(listOf("/bin/sh", "-c", script), directory, marker)
        try {
            assertTrue(child.waitFor(5, TimeUnit.SECONDS))
            assertEquals(0, child.exitValue())
            assertEquals(directory.toRealPath(), Path.of(Files.readString(marker).trim()).toRealPath())
        } finally {
            if (child.isAlive) child.destroyForcibly()
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `Windows selects the executable readiness hook and reports both failed endpoint families`() {
        val commands = mutableListOf<List<String>>()
        val runtime = runtime(FakeProcess().apply { finish() }, ready = false, onLaunch = { commands += it })
        val adapter = adapter(runtime)
        val profile = JSONObject(DesktopMasqueLifecycleFixture.PROFILE_JSON)
            .put("endpoint_h2_v6", "2001:db8::8")
            .toString()
        val previous = System.setProperty("os.name", "Windows 11")
        try {
            val failure = assertThrows(MasqueException::class.java) {
                adapter.start(profile, MasqueTransport.H2, true)
            }
            assertTrue(failure.message.orEmpty().contains("H2/IPv4: no output; H2/IPv6: no output"))
        } finally {
            System.setProperty("os.name", previous)
        }
        assertEquals(listOf(false, true), commands.map { "--ipv6" in it })
        for (command in commands) {
            assertTrue(command[command.indexOf("--on-connect") + 1].endsWith("ozero-masque-ready.exe"))
        }
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `readiness timeout terminates process and removes private workspace`() {
        val process = FakeProcess()
        var now = 0L
        val runtime = runtime(process, ready = false, nanoTime = { now }, sleep = { now += it * 1_000_000 })
        val adapter = adapter(runtime)

        assertThrows(MasqueException::class.java) {
            adapter.start(DesktopMasqueLifecycleFixture.PROFILE_JSON, MasqueTransport.H2, true)
        }

        assertFalse(process.isAlive)
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `session close confirms process exit and removes private workspace`() {
        val process = FakeProcess(forceAfter = 2)
        val runtime = runtime(process, ready = true)
        val adapter = adapter(runtime)
        val config = JSONObject()
            .put("profileJson", DesktopMasqueLifecycleFixture.PROFILE_JSON)
            .put("transport", "H2")
            .put("ipv6Enabled", true)
            .toString()
        val session = adapter.start(config)

        assertTrue(adapter.isReady())
        assertTrue(Files.list(privateRoot()).use { it.findAny().isPresent })
        session.close()

        assertFalse(process.isAlive)
        assertEquals(2, process.forcibleStops)
        assertFalse(session.isAlive())
        assertFalse(adapter.isReady())
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `stubborn active process retains private files until stop is retried`() {
        val process = FakeProcess(forceAfter = 4)
        val adapter = adapter(runtime(process, ready = true))
        adapter.start(DesktopMasqueLifecycleFixture.PROFILE_JSON, MasqueTransport.H2, true)

        val failure = assertThrows(MasqueException::class.java) { adapter.stop() }
        assertEquals("MASQUE process did not stop", failure.message)
        assertTrue(process.isAlive)
        assertFalse(adapter.isReady())
        assertTrue(Files.list(privateRoot()).use { it.findAny().isPresent })

        adapter.stop()
        assertFalse(process.isAlive)
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `failed startup cannot fall back while its process still owns the workspace`() {
        val process = FakeProcess(forceAfter = 4)
        var now = 0L
        var launches = 0
        val adapter = adapter(
            runtime(
                process,
                ready = false,
                nanoTime = { now },
                sleep = { now += it * 1_000_000L },
                onLaunch = { launches++ },
            ),
        )

        assertThrows(MasqueException::class.java) {
            adapter.start(DesktopMasqueLifecycleFixture.PROFILE_JSON, MasqueTransport.AUTO, false)
        }
        assertEquals(1, launches)
        assertTrue(process.isAlive)
        assertFalse(adapter.isReady())
        assertTrue(Files.list(privateRoot()).use { it.findAny().isPresent })

        adapter.stop()
        assertFalse(process.isAlive)
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `desktop socks tunnel keeps IPv6 enabled for dual stack traffic`() {
        val process = FakeProcess(forceAfter = 2)
        var launchedCommand = emptyList<String>()
        val runtime = runtime(process, ready = true, onLaunch = { launchedCommand = it })
        val adapter = adapter(runtime)
        val config = JSONObject()
            .put("profileJson", DesktopMasqueLifecycleFixture.PROFILE_JSON)
            .put("transport", "H2")
            .put("ipv6Enabled", true)
            .toString()

        adapter.start(config).close()

        assertFalse("--no-tunnel-ipv6" in launchedCommand)
        val readyHookIndex = launchedCommand.indexOf("--on-connect")
        assertTrue(readyHookIndex >= 0)
        val expectedHook = if (isWindows()) "ozero-masque-ready.exe" else "ozero-masque-ready"
        assertTrue(launchedCommand[readyHookIndex + 1].endsWith(expectedHook))
        val disconnectHookIndex = launchedCommand.indexOf("--on-disconnect")
        assertTrue(disconnectHookIndex >= 0)
        assertEquals(launchedCommand[readyHookIndex + 1], launchedCommand[disconnectHookIndex + 1])
    }

    @Test
    fun `process exit during startup removes workspace without probing`() {
        val process = FakeProcess().apply { finish() }
        var probes = 0
        val runtime = runtime(process, ready = true, probe = {
            probes++
            true
        })
        val adapter = adapter(runtime)

        assertThrows(MasqueException::class.java) {
            adapter.start(DesktopMasqueLifecycleFixture.PROFILE_JSON, MasqueTransport.H2, true)
        }

        assertFalse(process.isAlive)
        assertEquals(0, probes)
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `startup failure names the last usque log line for each attempt`() {
        val process = FakeProcess(
            output = "Establishing MASQUE connection to 192.0.2.1:443\n" +
                "Failed to connect tunnel: failed to dial connect-ip: timeout: no recent network activity\n" +
                "SOCKS proxy listening on 127.0.0.1:1234\n\n",
        )
        var now = 0L
        val runtime = runtime(process, ready = false, nanoTime = { now }, sleep = { now += it * 1_000_000 })
        val adapter = adapter(runtime)

        val error = assertThrows(MasqueException::class.java) {
            adapter.start(DesktopMasqueLifecycleFixture.PROFILE_JSON, MasqueTransport.H2, true)
        }

        assertEquals(
            "MASQUE did not become ready on any configured transport " +
                "(H2/IPv4: Failed to connect tunnel: failed to dial connect-ip: timeout: no recent network activity)",
            error.message,
        )
    }

    @Test
    fun `startup failure without usque output says so`() {
        val process = FakeProcess().apply { finish() }
        val adapter = adapter(runtime(process, ready = false))

        val error = assertThrows(MasqueException::class.java) {
            adapter.start(DesktopMasqueLifecycleFixture.PROFILE_JSON, MasqueTransport.H2, true)
        }

        assertTrue(error.message!!.endsWith("(H2/IPv4: no output)"))
    }

    @Test
    fun `launch failure removes private workspace and config`() {
        val process = FakeProcess()
        val runtime = runtime(process, ready = false, launchFailure = true)
        val adapter = adapter(runtime)

        assertThrows(MasqueException::class.java) {
            adapter.start(DesktopMasqueLifecycleFixture.PROFILE_JSON, MasqueTransport.H2, true)
        }

        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `interrupted readiness cleans up the child and restores interruption`() {
        val process = FakeProcess(forceAfter = 1)
        val runtime = runtime(
            process,
            ready = true,
            probe = {
                Thread.currentThread().interrupt()
                true
            },
        )
        val adapter = adapter(runtime)
        try {
            val failure = assertThrows(MasqueException::class.java) {
                adapter.start(DesktopMasqueLifecycleFixture.PROFILE_JSON, MasqueTransport.H2, true)
            }
            assertEquals("MASQUE startup interrupted", failure.message)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
        assertFalse(process.isAlive)
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `interrupted launch does not retry another transport and removes workspace`() {
        var launches = 0
        val runtime = DesktopMasqueRuntime(
            launch = { _, _, _ ->
                launches++
                Thread.currentThread().interrupt()
                throw IOException("launch interrupted")
            },
            allocateLoopbackPort = { 43_124 },
            nanoTime = { 0L },
            sleep = { error("Unexpected readiness delay") },
            readinessProbe = { error("Unexpected readiness probe") },
        )
        val adapter = adapter(runtime)
        try {
            val failure = assertThrows(MasqueException::class.java) {
                adapter.start(DesktopMasqueLifecycleFixture.PROFILE_JSON, MasqueTransport.AUTO, true)
            }
            assertEquals("MASQUE startup interrupted", failure.message)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
        assertEquals(1, launches)
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }
}

internal abstract class DesktopMasqueLifecycleFixture {
    @TempDir
    lateinit var directory: Path

    protected fun JSONObject.deepCopy(): JSONObject = JSONObject(toString())

    protected fun adapter(runtime: DesktopMasqueRuntime): DesktopMasqueAdapter {
        val binary = Files.createFile(directory.resolve("usque"))
        if (Files.getFileStore(binary).supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(
                binary,
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE,
                ),
            )
        }
        return DesktopMasqueAdapter(binary, privateRoot(), runtime)
    }

    protected fun privateRoot(): Path = directory.resolve("private").also { Files.createDirectories(it) }

    protected fun isWindows(): Boolean = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)

    protected fun runtime(
        process: FakeProcess,
        ready: Boolean,
        nanoTime: () -> Long = System::nanoTime,
        sleep: (Long) -> Unit = Thread::sleep,
        probe: () -> Boolean = { ready },
        launchFailure: Boolean = false,
        onLaunch: (List<String>) -> Unit = {},
    ) = DesktopMasqueRuntime(
        launch = { command, workspace, readyFile ->
            if (launchFailure) throw IOException("test launch failure")
            onLaunch(command)
            if (ready) publishTestMasqueReady(readyFile)
            process
        },
        allocateLoopbackPort = { 43124 },
        nanoTime = nanoTime,
        sleep = sleep,
        readinessProbe = { probe() },
    )

    protected open class FakeProcess(private val forceAfter: Int = 0, private val output: String = "") : Process() {
        private val exit = CompletableFuture<Process>()
        private var alive = true
        var forcibleStops = 0
            private set

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(output.toByteArray())
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int = exitValue()
        override fun exitValue(): Int = if (alive) throw IllegalThreadStateException() else 0
        override fun destroy() = Unit
        override fun isAlive(): Boolean = alive
        override fun destroyForcibly(): Process {
            forcibleStops++
            if (forcibleStops >= forceAfter) finish()
            return this
        }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = !alive
        override fun onExit(): CompletableFuture<Process> = exit

        fun finish() {
            alive = false
            exit.complete(this)
        }
    }

    companion object {
        const val PROFILE_JSON =
            """{"private_key":"private","endpoint_pub_key":"public","endpoint_v4":"192.0.2.1","ipv4":"172.16.0.2",""" +
                """"ipv6":"2001:db8::2","id":"account-id","access_token":"token"}"""
    }
}
