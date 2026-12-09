package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.WindowsDnsBackend
import ru.ozero.desktop.vpn.routing.WindowsDnsSnapshot
import java.nio.file.Path
import java.nio.file.Files
import java.util.UUID

class WindowsNetworkServiceJournalTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `startup recovery stage is bounded to one validated protected marker`() {
        val journal = WindowsNetworkServiceJournal(temp)
        val marker = temp.resolve("startup-stage.txt")

        journal.recordStartupStage("HEV_RECOVERY_BEGIN")
        journal.recordStartupStage("NETWORK_RECOVERY_BEGIN")

        assertEquals("NETWORK_RECOVERY_BEGIN", Files.readString(marker).trim().substringAfterLast(' '))
        assertTrue(Files.size(marker) < 128)
        assertThrows(IllegalArgumentException::class.java) { journal.recordStartupStage("arbitrary value") }
    }

    @Test
    fun `WARP startup trace contains only bounded allowlisted stage codes`() {
        val journal = WindowsNetworkServiceJournal(temp)
        val trace = temp.resolve("warp-startup-stage.txt")
        journal.beginWarpStartupTrace()
        journal.recordWarpStartupStage(WindowsWarpStartupStage.TUNNEL_INSTALL_STARTED)
        journal.recordWarpStartupStage(WindowsWarpStartupStage.FAILED_TUNNEL_INSTALL)
        journal.recordWarpStartupStage(WindowsWarpStartupStage.FAILURE_CLEANUP_COMPLETE)

        assertEquals(
            listOf(
                "WARP_START_TUNNEL_INSTALL_STARTED",
                "WARP_START_FAILED_TUNNEL_INSTALL",
                "WARP_START_FAILURE_CLEANUP_COMPLETE",
            ),
            Files.readAllLines(trace),
        )
        assertTrue(Files.size(trace) < 256)
    }

    @Test
    fun `health RPC trace stores bounded stage metadata without request payloads`() {
        val journal = WindowsNetworkServiceJournal(temp)
        val connectionId = UUID.randomUUID()
        val requestId = UUID.randomUUID()
        journal.beginHealthRpcTrace()
        journal.recordHealthRpcTrace(connectionId, 42, null, "client-connected")
        journal.recordHealthRpcTrace(connectionId, 42, requestId, "health-request-decoded")

        val trace = Files.readString(temp.resolve("health-rpc.trace"))
        assertTrue(trace.contains("connection=$connectionId"))
        assertTrue(trace.contains("clientPid=42"))
        assertTrue(trace.contains("requestId=$requestId stage=health-request-decoded"))
        assertFalse(trace.contains("raw request payload"))
        assertThrows(IllegalArgumentException::class.java) {
            journal.recordHealthRpcTrace(connectionId, 42, requestId, "raw request payload")
        }
    }

    @Test
    fun `WARP write-ahead journal stores only service identity and recovers before deleting it`() {
        val journal = WindowsNetworkServiceJournal(temp)
        val leaseId = UUID.randomUUID()
        val tunnelName = "ozero123456789"
        journal.persistWarpPending(leaseId, "S-1-5-21-1-2-3-1001", tunnelName)
        val bytes = Files.readAllBytes(temp.resolve("warp-lease.bin"))
        assertFalse(bytes.toString(Charsets.ISO_8859_1).contains("PrivateKey"))
        assertThrows(IllegalArgumentException::class.java) {
            journal.persistWarpPending(UUID.randomUUID(), "S-1-5-21-1-2-3-1001", "arbitrary.exe")
        }
        journal.markWarpActive(leaseId)
        val recovered = mutableListOf<String>()
        val backend = object : WindowsWarpTunnelBackend {
            override fun validateAndBuildPlan(
                configIni: String,
                tunnelName: String,
                bypassLan: Boolean,
                egressOnly: Boolean,
            ): RoutePlan = error("not used")
            override fun install(configIni: String, tunnelName: String): AutoCloseable = error("not used")
            override fun recover(tunnelName: String) {
                recovered += tunnelName
            }
        }

        journal.recoverWarpTunnel(backend)

        assertEquals(listOf(tunnelName), recovered)
        assertFalse(Files.exists(temp.resolve("warp-lease.bin")))
    }

    @Test
    fun `failed WARP recovery retains write-ahead journal for retry`() {
        val journal = WindowsNetworkServiceJournal(temp)
        journal.persistWarpPending(UUID.randomUUID(), "S-1-5-21-1-2-3-1001", "ozero123456789")
        val backend = object : WindowsWarpTunnelBackend {
            override fun validateAndBuildPlan(
                configIni: String,
                tunnelName: String,
                bypassLan: Boolean,
                egressOnly: Boolean,
            ): RoutePlan = error("not used")
            override fun install(configIni: String, tunnelName: String): AutoCloseable = error("not used")
            override fun recover(tunnelName: String) {
                error("SCM cleanup failed")
            }
        }

        assertThrows(IllegalStateException::class.java) { journal.recoverWarpTunnel(backend) }
        assertTrue(Files.exists(temp.resolve("warp-lease.bin")))
    }

    @Test
    fun `lease intent is durable and only cleared after recovery`() {
        val journal = WindowsNetworkServiceJournal(temp)
        val id = UUID.randomUUID()
        val plan = RoutePlan(
            interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
            fwmark = null,
            tunnelRoutes = listOf("0.0.0.0/0"),
            bypassRoutes = listOf("198.51.100.8/32"),
        )
        journal.persistPending(id, "S-1-5-21-1-2-3-1001", plan)
        assertTrue(temp.resolve("network-lease.bin").toFile().isFile)
        journal.markActive(id)
        assertThrows(IllegalArgumentException::class.java) { journal.clear(UUID.randomUUID()) }
        journal.clearRecovered()
        assertFalse(temp.resolve("network-lease.bin").toFile().exists())
    }

    @Test
    fun `DNS recovery record is replayed and removed only after exact confirmation`() {
        val journal = WindowsNetworkServiceJournal(temp)
        val previous = WindowsDnsSnapshot(listOf("192.0.2.53"), listOf("2001:db8::53"))
        journal.recordBeforeMutation(7, previous)
        val backend = object : WindowsDnsBackend {
            private var actual = WindowsDnsSnapshot(emptyList(), emptyList())
            override fun snapshot(interfaceIndex: Int): WindowsDnsSnapshot {
                assertEquals(7, interfaceIndex)
                return actual
            }
            override fun set(interfaceIndex: Int, ipv4: List<String>, ipv6: List<String>) {
                assertEquals(7, interfaceIndex)
                actual = WindowsDnsSnapshot(ipv4, ipv6)
            }
        }

        journal.recover(backend)

        assertEquals(previous, backend.snapshot(7))
        assertFalse(temp.resolve("dns-recovery.bin").toFile().exists())
    }

    @Test
    fun `DNS journal survives a failed restore for retry`() {
        val journal = WindowsNetworkServiceJournal(temp)
        val previous = WindowsDnsSnapshot(listOf("192.0.2.53"), emptyList())
        journal.recordBeforeMutation(8, previous)
        val backend = object : WindowsDnsBackend {
            override fun snapshot(interfaceIndex: Int) = WindowsDnsSnapshot(emptyList(), emptyList())
            override fun set(interfaceIndex: Int, ipv4: List<String>, ipv6: List<String>) = Unit
        }
        assertThrows(IllegalStateException::class.java) { journal.recover(backend) }
        assertTrue(temp.resolve("dns-recovery.bin").toFile().exists())
    }
}
