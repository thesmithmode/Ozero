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

class DesktopMasqueAdapterLifecycleTest {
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
        val config = JSONObject().put("profileJson", PROFILE_JSON).put("transport", "H2")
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
                val profile = JSONObject(PROFILE_JSON).put(field, value)
                assertThrows(IllegalArgumentException::class.java) {
                    adapter.start(profile.toString(), MasqueTransport.H2, true)
                }
            }
        }
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @TempDir
    lateinit var directory: Path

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
        val profile = JSONObject(PROFILE_JSON).put("endpoint_h2_v6", "2001:db8::8").toString()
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

        assertThrows(MasqueException::class.java) { adapter.start(PROFILE_JSON, MasqueTransport.H2, true) }

        assertFalse(process.isAlive)
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `session close confirms process exit and removes private workspace`() {
        val process = FakeProcess(forceAfter = 2)
        val runtime = runtime(process, ready = true)
        val adapter = adapter(runtime)
        val config = JSONObject()
            .put("profileJson", PROFILE_JSON)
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
        adapter.start(PROFILE_JSON, MasqueTransport.H2, true)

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

        assertThrows(MasqueException::class.java) { adapter.start(PROFILE_JSON, MasqueTransport.AUTO, false) }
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
            .put("profileJson", PROFILE_JSON)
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

        assertThrows(MasqueException::class.java) { adapter.start(PROFILE_JSON, MasqueTransport.H2, true) }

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

        val error = assertThrows(MasqueException::class.java) { adapter.start(PROFILE_JSON, MasqueTransport.H2, true) }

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

        val error = assertThrows(MasqueException::class.java) { adapter.start(PROFILE_JSON, MasqueTransport.H2, true) }

        assertTrue(error.message!!.endsWith("(H2/IPv4: no output)"))
    }

    @Test
    fun `launch failure removes private workspace and config`() {
        val process = FakeProcess()
        val runtime = runtime(process, ready = false, launchFailure = true)
        val adapter = adapter(runtime)

        assertThrows(MasqueException::class.java) { adapter.start(PROFILE_JSON, MasqueTransport.H2, true) }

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
                adapter.start(PROFILE_JSON, MasqueTransport.H2, true)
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
                adapter.start(PROFILE_JSON, MasqueTransport.AUTO, true)
            }
            assertEquals("MASQUE startup interrupted", failure.message)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
        assertEquals(1, launches)
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `AUTO continues to H2 after an H3 process launch failure`() {
        val h2 = FakeProcess(forceAfter = 1)
        val commands = mutableListOf<List<String>>()
        val runtime = DesktopMasqueRuntime(
            launch = { command, _, marker ->
                commands += command
                if ("--http2" !in command) throw IOException("test launch failure")
                assertEquals(1, Files.list(privateRoot()).use { it.count() })
                publishTestMasqueReady(marker)
                h2
            },
            allocateLoopbackPort = { 43_124 },
            nanoTime = { 0L },
            sleep = { error("Unexpected readiness delay") },
            readinessProbe = { true },
        )
        val adapter = adapter(runtime)

        val session = adapter.start(PROFILE_JSON, MasqueTransport.AUTO, ipv6Enabled = false)

        assertEquals(MasqueTransport.H2, session.transport)
        assertEquals(listOf(false, true), commands.map { "--http2" in it })
        adapter.stop()
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `explicit H3 launch failure retains the reason without trying H2`() {
        var launches = 0
        val runtime = DesktopMasqueRuntime(
            launch = { _, _, _ ->
                launches++
                throw IOException("test launch failure")
            },
            allocateLoopbackPort = { 43_124 },
            nanoTime = { 0L },
            sleep = { error("Unexpected readiness delay") },
            readinessProbe = { false },
        )
        val error = assertThrows(MasqueException::class.java) {
            adapter(runtime).start(PROFILE_JSON, MasqueTransport.H3, ipv6Enabled = false)
        }

        assertEquals(1, launches)
        assertTrue(error.message.orEmpty().contains("H3/IPv4: could not launch usque: test launch failure"))
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `AUTO transport falls back from H3 to H2 and removes failed attempt workspace`() {
        val h3Process = FakeProcess()
        val h2Process = FakeProcess(forceAfter = 1)
        val processes = listOf(h3Process, h2Process)
        val commands = mutableListOf<List<String>>()
        var launchIndex = 0
        var now = 0L
        val runtime = DesktopMasqueRuntime(
            launch = { command, _, readyMarker ->
                commands += command
                val process = processes[launchIndex]
                if (launchIndex == 1) publishTestMasqueReady(readyMarker)
                launchIndex++
                process
            },
            allocateLoopbackPort = { 43_124 + launchIndex },
            nanoTime = { now },
            sleep = { now += it * 1_000_000L },
            readinessProbe = { true },
        )
        val adapter = adapter(runtime)

        val session = adapter.start(PROFILE_JSON, MasqueTransport.AUTO, ipv6Enabled = false)

        assertEquals(MasqueTransport.H2, session.transport)
        assertFalse("--http2" in commands[0])
        assertTrue("--http2" in commands[1])
        assertTrue("--no-tunnel-ipv6" in commands[0])
        assertTrue("9.9.9.9" in commands[0])
        assertFalse(h3Process.isAlive)
        assertTrue(h2Process.isAlive)
        assertEquals(1, Files.list(privateRoot()).use { it.count() })

        adapter.stop()

        assertFalse(h2Process.isAlive)
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `AUTO permits H2 readiness after the H3 deadline and cleans up H3 first`() {
        val h3 = FakeProcess()
        val h2 = FakeProcess(forceAfter = 1)
        var now = 0L
        var h2Started = 0L
        var marker: Path? = null
        var launches = 0
        val runtime = DesktopMasqueRuntime(
            launch = { _, _, ready ->
                if (launches++ == 0) {
                    h3
                } else {
                    assertFalse(h3.isAlive)
                    h2Started = now
                    marker = ready
                    h2
                }
            },
            allocateLoopbackPort = { 43_124 },
            nanoTime = { now },
            sleep = { millis ->
                now += millis * 1_000_000L
                if (now - h2Started >= 7_000_000_000L) marker?.let { publishTestMasqueReady(it) }
            },
            readinessProbe = { true },
        )
        val adapter = adapter(runtime)
        val session = adapter.start(PROFILE_JSON, MasqueTransport.AUTO, ipv6Enabled = false)

        assertEquals(MasqueTransport.H2, session.transport)
        assertTrue(now - h2Started >= 7_000_000_000L)
        assertTrue(h2.isAlive)
        adapter.stop()
        assertFalse(h2.isAlive)
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `dual stack attempts honor IPv6 setting for every transport`() {
        val commands = mutableListOf<List<String>>()
        val runtime = runtime(FakeProcess().apply { finish() }, ready = false, onLaunch = { commands += it })
        val adapter = adapter(runtime)
        val profile = JSONObject(PROFILE_JSON)
            .put("endpoint_v6", "2001:db8::8")
            .put("endpoint_h2_v4", "192.0.2.2")
            .put("endpoint_h2_v6", "2001:db8::9")
            .toString()

        for (transport in MasqueTransport.entries) {
            for (enabled in listOf(false, true)) {
                commands.clear()
                assertThrows(MasqueException::class.java) { adapter.start(profile, transport, enabled) }
                val protocols = if (transport == MasqueTransport.AUTO) {
                    listOf(MasqueTransport.H3, MasqueTransport.H2)
                } else {
                    listOf(transport)
                }
                val expected = protocols.flatMap { protocol ->
                    val h2 = protocol == MasqueTransport.H2
                    if (enabled) listOf(h2 to false, h2 to true) else listOf(h2 to false)
                }
                assertEquals(expected, commands.map { ("--http2" in it) to ("--ipv6" in it) })
                commands.forEach { command ->
                    assertEquals(!enabled, "--no-tunnel-ipv6" in command)
                    assertEquals(if (enabled) 0 else 2, command.count { it == "--dns" })
                }
            }
        }
    }

    @Test
    fun `IPv6 endpoint fallback retries with the IPv6 endpoint flag`() {
        val ipv4Attempt = FakeProcess()
        val ipv6Attempt = FakeProcess(forceAfter = 1)
        val processes = listOf(ipv4Attempt, ipv6Attempt)
        val commands = mutableListOf<List<String>>()
        var launchIndex = 0
        var now = 0L
        val runtime = DesktopMasqueRuntime(
            launch = { command, _, readyMarker ->
                commands += command
                val process = processes[launchIndex]
                if (launchIndex == 1) publishTestMasqueReady(readyMarker)
                launchIndex++
                process
            },
            allocateLoopbackPort = { 43_124 + launchIndex },
            nanoTime = { now },
            sleep = { now += it * 1_000_000L },
            readinessProbe = { true },
        )
        val adapter = adapter(runtime)
        val profile = JSONObject(PROFILE_JSON)
            .put("endpoint_v6", "2001:db8::8")
            .toString()

        val session = adapter.start(profile, MasqueTransport.H3, ipv6Enabled = true)

        assertEquals(MasqueTransport.H3, session.transport)
        assertFalse("--ipv6" in commands[0])
        assertTrue("--ipv6" in commands[1])
        assertFalse("--http2" in commands[1])
        assertFalse(ipv4Attempt.isAlive)
        assertTrue(ipv6Attempt.isAlive)

        adapter.stop()

        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `isReady requires a successful probe while process and ready marker remain`() {
        val process = FakeProcess(forceAfter = 1)
        var probeReady = true
        val runtime = runtime(process, ready = true, probe = { probeReady })
        val adapter = adapter(runtime)
        adapter.start(PROFILE_JSON, MasqueTransport.H2, ipv6Enabled = true)

        probeReady = false

        assertFalse(adapter.isReady())
        assertTrue(process.isAlive)

        probeReady = true
        assertTrue(adapter.isReady())
        adapter.stop()
        assertFalse(process.isAlive)
    }

    @Test
    fun `process exit during a successful probe invalidates readiness`() {
        val child = FakeProcess()
        var probes = 0
        val runtime = runtime(child, ready = true, probe = {
            probes++
            if (probes == 2) child.finish()
            true
        })
        val adapter = adapter(runtime)
        try {
            adapter.start(PROFILE_JSON, MasqueTransport.H2)
            assertFalse(adapter.isReady())
            assertEquals(2, probes)
        } finally {
            adapter.stop()
        }
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `stale session close does not stop a replacement using the same port`() {
        val firstProcess = FakeProcess()
        val replacementProcess = FakeProcess(forceAfter = 1)
        val processes = listOf(firstProcess, replacementProcess)
        var launchIndex = 0
        val runtime = DesktopMasqueRuntime(
            launch = { _, _, readyMarker ->
                publishTestMasqueReady(readyMarker)
                processes[launchIndex++]
            },
            allocateLoopbackPort = { 43_124 },
            nanoTime = { 0L },
            sleep = {},
            readinessProbe = { true },
        )
        val adapter = adapter(runtime)
        val config = JSONObject()
            .put("profileJson", PROFILE_JSON)
            .put("transport", "H2")
            .put("ipv6Enabled", true)
            .toString()
        val staleSession = adapter.start(config)
        val currentSession = adapter.start(config)

        staleSession.close()

        assertTrue(replacementProcess.isAlive)
        assertTrue(adapter.isReady())
        assertEquals(1, Files.list(privateRoot()).use { it.count() })

        currentSession.close()
        assertFalse(replacementProcess.isAlive)
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `start config rejects invalid fields before launching a process`() {
        val process = FakeProcess()
        var launches = 0
        val runtime = runtime(process, ready = true, onLaunch = { launches++ })
        val adapter = adapter(runtime)
        val valid = JSONObject()
            .put("profileJson", PROFILE_JSON)
            .put("transport", "H2")
            .put("ipv6Enabled", true)
        val invalidConfigs = listOf(
            "not-json",
            valid.deepCopy().put("unknown", true).toString(),
            valid.deepCopy().apply { remove("profileJson") }.toString(),
            valid.deepCopy().apply { remove("transport") }.toString(),
            valid.deepCopy().apply { remove("ipv6Enabled") }.toString(),
            valid.deepCopy().put("profileJson", 1).toString(),
            valid.deepCopy().put("transport", 1).toString(),
            valid.deepCopy().put("ipv6Enabled", "true").toString(),
            valid.deepCopy().put("transport", "H4").toString(),
        )

        invalidConfigs.forEach { config ->
            assertThrows(IllegalArgumentException::class.java) { adapter.start(config) }
        }

        assertEquals(0, launches)
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    private fun JSONObject.deepCopy(): JSONObject = JSONObject(toString())

    private fun adapter(runtime: DesktopMasqueRuntime): DesktopMasqueAdapter {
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

    private fun privateRoot(): Path = directory.resolve("private").also { Files.createDirectories(it) }

    private fun isWindows(): Boolean = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)

    private fun runtime(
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

    private open class FakeProcess(private val forceAfter: Int = 0, private val output: String = "") : Process() {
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

    private companion object {
        const val PROFILE_JSON =
            """{"private_key":"private","endpoint_pub_key":"public","endpoint_v4":"192.0.2.1","ipv4":"172.16.0.2",""" +
                """"ipv6":"2001:db8::2","id":"account-id","access_token":"token"}"""
    }
}
