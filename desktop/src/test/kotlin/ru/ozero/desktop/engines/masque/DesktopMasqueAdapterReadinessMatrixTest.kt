package ru.ozero.desktop.engines.masque

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopMasqueAdapterReadinessMatrixTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `transport fallback never dials IPv6 when IPv6 is disabled`() {
        val commands = mutableListOf<List<String>>()
        val runtime = DesktopMasqueRuntime(
            launch = { command, _, _ ->
                commands += command
                FakeProcess().also { it.finish() }
            },
            allocateLoopbackPort = { 43_124 },
            nanoTime = { 0L },
            sleep = {},
            readinessProbe = { error("Exited runtime cannot be probed") },
        )
        val profileWithEndpoints = JSONObject(profile())
            .put("endpoint_v6", "2001:db8::1")
            .put("endpoint_h2_v6", "2001:db8::2")
            .toString()
        assertThrows(MasqueException::class.java) {
            adapter(runtime).start(profileWithEndpoints, MasqueTransport.AUTO, false)
        }
        assertEquals(2, commands.size)
        commands.forEach { command ->
            assertTrue("--no-tunnel-ipv6" in command)
            assertFalse("--ipv6" in command)
            assertTrue("9.9.9.9" in command && "149.112.112.112" in command)
        }
        assertFalse("--http2" in commands[0])
        assertTrue("--http2" in commands[1])
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `dual stack tries each transport IPv4 before its own IPv6 endpoint`() {
        val commands = mutableListOf<List<String>>()
        val runtime = DesktopMasqueRuntime(
            launch = { command, _, _ ->
                commands += command
                FakeProcess().also { it.finish() }
            },
            allocateLoopbackPort = { 43_124 },
            nanoTime = { 0L },
            sleep = {},
            readinessProbe = { error("Exited runtime cannot be probed") },
        )
        val profileWithEndpoints = JSONObject(profile())
            .put("endpoint_v6", "2001:db8::1")
            .put("endpoint_h2_v6", "2001:db8::2")
            .toString()
        assertThrows(MasqueException::class.java) {
            adapter(runtime).start(profileWithEndpoints, MasqueTransport.AUTO, true)
        }
        assertEquals(listOf(false, true, false, true), commands.map { "--ipv6" in it })
        assertEquals(listOf(false, false, true, true), commands.map { "--http2" in it })
        assertTrue(commands.none { "--no-tunnel-ipv6" in it })
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `ready probe is not consulted until the runtime marker exists`() {
        val process = FakeProcess()
        var probes = 0
        val runtime = runtime(process, writeMarker = false, probe = {
            probes++
            true
        })

        assertThrows(MasqueException::class.java) { adapter(runtime).start(profile(), MasqueTransport.H2, true) }

        assertEquals(0, probes)
        assertFalse(process.isAlive)
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `runtime marker without a successful socks probe is insufficient for readiness`() {
        val process = FakeProcess()
        var probes = 0
        val runtime = runtime(process, writeMarker = true, probe = {
            probes++
            false
        })

        assertThrows(MasqueException::class.java) { adapter(runtime).start(profile(), MasqueTransport.H2, true) }

        assertTrue(probes > 0)
        assertFalse(process.isAlive)
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `process exit during successful probe rejects readiness and removes workspace`() {
        val process = FakeProcess()
        var probes = 0
        val runtime = runtime(process, writeMarker = true, probe = {
            probes++
            process.finish()
            true
        })

        assertThrows(MasqueException::class.java) { adapter(runtime).start(profile(), MasqueTransport.H2, true) }

        assertEquals(1, probes)
        assertFalse(process.isAlive)
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `readiness becomes false when ready marker is removed without probing again`() {
        val process = FakeProcess()
        var probes = 0
        val desktopAdapter = adapter(
            runtime(process, writeMarker = true, probe = {
                probes++
                true
            })
        )
        desktopAdapter.start(profile(), MasqueTransport.H2, true)
        val probesAtStartup = probes
        val readyMarker = Files.list(privateRoot()).use { paths ->
            paths.filter { Files.isDirectory(it) }.findFirst().orElseThrow().resolve("ready")
        }

        assertTrue(Files.exists(readyMarker))
        assertTrue(desktopAdapter.isReady())
        assertEquals(probesAtStartup + 1, probes)
        Files.delete(readyMarker)

        assertFalse(desktopAdapter.isReady())
        assertEquals(probesAtStartup + 1, probes)
        desktopAdapter.stop()
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `a revision changed during a successful probe invalidates readiness`() {
        val process = FakeProcess()
        var replaceRevision = false
        val probe = {
            if (replaceRevision) {
                val revision = Files.list(privateRoot()).use { paths ->
                    paths.findFirst().orElseThrow().resolve("ready.revision")
                }
                Files.writeString(revision, "b".repeat(32))
            }
            true
        }
        val desktopAdapter = adapter(runtime(process, writeMarker = true, probe = probe))
        desktopAdapter.start(profile(), MasqueTransport.H2, true)
        replaceRevision = true
        assertFalse(desktopAdapter.isReady())
        replaceRevision = false
        assertTrue(desktopAdapter.isReady())
        desktopAdapter.stop()
    }

    @Test
    fun `missing production hook fails before creating a workspace`() {
        val binary = Files.createFile(directory.resolve("usque"))
        binary.toFile().setExecutable(true)
        val desktopAdapter = DesktopMasqueAdapter(binary, privateRoot().resolve("runtime"))
        val failure = assertThrows(MasqueException::class.java) {
            desktopAdapter.start(profile(), MasqueTransport.H2, false)
        }
        assertEquals("MASQUE readiness hook is missing or not executable", failure.message)
        assertFalse(Files.exists(privateRoot().resolve("runtime")))
    }

    private fun adapter(runtime: DesktopMasqueRuntime): DesktopMasqueAdapter {
        val binary = Files.createFile(directory.resolve("usque"))
        binary.toFile().setExecutable(true)
        return DesktopMasqueAdapter(binary, privateRoot(), runtime)
    }

    private fun privateRoot(): Path = directory.resolve("private").also { Files.createDirectories(it) }

    private fun profile(): String =
        """
            {"private_key":"p","endpoint_pub_key":"q","endpoint_v4":"192.0.2.1","ipv4":"192.0.2.2",
             "ipv6":"2001:db8::1","id":"account","access_token":"token"}
        """.trimIndent()

    private fun runtime(
        process: FakeProcess,
        writeMarker: Boolean,
        probe: () -> Boolean,
    ): DesktopMasqueRuntime {
        var now = 0L
        return DesktopMasqueRuntime(
            launch = { _, _, marker ->
                if (writeMarker) publishTestMasqueReady(marker)
                process
            },
            allocateLoopbackPort = { 43_124 },
            nanoTime = { now },
            sleep = { millis -> now += TimeUnit.MILLISECONDS.toNanos(millis) },
            readinessProbe = { probe() },
        )
    }

    private class FakeProcess : Process() {
        private val exit = CompletableFuture<Process>()
        private var alive = true

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int = exitValue()
        override fun exitValue(): Int = if (alive) throw IllegalThreadStateException() else 0
        override fun destroy() = finish()
        override fun isAlive(): Boolean = alive
        override fun destroyForcibly(): Process = this.also { finish() }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = !alive
        override fun onExit(): CompletableFuture<Process> = exit

        fun finish() {
            alive = false
            exit.complete(this)
        }
    }
}
