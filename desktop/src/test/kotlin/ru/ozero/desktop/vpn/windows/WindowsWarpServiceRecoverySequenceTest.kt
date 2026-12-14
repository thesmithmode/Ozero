package ru.ozero.desktop.vpn.windows

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkServiceJournal
import ru.ozero.desktop.vpn.windows.service.WindowsWarpTunnelBackend

class WindowsWarpServiceRecoverySequenceTest {
    @TempDir
    lateinit var root: Path
    private val tunnel = "ozero123456789"
    private val directory get() = root.resolve(tunnel)
    private val executable get() = directory.resolve("amneziawg.exe")
    private val names = WindowsAmneziaWarpServiceIdentity.names(tunnel)
    private val registered = mutableMapOf<String, String>()
    private val events = mutableListOf<String>()
    private var stopped = false
    private var timedOut: String? = null
    private var failCapture: String? = null
    private var uninstall: () -> Unit = { registered.clear() }
    private var deletionFailure: IOException? = null

    private fun install() {
        Files.createDirectory(directory)
        Files.createFile(executable)
        names.forEach { registered[it] = "\"$executable\" /service" }
    }

    private fun recover() {
        val operations = WindowsWarpRecoveryOperations(
            query = registered::get,
            prepareDirectory = { path ->
                assertEquals(directory, path)
                events += "prepare"
            },
            capture = { name, path ->
                assertEquals(executable, path)
                events += "capture:$name"
                if (name == failCapture) throw IOException("capture")
                if (stopped) {
                    null
                } else {
                    object : WindowsAmneziaWarpCapturedProcessHandle {
                        override fun awaitExit(timeoutMillis: Int): Boolean {
                            assertTrue(timeoutMillis in 0..5000)
                            events += "wait:$name"
                            return name != timedOut
                        }

                        override fun close() {
                            events += "close:$name"
                        }
                    }
                }
            },
            uninstall = { path, name ->
                assertEquals(executable, path)
                assertEquals(tunnel, name)
                events += "uninstall"
                uninstall()
            },
            deleteRuntime = { path ->
                assertEquals(directory, path)
                assertTrue(registered.isEmpty())
                events += "delete"
                deletionFailure?.let { throw it }
                Files.deleteIfExists(executable)
                Files.delete(path)
            },
        )
        WindowsAmneziaWarpSessionProvider().recoverRuntime(tunnel, root, operations)
    }

    @ParameterizedTest(name = "registered={0}, process={1}, failure={2}")
    @MethodSource("recoveryCases")
    fun `alias recovery releases all captured handles even if close fails and retries only outstanding work`(
        registeredCount: Int,
        running: Boolean,
        failure: String,
    ) {
        install()
        if (registeredCount == 1) registered.remove(names.first())
        val original = registered.keys.toList()
        val problem = IOException("dependency")
        val captured = mutableListOf<String>()
        val closed = mutableListOf<String>()
        var failOnce = true
        fun checkpoint(stage: String) {
            events += stage
            if (failOnce && failure == stage) {
                failOnce = false
                throw problem
            }
        }
        val operations = WindowsWarpRecoveryOperations(
            query = registered::get,
            prepareDirectory = { checkpoint("prepare") },
            capture = { name, _ ->
                if (!running) {
                    null
                } else {
                    object : WindowsAmneziaWarpCapturedProcessHandle {
                        init {
                            captured += name
                        }

                        override fun awaitExit(timeoutMillis: Int): Boolean {
                            checkpoint("wait")
                            return true
                        }

                        override fun close() {
                            closed += name
                            throw IOException("handle cleanup")
                        }
                    }
                }
            },
            uninstall = { _, _ ->
                checkpoint("uninstall")
                registered.clear()
            },
            deleteRuntime = {
                assertTrue(registered.isEmpty())
                checkpoint("delete")
            },
        )
        val provider = WindowsAmneziaWarpSessionProvider()

        val error = assertThrows(IOException::class.java) { provider.recoverRuntime(tunnel, root, operations) }

        assertSame(problem, error.cause)
        assertTrue(error.message.orEmpty().contains("registeredServices=$registeredCount"))
        val status = when {
            failure == "wait" -> "timeout"
            failure == "delete" && running -> "confirmed"
            else -> "not-observed"
        }
        assertTrue(error.message.orEmpty().contains("processExit=$status"))
        assertEquals(if (failure == "prepare" || !running) emptyList() else original, captured)
        assertEquals(captured, closed)
        assertEquals(failure, events.last())
        val beforeRetry = events.size

        provider.recoverRuntime(tunnel, root, operations)

        assertEquals(captured, closed)
        assertEquals("delete", events.last())
        if (failure == "delete" || failure == "wait") assertEquals(listOf("delete"), events.drop(beforeRetry))
        assertEquals(if (failure == "uninstall") 2 else 1, events.count { it == "uninstall" })
    }

