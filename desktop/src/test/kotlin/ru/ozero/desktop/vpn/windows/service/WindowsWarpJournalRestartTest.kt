package ru.ozero.desktop.vpn.windows.service

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.WindowsDnsBackend
import ru.ozero.desktop.vpn.routing.WindowsDnsSnapshot

class WindowsWarpJournalRestartTest {
    @TempDir
    lateinit var temp: Path

    private val lease = UUID.randomUUID()
    private val snapshot = WindowsDnsSnapshot(listOf("192.0.2.1"), listOf("2001:db8::1"))

    private fun restart() = WindowsNetworkServiceJournal(temp)

    @Test
    fun `pending and active records survive an interrupted uninstall and are consumed exactly once`() {
        val file = temp.resolve("warp-lease.bin")
        for (active in listOf(false, true)) {
            restart().persistWarpPending(lease, OWNER, TUNNEL)
            if (active) restart().markWarpActive(lease)
            val record = Files.readAllBytes(file)
            assertEquals(if (active) 2 else 1, record[4].toInt())
            val backend = RetryingBackend()
            assertThrows(IOException::class.java) { restart().recoverWarpTunnel(backend) }
            assertThrows(IllegalArgumentException::class.java) {
                restart().persistWarpPending(UUID.randomUUID(), OWNER, "ozero987654321")
            }
            assertThrows(IllegalArgumentException::class.java) { restart().markWarpActive(UUID.randomUUID()) }
            assertArrayEquals(record, Files.readAllBytes(file))
            repeat(2) { restart().recoverWarpTunnel(backend) }
            assertEquals(listOf(TUNNEL, TUNNEL), backend.tunnels)
            assertFalse(Files.exists(file))
            assertThrows(IllegalStateException::class.java) { restart().markWarpActive(lease) }
        }
    }

    @Test
    fun `invalid states and truncated identity never reach the uninstall backend`() {
        val file = temp.resolve("warp-lease.bin")
        restart().persistWarpPending(lease, OWNER, TUNNEL)
        val record = Files.readAllBytes(file)
        val backend = RetryingBackend()
        for (state in listOf(3, 255)) {
            val damaged = record.copyOf().apply { this[4] = state.toByte() }
            Files.write(file, damaged)
            assertThrows(IllegalArgumentException::class.java) { restart().recoverWarpTunnel(backend) }
            assertArrayEquals(damaged, Files.readAllBytes(file))
        }
        Files.write(file, record.copyOf(record.size - 1))
        assertThrows(java.io.EOFException::class.java) { restart().recoverWarpTunnel(backend) }
        assertEquals(emptyList<String>(), backend.tunnels)
    }

    @Test
    fun `failed DNS replacements retain both address families until restore is verified`() {
        val file = temp.resolve("dns-recovery.bin")
        restart().recordTestDns(7, snapshot)
        val bytes = Files.readAllBytes(file)
        val invalid = listOf(listOf("::1\u0000"), listOf("1".repeat(65)), List(RoutePlan.MAX_DNS_SERVERS + 1) { "::1" })
        invalid.forEach { addresses ->
            assertThrows(IllegalArgumentException::class.java) {
                restart().recordTestDns(8, WindowsDnsSnapshot(emptyList(), addresses))
            }
            assertArrayEquals(bytes, Files.readAllBytes(file))
            assertEquals(listOf(file), Files.list(temp).use { it.toList() })
        }
        assertThrows(IllegalArgumentException::class.java) { restart().recordTestDns(0, snapshot) }
        val backend = DnsRestore()
        assertThrows(IllegalStateException::class.java) { restart().recover(backend) }
        assertArrayEquals(bytes, Files.readAllBytes(file))
        repeat(2) { restart().recover(backend) }
        assertEquals(listOf(7 to snapshot, 7 to snapshot), backend.requests)
        assertFalse(Files.exists(file))
    }

    @Test
    fun `out of range DNS address lengths stop recovery before applying partial settings`() {
        val file = temp.resolve("dns-recovery.bin")
        restart().recordTestDns(7, snapshot)
        val bytes = Files.readAllBytes(file)
        val backend = DnsRestore()
        val firstAddressLength = DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            input.readInt()
            input.readInt()
            input.readUTF()
            input.readUTF()
            assertEquals(1, input.readUnsignedByte())
            bytes.size - input.available()
        }
        for (length in listOf(0, 65, 255)) {
            val damaged = bytes.copyOf().apply { this[firstAddressLength] = length.toByte() }
            Files.write(file, damaged)
            assertThrows(IllegalArgumentException::class.java) { restart().recover(backend) }
            assertArrayEquals(damaged, Files.readAllBytes(file))
        }
        assertEquals(0, backend.requests.size)
    }

    private class DnsRestore : WindowsDnsBackend {
        override fun owner(interfaceIndex: Int, expectedName: String) =
            ru.ozero.desktop.vpn.routing.WindowsDnsOwner(
                interfaceIndex,
                "00000000-0000-0000-0000-000000000001",
                expectedName,
            )

        val requests = mutableListOf<Pair<Int, WindowsDnsSnapshot>>()
        private var current = WindowsDnsSnapshot(emptyList(), emptyList())

        override fun set(interfaceIndex: Int, ipv4: List<String>, ipv6: List<String>) {
            requests += interfaceIndex to WindowsDnsSnapshot(ipv4, ipv6)
            current = if (requests.size == 1) WindowsDnsSnapshot(ipv4, emptyList()) else WindowsDnsSnapshot(ipv4, ipv6)
        }

        override fun snapshot(interfaceIndex: Int): WindowsDnsSnapshot = current
    }

    private class RetryingBackend : WindowsWarpTunnelBackend {
        val tunnels = mutableListOf<String>()

        override fun validateAndBuildPlan(
            configIni: String,
            tunnelName: String,
            bypassLan: Boolean,
            egressOnly: Boolean,
        ): RoutePlan = error("Unexpected validation during recovery")

        override fun install(configIni: String, tunnelName: String): AutoCloseable = error("Unexpected installation")

        override fun recover(tunnelName: String) {
            tunnels += tunnelName
            if (tunnels.size == 1) throw IOException("Service is still stopping")
        }
    }

    private companion object {
        const val OWNER = "S-1-5-21-1-2-3-1001"
        const val TUNNEL = "ozero123456789"
    }
}
