package ru.ozero.desktop.vpn.linux

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

class LinuxHelperSessionBrokerLaunchBoundaryTest {
    @Test
    fun `no lease failure preserves original exception and cause`() {
        val original = LinuxHelperBrokerException("authorization failed")
        val wrapped = original.withNoLease("authorization")
        assertTrue(wrapped.helperDidNotRun)
        assertTrue(wrapped.discardBroker)
        assertSame(original, wrapped.cause)
        assertEquals("authorization failed; no lease was created", wrapped.message)
        assertSame(wrapped, wrapped.withNoLease("authorization"))
    }

    @Test
    fun `engine messages and broker errors share one lazy private log store`(@TempDir directory: Path) {
        val path = directory.resolve("logs/desktop.log")
        var stores = 0
        val logs = LinuxHelperBrokerLog {
            stores++
            DesktopLogStore(path)
        }
        assertEquals(0, stores)
        logs.engine(DesktopLogStore.Level.WARN, "Engine", "worker restarted")
        logs.failure("shutdown incomplete", IOException("fixture"))
        logs.engine(DesktopLogStore.Level.WARN, "Engine", "worker stopped")
        assertEquals(1, stores)
        val lines = DesktopLogStore(path).readRecent()
        assertTrue(lines.any { "worker restarted" in it })
        assertTrue(lines.any { "shutdown incomplete" in it })
        assertTrue(lines.any { "worker stopped" in it })
    }

