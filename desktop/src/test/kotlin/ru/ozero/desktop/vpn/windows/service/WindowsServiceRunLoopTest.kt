package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Pointer
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan

@Timeout(30)
class WindowsServiceRunLoopTest {
    @TempDir
    lateinit var root: Path
    private val events = mutableListOf<String>()
    private val states = mutableListOf<List<Int>>()
    private val statusHandle = Pointer(77)
    private val api = WindowsNetworkServiceHost.WinApi(
        nativeCalls = object : WindowsNetworkServiceNativeCalls {
            override fun advapiInt(name: String, arguments: Array<out Any?>): Int {
                assertEquals("SetServiceStatus", name)
                assertEquals(statusHandle, arguments.first())
                val record = arguments[1] as Pointer
                check(states.size < 10) { "Too many service status transitions" }
                states += listOf(record.getInt(4), record.getInt(8), record.getInt(24))
                return 1
            }

            override fun kernelInt(name: String, arguments: Array<out Any?>): Int = error(name)
            override fun kernelPointer(name: String, arguments: Array<out Any?>): Pointer = error(name)
            override fun advapiPointer(name: String, arguments: Array<out Any?>): Pointer = error(name)
            override fun wtsInt(name: String, arguments: Array<out Any?>): Int = error(name)
            override fun lastError(): Int = error("Unexpected native error lookup")
        },
    ).apply { statusHandle = this@WindowsServiceRunLoopTest.statusHandle }

    private val running = listOf(4, 5, 0)
    private val pending = listOf(3, 0, 30_000)
    private val stopped = listOf(1, 0, 0)
    private val owner = WindowsPipeCaller("S-1-5-21-1-2-3-1001", 7, 42, true)
    private val plan = RoutePlan(
        interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
        fwmark = null,
        tunnelRoutes = listOf("0.0.0.0/0"),
        bypassRoutes = listOf("192.0.2.10/32"),
    )
    private var cleanupFailures = 0
    private var retries = 0
    private var clientCalls = 0
    private val journal by lazy { WindowsNetworkServiceJournal(root) }
    private val leases by lazy {
        WindowsNetworkLeaseService(
            object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable {
                    events += "activate"
                    return AutoCloseable {
                        events += "cleanup"
                        if (cleanupFailures > 0) {
                            cleanupFailures--
                            throw IOException("busy")
                        }
                    }
                }
            },
            journal,
        )
    }

    private fun run(
        recovery: (String) -> Unit = {},
        retry: () -> Unit = {},
        client: () -> Unit,
    ) {
        api.runServiceLoop(
            leases,
            journal,
            recoverHev = { recovery("HEV") },
            recoverWarp = { recovery("WARP") },
            recoverNetwork = { recovery("NETWORK") },
            acceptClient = {
                check(++clientCalls <= 5) { "Too many client calls" }
                client()
            },
            retryDelay = {
                check(++retries <= 5)
                events += "retry"
                retry()
            },
        )
    }

    private fun stage() = Files.readString(root.resolve("startup-stage.txt")).trim().substringAfterLast(' ')

    @Test
    fun eachFailedStartupStageIsRetriedBeforeReportingServiceRunning() {
        val failed = mutableSetOf<String>()
        run(
            recovery = { name ->
                events += name
                assertTrue(states.isEmpty())
                assertEquals("${name}_RECOVERY_BEGIN", stage())
                if (failed.add(name)) throw IOException(name)
            },
        ) {
            events += "client"
            api.requestStop()
        }
        assertEquals(
            listOf(
                "HEV", "retry", "HEV", "WARP", "retry", "HEV", "WARP", "NETWORK", "retry",
                "HEV", "WARP", "NETWORK", "client"
            ),
            events,
        )
        assertEquals("NETWORK_RECOVERY_COMPLETE", stage())
        assertEquals(listOf(running, pending, stopped), states)
        assertTrue(Files.readString(root.resolve("service-diagnostics.log")).contains("RECOVERY"))
    }

    @Test
    fun rejectedConnectionAndCleanupFailureDelayTheReplacementUntilTheOldLeaseIsCleared() {
        cleanupFailures = 1
        val record = root.resolve("network-lease.bin")
        var clients = 0
        run(retry = { assertTrue(Files.exists(record)) }) {
            events += "client"
            if (++clients == 1) {
                leases.start(owner, UUID.randomUUID(), plan)
                throw IOException("request failed")
            }
            api.requestStop()
            assertFalse(Files.exists(record))
        }
        assertEquals(listOf("client", "activate", "retry", "cleanup", "retry", "cleanup", "client"), events)
        assertEquals(listOf(running, pending, stopped), states)
        assertTrue(Files.readString(root.resolve("service-diagnostics.log")).contains("PIPE"))
    }

    @Test
    fun failedShutdownKeepsJournalAndRetriesCleanupBeforeServingAgain() {
        cleanupFailures = 1
        val record = root.resolve("network-lease.bin")
        var clients = 0
        run(retry = { assertTrue(Files.exists(record)) }) {
            events += "client"
            if (++clients == 1) leases.start(owner, UUID.randomUUID(), plan)
            api.requestStop()
        }
        assertEquals(listOf("client", "activate", "cleanup", "retry", "cleanup", "client"), events)
        assertEquals(listOf(running, pending, running, pending, stopped), states)
        assertFalse(Files.exists(record))
        assertTrue(Files.readString(root.resolve("service-diagnostics.log")).contains("SHUTDOWN"))
    }

    @Test
    fun stopRequestedDuringRecoverySkipsClientWorkEvenWhenDiagnosticWritesFail() {
        Files.createDirectory(root.resolve("startup-stage.txt"))
        Files.createDirectory(root.resolve("service-diagnostics.log"))
        run(
            recovery = { name ->
                events += name
                if (name == "HEV" && retries == 0) throw IOException("retry startup")
                if (name == "NETWORK") api.requestStop()
            },
        ) { events += "unexpected client" }
        assertEquals(listOf("HEV", "retry", "HEV", "WARP", "NETWORK"), events)
        assertEquals(listOf(running, pending, stopped), states)
    }
}
