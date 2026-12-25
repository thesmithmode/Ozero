package ru.ozero.desktop.engines.masque

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopMasqueAdapterRegistrationTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `registration keeps only the last diagnostic on timeout and abnormal exit`() {
        for (timeout in listOf(false, true)) {
            val child = FakeProcess(exitCode = 4, output = "earlier\nregistration refused\n")
            if (!timeout) child.finish()
            val adapter = adapter { _, _, _ -> child }
            val failure = assertThrows(MasqueException::class.java) { adapter.register(true) }
            val reason = if (timeout) "timed out (registration refused)" else "failed (exit 4: registration refused)"
            assertEquals("MASQUE registration $reason", failure.message)
            assertFalse(child.isAlive)
            assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
        }
    }

    @Test
    fun `registration requires terms consent before creating workspace or launching`() {
        var launches = 0
        val adapter = adapter { _, _, _ ->
            launches++
            FakeProcess().apply { finish() }
        }

        assertThrows(IllegalArgumentException::class.java) { adapter.register(acceptedTerms = false) }

        assertEquals(0, launches)
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `registration returns private profile and removes its workspace`() {
        lateinit var workspace: Path
        lateinit var command: List<String>
        val process = FakeProcess().apply { finish() }
        val adapter = adapter { launchedCommand, launchedWorkspace, _ ->
            command = launchedCommand
            workspace = launchedWorkspace
            Files.writeString(workspace.resolve("config.json"), PROFILE_JSON)
            process
        }

        val profile = adapter.register(acceptedTerms = true)

        assertEquals(PROFILE_JSON, profile.exportJson())
        assertTrue(command.contains("register"))
        assertTrue(command.contains("--accept-tos"))
        assertFalse(Files.exists(workspace))
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `failed and timed out registrations stop child and remove private workspace`() {
        var failedWorkspace: Path? = null
        val failedProcess = FakeProcess(exitCode = 7).apply { finish() }
        val failedAdapter = adapter { _, workspace, _ ->
            failedWorkspace = workspace
            Files.writeString(workspace.resolve("config.json"), PROFILE_JSON)
            failedProcess
        }

        val failed = assertThrows(MasqueException::class.java) { failedAdapter.register(acceptedTerms = true) }

        assertTrue(failed.message.orEmpty().contains("exit 7"))
        assertFalse(Files.exists(requireNotNull(failedWorkspace)))

        var timedOutWorkspace: Path? = null
        val timedOutProcess = FakeProcess(forceAfter = 1)
        val timedOutAdapter = adapter { _, workspace, _ ->
            timedOutWorkspace = workspace
            timedOutProcess
        }

        val timeout = assertThrows(MasqueException::class.java) { timedOutAdapter.register(acceptedTerms = true) }

        assertTrue(timeout.message.orEmpty().contains("timed out"))
        assertFalse(timedOutProcess.isAlive)
        assertEquals(1, timedOutProcess.forcibleStops)
        assertFalse(Files.exists(requireNotNull(timedOutWorkspace)))
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `registration timeout retains stubborn exact child and original failure until close retry`() {
        var workspace: Path? = null
        val process = FakeProcess(forceAfter = 100)
        val adapter = adapter { _, launched, _ ->
            workspace = launched
            Files.writeString(launched.resolve("config.json"), PROFILE_JSON)
            process
        }
        val failure = assertThrows(MasqueException::class.java) { adapter.register(acceptedTerms = true) }
        assertTrue(failure.message.orEmpty().contains("timed out"))
        assertTrue(failure.suppressed.any { it.message.orEmpty().contains("did not stop") })
        assertTrue(adapter.hasPendingRegistrationCleanup)
        assertTrue(process.isAlive)
        assertTrue(Files.exists(requireNotNull(workspace)))
        process.finish()
        adapter.close()
        assertFalse(adapter.hasPendingRegistrationCleanup)
        assertFalse(Files.exists(requireNotNull(workspace)))
    }

    private fun adapter(launch: (List<String>, Path, Path) -> Process): DesktopMasqueAdapter {
        val binary = Files.createTempFile(directory, "usque-", ".bin")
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
        return DesktopMasqueAdapter(
            binary,
            privateRoot(),
            DesktopMasqueRuntime(
                launch = launch,
                allocateLoopbackPort = { 43124 },
                nanoTime = { 0L },
                sleep = {},
                readinessProbe = { false },
            ),
        )
    }

    private fun privateRoot(): Path = directory.resolve("private").also { Files.createDirectories(it) }

    private class FakeProcess(
        private val forceAfter: Int = 0,
        private val exitCode: Int = 0,
        private val output: String = "",
    ) : Process() {
        private val exit = CompletableFuture<Process>()
        private var alive = true
        var forcibleStops = 0
            private set

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = output.byteInputStream()
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int = exitValue()
        override fun exitValue(): Int = if (alive) throw IllegalThreadStateException() else exitCode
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
