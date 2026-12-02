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
import org.junit.jupiter.api.io.TempDir

class DesktopMasqueAdapterLifecycleTest {
    @TempDir
    lateinit var directory: Path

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
    fun `launch failure removes private workspace and config`() {
        val process = FakeProcess()
        val runtime = runtime(process, ready = false, launchFailure = true)
        val adapter = adapter(runtime)

        assertThrows(MasqueException::class.java) { adapter.start(PROFILE_JSON, MasqueTransport.H2, true) }

        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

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
            if (ready) Files.writeString(readyFile, "ready")
            process
        },
        allocateLoopbackPort = { 43124 },
        nanoTime = nanoTime,
        sleep = sleep,
        readinessProbe = { probe() },
    )

    private class FakeProcess(private val forceAfter: Int = 0) : Process() {
        private val exit = CompletableFuture<Process>()
        private var alive = true
        var forcibleStops = 0
            private set

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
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