    companion object {
        @JvmStatic
        fun recoveryCases() = listOf(1, 2).flatMap { count ->
            listOf(false, true).flatMap { running ->
                listOf("prepare", "uninstall", "wait", "delete").filter { running || it != "wait" }
                    .map { Arguments.of(count, running, it) }
            }
        }
    }

    @Test
    fun bothRegisteredServicesExitBeforeDeletionAndRepeatedRecoveryIsIdle() {
        install()
        recover()
        recover()
        assertFalse(Files.exists(directory))
        assertEquals(
            listOf("prepare") + names.map { "capture:$it" } + "uninstall" +
                names.map { "wait:$it" } + "delete" + names.map { "close:$it" },
            events,
        )
    }

    @Test
    fun servicesAlreadyStoppedDoNotNeedProcessHandles() {
        install()
        stopped = true
        recover()
        assertEquals(listOf("prepare") + names.map { "capture:$it" } + listOf("uninstall", "delete"), events)
    }

    @Test
    fun partialCaptureFailureClosesOnlyTheFirstHandleAndRetainsTheRuntimeForRetry() {
        install()
        failCapture = names.last()
        val failure = assertThrows(IOException::class.java) { recover() }
        assertEquals("capture", failure.cause?.message)
        assertEquals(listOf("prepare") + names.map { "capture:$it" } + "close:${names.first()}", events)
        assertTrue(Files.isRegularFile(executable))
        failCapture = null
        recover()
        assertFalse(Files.exists(directory))
    }

    @Test
    fun commandFailureKeepsOriginalCauseAndReleasesAllHandles() {
        install()
        val failure = IOException("command")
        uninstall = { throw failure }
        val report = assertThrows(IOException::class.java) { recover() }
        assertSame(failure, report.cause)
        assertTrue(report.message.orEmpty().contains("processExit=not-observed"))
        assertEquals(names.map { "close:$it" }, events.takeLast(2))
        assertTrue(Files.isRegularFile(executable))
    }

    @Test
    fun timeoutSkipsLaterWaitsAndLeavesOnlyDirectoryCleanupAfterUnregistration() {
        install()
        timedOut = names.first()
        val failure = assertThrows(IOException::class.java) { recover() }
        assertTrue(failure.message.orEmpty().contains("processExit=timeout"))
        assertFalse("wait:${names.last()}" in events)
        assertEquals(names.map { "close:$it" }, events.takeLast(2))
        assertTrue(Files.exists(executable))
        events.clear()
        recover()
        assertEquals(listOf("delete"), events)
    }

    @Test
    fun remainingRegistrationDefersDeletionEvenAfterConfirmedProcessExit() {
        install()
        uninstall = { registered.remove(names.first()) }
        val report = assertThrows(IOException::class.java) { recover() }
        assertTrue(report.message.orEmpty().contains("processExit=confirmed"))
        assertTrue(Files.isRegularFile(executable))
        assertEquals(names.map { "close:$it" }, events.takeLast(2))
        uninstall = { registered.clear() }
        events.clear()
        recover()
        assertFalse("capture:${names.first()}" in events)
        assertFalse(Files.exists(directory))
    }

