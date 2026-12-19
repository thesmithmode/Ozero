package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.WarpTelegramRoute
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

class WindowsPolicyJournalRecoveryTest {
    @TempDir
    lateinit var root: Path
    private val caller = WindowsPipeCaller("S-1-5-21-1", 7, 42, true)
    private val lease = UUID(1, 2)
    private val attachment = UUID(3, 4)
    private val events = mutableListOf<String>()
    private val records by lazy { WindowsNetworkServiceJournal(root) }
    private var onActivate: () -> Unit = {}
    private var onClose: () -> Unit = {}
    private var onClear: () -> Unit = {}
    private var onInstall: () -> Unit = {}

    private val service by lazy {
        WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable {
                    events += "activate"
                    onActivate()
                    return AutoCloseable {
                        events += "clear-routes"
                        onClose()
                    }
                }
            },
            journal = object : WindowsNetworkLeaseJournal by records {
                override fun clear(leaseId: UUID) {
                    events += "clear-network-journal"
                    onClear()
                    records.clear(leaseId)
                }
            },
            warpJournal = records,
            warpBackend = object : WindowsWarpTunnelBackend {
                override fun validateAndBuildPlan(
                    configIni: String,
                    tunnelName: String,
                    bypassLan: Boolean,
                    egressOnly: Boolean,
                ) = RoutePlan(
                    interfaceName = tunnelName,
                    fwmark = null,
                    tunnelRoutes = emptyList(),
                    bypassRoutes = listOf("198.51.100.8/32"),
                    egressOnly = true,
                )
                override fun install(configIni: String, tunnelName: String): AutoCloseable {
                    onInstall()
                    return AutoCloseable { events += "clear-tunnel" }
                }
                override fun recover(tunnelName: String) = error("Unexpected tunnel recovery")
            },
        )
    }

    private fun start(): RoutePlan {
        val tunnel = service.startWarp(caller, lease, "profile", bypassLan = false, egressOnly = true)
        return RoutePlan(
            interfaceName = "ozero",
            fwmark = null,
            tunnelRoutes = listOf("0.0.0.0/0"),
            bypassRoutes = listOf("198.51.100.8/32"),
            warpTelegramRoutes = listOf(WarpTelegramRoute(tunnel, "149.154.175.50/32")),
        )
    }

    @Test
    fun `failed policy activation retains journal ownership until cleanup retry succeeds`() {
        val plan = start()
        val activation = IOException("route installation")
        val cleanup = IOException("journal removal")
        onActivate = { throw activation }
        onClear = { throw cleanup }
        val failure = assertThrows(IOException::class.java) {
            service.attachWarpPolicy(caller, lease, attachment, plan)
        }
        assertSame(activation, failure)
        assertSame(cleanup, failure.suppressed.single())
        assertTrue(Files.exists(root.resolve("network-lease.bin")))
        assertThrows(IllegalArgumentException::class.java) {
            service.attachWarpPolicy(caller, lease, attachment, plan)
        }

        onClear = {}
        service.retryDisconnectedOwnerCleanup()
        assertEquals(listOf("activate", "clear-network-journal", "clear-tunnel", "clear-network-journal"), events)
        assertFalse(Files.exists(root.resolve("network-lease.bin")))
        assertFalse(Files.exists(root.resolve("warp-lease.bin")))
    }

    @Test
    fun `reentrant install attach and detach cannot replace an in-progress transition`() {
        onInstall = {
            assertThrows(IllegalStateException::class.java) { start() }
        }
        val plan = start()
        onActivate = {
            assertThrows(IllegalStateException::class.java) {
                service.attachWarpPolicy(caller, lease, attachment, plan)
            }
        }
        onClose = {
            assertThrows(IllegalStateException::class.java) { service.detachWarpPolicy(caller, lease, attachment) }
        }
        service.attachWarpPolicy(caller, lease, attachment, plan)
        service.detachWarpPolicy(caller, lease, attachment)
        assertFalse(Files.exists(root.resolve("network-lease.bin")))
        assertTrue(Files.exists(root.resolve("warp-lease.bin")))
        service.stopForServiceShutdown()
        assertEquals(listOf("activate", "clear-routes", "clear-network-journal", "clear-tunnel"), events)
        assertFalse(Files.exists(root.resolve("warp-lease.bin")))
    }

    @Test
    fun `shutdown clears the attached policy journal once and never under the parent lease ID`() {
        val plan = start()
        service.attachWarpPolicy(caller, lease, attachment, plan)
        assertTrue(Files.exists(root.resolve("network-lease.bin")))
        service.stopForServiceShutdown()
        service.stopForServiceShutdown()
        assertEquals(listOf("activate", "clear-tunnel", "clear-routes", "clear-network-journal"), events)
        assertFalse(Files.exists(root.resolve("network-lease.bin")))
        assertFalse(Files.exists(root.resolve("warp-lease.bin")))
    }
}
