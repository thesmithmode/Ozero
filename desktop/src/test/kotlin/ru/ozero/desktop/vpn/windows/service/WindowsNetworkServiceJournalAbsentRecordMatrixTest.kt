package ru.ozero.desktop.vpn.windows.service

import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.WindowsDnsBackend
import ru.ozero.desktop.vpn.routing.WindowsDnsSnapshot

class WindowsNetworkServiceJournalAbsentRecordMatrixTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `cleanup and recovery are noops when all durable records are absent`() {
        val journal = WindowsNetworkServiceJournal(temp)
        val backend = object : WindowsDnsBackend {
            override fun owner(interfaceIndex: Int, expectedName: String) =
                ru.ozero.desktop.vpn.routing.WindowsDnsOwner(
                    interfaceIndex,
                    "00000000-0000-0000-0000-000000000001",
                    expectedName,
                )

            override fun snapshot(interfaceIndex: Int): WindowsDnsSnapshot = error("No DNS recovery is pending")

            override fun set(interfaceIndex: Int, ipv4: List<String>, ipv6: List<String>) =
                error("No DNS recovery is pending")
        }
        val warpBackend = object : WindowsWarpTunnelBackend {
            override fun validateAndBuildPlan(
                configIni: String,
                tunnelName: String,
                bypassLan: Boolean,
                egressOnly: Boolean,
            ): RoutePlan = error("No WARP journal should be recovered")

            override fun install(configIni: String, tunnelName: String): AutoCloseable =
                error("No WARP journal should be installed")

            override fun recover(tunnelName: String) = error("No WARP recovery is pending")
        }

        journal.clear(UUID.randomUUID())
        journal.clearWarp(UUID.randomUUID())
        journal.clearAfterRestore(7)
        journal.recover(backend)
        journal.recoverWarpTunnel(warpBackend)
        journal.clearRecovered()

        Files.list(temp).use { files -> assertFalse(files.findAny().isPresent) }
    }

    @Test
    fun `invalid owner SID is rejected before creating either lease journal`() {
        val journal = WindowsNetworkServiceJournal(temp)
        val plan = RoutePlan(
            interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
            fwmark = null,
            tunnelRoutes = listOf("0.0.0.0/0"),
            bypassRoutes = listOf("198.51.100.8/32"),
        )

        assertThrows(IllegalArgumentException::class.java) {
            journal.persistPending(UUID.randomUUID(), "not-a-sid", plan)
        }
        assertThrows(IllegalArgumentException::class.java) {
            journal.persistWarpPending(UUID.randomUUID(), "not-a-sid", "ozero123456789")
        }

        assertFalse(Files.exists(temp.resolve("network-lease.bin")))
        assertFalse(Files.exists(temp.resolve("warp-lease.bin")))
    }
}