    @Test
    fun interruptedDirectoryCleanupReportsBoundedDiagnosticAndRetriesWithoutUninstallingAgain() {
        install()
        val detail = WindowsWarpRuntimeDeletionFailure(WindowsWarpRuntimeFileRole.SUPPORT_DLL, true, 32)
        deletionFailure = IOException(executable.toString(), detail)
        val report = assertThrows(IOException::class.java) { recover() }
        assertSame(deletionFailure, report.cause)
        assertEquals(
            "AmneziaWG cleanup failed registeredServices=2 processExit=confirmed" +
                " cleanupRole=SUPPORT_DLL cleanupReadonly=true cleanupWin32Error=32",
            report.message,
        )
        assertTrue(Files.isRegularFile(executable))
        deletionFailure = null
        recover()
        assertEquals(1, events.count { it == "uninstall" })
        assertEquals(2, events.count { it == "delete" })
    }

    @Test
    fun missingRuntimeOrUnrelatedRegistrationNeverReachesUninstall() {
        registered[names.first()] = "\"$executable\""
        assertThrows(IOException::class.java) { recover() }
        install()
        registered[names.last()] = root.resolve("other.exe").toString()
        assertThrows(IOException::class.java) { recover() }
        assertTrue(events.isEmpty())
        registered.remove(names.last())
        Files.delete(executable)
        assertThrows(IOException::class.java) { recover() }
        assertEquals(listOf("prepare"), events)
        assertTrue(Files.isDirectory(directory))
    }

    @Test
    fun unexpectedFileAtRuntimeDirectoryIsPreservedWithOrWithoutARegistration() {
        Files.writeString(directory, "unrelated")
        registered[names.first()] = "\"$executable\""
        repeat(2) {
            val failure = assertThrows(IOException::class.java) { recover() }
            assertEquals("The Windows WARP runtime directory is unsafe.", failure.cause?.message)
            assertEquals("unrelated", Files.readString(directory))
            assertTrue(events.isEmpty())
            registered.clear()
        }
    }

    @Test
    fun journalSurvivesTwoDifferentCleanupFailuresUntilRuntimeRemovalCompletes() {
        install()
        val journalRoot = Files.createDirectory(root.resolve("journal"))
        val file = journalRoot.resolve("warp-lease.bin")
        val lease = UUID.randomUUID()
        val journal = WindowsNetworkServiceJournal(journalRoot)
        journal.persistWarpPending(lease, "S-1-5-21-1-2-3-1001", tunnel)
        journal.markWarpActive(lease)
        val original = Files.readAllBytes(file)
        val backend = object : WindowsWarpTunnelBackend {
            override fun validateAndBuildPlan(
                configIni: String,
                tunnelName: String,
                bypassLan: Boolean,
                egressOnly: Boolean,
            ): RoutePlan = error("Unexpected validation")

            override fun install(configIni: String, tunnelName: String): AutoCloseable = error("Unexpected install")

            override fun recover(tunnelName: String) {
                assertEquals(tunnel, tunnelName)
                this@WindowsWarpServiceRecoverySequenceTest.recover()
            }
        }
        fun restart() = WindowsNetworkServiceJournal(journalRoot).recoverWarpTunnel(backend)

        timedOut = names.last()
        assertThrows(IOException::class.java) { restart() }
        assertArrayEquals(original, Files.readAllBytes(file))
        deletionFailure = IOException("busy")
        assertThrows(IOException::class.java) { restart() }
        assertArrayEquals(original, Files.readAllBytes(file))
        deletionFailure = null
        restart()
        restart()
        assertFalse(Files.exists(file))
        assertFalse(Files.exists(directory))
        assertEquals(1, events.count { it == "uninstall" })
        assertEquals(2, events.count { it == "delete" })
    }
}