    @Test
    fun `cancellation inside launch destroys the arriving helper without writing a request`() {
        val process = FakeBrokerProcess(stayAliveOnClose = true)
        lateinit var client: LinuxHelperSessionBrokerClient
        client = LinuxHelperSessionBrokerClient(
            launchBroker = {
                check(client.cancelPendingStarts(setOf("hev")))
                process
            },
            expectedUid = { 1000L },
            shutdownTimeoutMillis = 2_000,
        )
        try {
            val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                client.start(uuid(), JSONObject().put("mode", "hev"))
            }
            assertTrue(failure.helperDidNotRun)
            assertTrue(failure.discardBroker)
            assertTrue(failure.cause is java.util.concurrent.CancellationException)
            assertFalse(process.isAlive)
            assertEquals(1, process.destroyCalls.get())
            assertEquals(0, process.requestCount.get())
        } finally {
            process.destroy()
            client.close()
        }
    }

    @Test
    fun `cancelling one pending mode leaves a shared launch available to the other mode`() {
        val process = FakeBrokerProcess()
        lateinit var client: LinuxHelperSessionBrokerClient
        val warpId = uuid()
        val hevId = uuid()
        client = LinuxHelperSessionBrokerClient(
            launchBroker = {
                check(client.cancelPendingStartsAsync(setOf("hev")))
                check(!client.cancelPendingStarts(setOf("hev")))
                process
            },
            expectedUid = { 1000L },
            authorizationTimeoutMillis = 2_000,
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
        )
        val payload = object : JSONObject() {
            override fun toString(): String {
                client.start(warpId, JSONObject().put("mode", "warp")).stop()
                return super.toString()
            }
        }.put("mode", "hev")
        try {
            val failure = assertThrows(LinuxHelperBrokerException::class.java) { client.start(hevId, payload) }
            assertTrue(failure.helperDidNotRun)
            assertFalse(failure.discardBroker)
            assertTrue(process.isAlive)
            val frames = process.requestBytes.toString(Charsets.UTF_8).lineSequence()
                .filter(String::isNotBlank).map(::JSONObject).toList()
            assertEquals(listOf("start", "stop"), frames.map { it.getString("operation") })
            assertTrue(frames.all { it.getString("leaseId") == warpId })
        } finally {
            client.close()
        }
    }

    @Test
    fun `cleanup callback failure is suppressed without losing the lease retry path`() {
        val process = FakeBrokerProcess(startError = "rejected", stopFailureCount = 1)
        val id = uuid()
        val callbackFailure = IOException("storage unavailable")
        val stopped = mutableListOf<String>()
        LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            onLeaseStopped = {
                stopped += it
                throw IOException("notification unavailable")
            },
        ).use { client ->
            val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                client.start(id, JSONObject().put("mode", "hev")) {
                    assertEquals(id, it)
                    throw callbackFailure
                }
            }
            assertEquals(2, failure.suppressed.size)
            assertTrue(failure.suppressed.first() is LinuxHelperBrokerException)
            assertSame(callbackFailure, failure.suppressed.last())
            client.stop(id)
            client.stop(id)
            assertEquals(listOf(id), stopped)
            assertEquals(3, process.requestCount.get())
        }
    }

    @Test
    fun `stop callback reentry does not issue a second stop`() {
        val process = FakeBrokerProcess()
        LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
        ).use { client ->
            val lease = client.start(uuid(), JSONObject().put("mode", "hev"))
            val reentered = lease.exitSignal.thenRun { lease.stop() }
            lease.stop()
            reentered.get(2, TimeUnit.SECONDS)
            assertEquals(2, process.requestCount.get())
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `factory accepts only trusted executables and launches the fixed session command`() {
        val executable = Path.of("/usr/bin/true").toRealPath()
        val commands = mutableListOf<List<String>>()
        val uid = currentLinuxUid()
        fun identity(event: String) = JSONObject().put("event", event).put("version", 1).put("uid", uid)
        LinuxHelperSessionBroker.createClient(
            pkexecPath = executable,
            helperPath = executable,
            processLauncher = {
                commands += it
                FakeBrokerProcess(authorizationEvent = identity("authorized"), readyEventOverride = identity("ready"))
            },
            diagnosticLogger = { _, _ -> },
        ).use { client ->
            val permissions = Files.getPosixFilePermissions(executable, LinkOption.NOFOLLOW_LINKS)
            val trusted = Files.isRegularFile(executable, LinkOption.NOFOLLOW_LINKS) &&
                !Files.isSymbolicLink(executable) &&
                (Files.getAttribute(executable, "unix:uid", LinkOption.NOFOLLOW_LINKS) as Number).toInt() == 0 &&
                PosixFilePermission.GROUP_WRITE !in permissions &&
                PosixFilePermission.OTHERS_WRITE !in permissions &&
                Files.isExecutable(executable)
            if (!trusted) {
                val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                    client.start(uuid(), JSONObject().put("mode", "hev"))
                }
                assertTrue(failure.helperDidNotRun)
                assertTrue(failure.cause is IllegalArgumentException)
                assertTrue(commands.isEmpty())
            } else {
                client.start(uuid(), JSONObject().put("mode", "hev")).stop()
                assertEquals(listOf(listOf(executable.toString(), executable.toString(), "session")), commands)
            }
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `trusted executable rejects links missing paths and unsafe permissions`(@TempDir directory: Path) {
        val executable = Files.createFile(directory.resolve("helper"))
        val link = Files.createSymbolicLink(directory.resolve("link"), executable)
        val missing = directory.resolve("missing")
        val dangling = Files.createSymbolicLink(directory.resolve("dangling"), missing)
        for (path in listOf(directory, missing, link, dangling)) {
            assertThrows(IllegalArgumentException::class.java) {
                requireTrustedExecutable(path)
            }
        }

        for (mode in listOf("rwxrwxr-x", "rwxr-xrwx", "rw-r--r--")) {
            Files.setPosixFilePermissions(executable, PosixFilePermissions.fromString(mode))
            assertThrows(IllegalArgumentException::class.java) {
                requireTrustedExecutable(executable)
            }
        }

        Files.setPosixFilePermissions(executable, PosixFilePermissions.fromString("rwxr-xr-x"))
        val owner = Files.getAttribute(executable, "unix:uid", LinkOption.NOFOLLOW_LINKS) as Number
        if (owner.toInt() == 0 && Files.isExecutable(executable)) {
            requireTrustedExecutable(executable)
        } else {
            assertThrows(IllegalArgumentException::class.java) {
                requireTrustedExecutable(executable)
            }
        }
    }

    private fun uuid(): String = UUID.randomUUID().toString()
}
