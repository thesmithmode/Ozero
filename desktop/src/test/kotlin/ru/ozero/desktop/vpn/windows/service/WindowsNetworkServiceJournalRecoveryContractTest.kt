package ru.ozero.desktop.vpn.windows.service

import java.io.EOFException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.WindowsDnsBackend
import ru.ozero.desktop.vpn.routing.WindowsDnsSnapshot

class WindowsNetworkServiceJournalRecoveryContractTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `pending DNS journal cannot be replaced by another valid owner`() {
        val journal = WindowsNetworkServiceJournal(temp)
        val file = temp.resolve("dns-recovery.bin")
        journal.recordTestDns(17, WindowsDnsSnapshot(listOf("192.0.2.53"), emptyList()))
        val pending = Files.readAllBytes(file)

        assertThrows(IllegalArgumentException::class.java) {
            journal.recordTestDns(18, WindowsDnsSnapshot(listOf("198.51.100.53"), emptyList()))
        }
        assertTrue(pending.contentEquals(Files.readAllBytes(file)))
        journal.clearAfterRestore(17)
        journal.recordTestDns(18, WindowsDnsSnapshot(listOf("198.51.100.53"), emptyList()))
        assertTrue(Files.exists(file))
    }

    @Test
    fun `invalid owned DNS address is rejected before accessing the adapter`() {
        val journal = WindowsNetworkServiceJournal(temp)
        journal.recordTestDns(17, WindowsDnsSnapshot(listOf("192.0.2.53"), emptyList()))
        val file = temp.resolve("dns-recovery.bin")
        val damaged = Files.readAllBytes(file)
        val offset = damaged.toString(Charsets.ISO_8859_1).indexOf("192.0.2.53")
        assertTrue(offset >= 0)
        damaged[offset] = 'x'.code.toByte()
        Files.write(file, damaged)
        val backend = object : WindowsDnsBackend {
            override fun isGone(owner: ru.ozero.desktop.vpn.routing.WindowsDnsOwner): Boolean =
                error("Invalid journal reached adapter")
            override fun snapshot(interfaceIndex: Int): WindowsDnsSnapshot = error("Invalid journal reached DNS")
        }

        assertThrows(IllegalArgumentException::class.java) { journal.recover(backend) }
        assertTrue(damaged.contentEquals(Files.readAllBytes(file)))
    }

    @Test
    fun `legacy DNS journal is archived without changing any adapter`() {
        val journal = WindowsNetworkServiceJournal(temp)
        val file = temp.resolve("dns-recovery.bin")
        val bytes = java.nio.ByteBuffer.allocate(10).putInt(0x4f5a4431).putInt(17).put(0).put(0).array()
        Files.write(file, bytes)
        val backend = object : WindowsDnsBackend {
            override fun snapshot(interfaceIndex: Int): WindowsDnsSnapshot = error("Unexpected snapshot")
            override fun set(interfaceIndex: Int, ipv4: List<String>, ipv6: List<String>) = error("Unexpected write")
        }
        journal.recover(backend)
        assertFalse(Files.exists(file))
        Files.list(temp).use { paths ->
            assertTrue(
                paths.anyMatch {
                    it.fileName.toString().startsWith("dns-recovery-legacy-") &&
                        Files.readAllBytes(it).contentEquals(bytes)
                },
            )
        }
    }

    @Test
    fun `DNS recovery rejects trailing record data before mutating system settings`() {
        val journal = WindowsNetworkServiceJournal(temp)
        journal.recordTestDns(17, WindowsDnsSnapshot(listOf("192.0.2.53"), listOf("2001:db8::53")))
        val file = temp.resolve("dns-recovery.bin")
        val corrupted = Files.readAllBytes(file) + byteArrayOf(0)
        Files.write(file, corrupted)
        var backendCalls = 0
        val backend = object : WindowsDnsBackend {
            override fun owner(interfaceIndex: Int, expectedName: String) =
                ru.ozero.desktop.vpn.routing.WindowsDnsOwner(
                    interfaceIndex,
                    "00000000-0000-0000-0000-000000000001",
                    expectedName,
                )

            override fun snapshot(interfaceIndex: Int): WindowsDnsSnapshot {
                backendCalls++
                return WindowsDnsSnapshot(emptyList(), emptyList())
            }
            override fun set(interfaceIndex: Int, ipv4: List<String>, ipv6: List<String>) {
                backendCalls++
            }
        }

        assertThrows(IllegalArgumentException::class.java) { journal.recover(backend) }

        assertEquals(0, backendCalls)
        assertTrue(Files.exists(file))
        assertTrue(Files.readAllBytes(file).contentEquals(corrupted))
    }

    @Test
    fun `pending WARP identity remains until a later authorized recovery completes`() {
        val journal = WindowsNetworkServiceJournal(temp)
        val tunnelName = "ozero123456789"
        journal.persistWarpPending(UUID.randomUUID(), "S-1-5-21-1-2-3-1001", tunnelName)
        val file = temp.resolve("warp-lease.bin")
        var recoveries = 0
        val backend = warpBackend { recoveredName ->
            assertEquals(tunnelName, recoveredName)
            recoveries++
            if (recoveries == 1) error("SCM still reports the tunnel")
        }

        assertThrows(IllegalStateException::class.java) { journal.recoverWarpTunnel(backend) }
        val pendingBytes = Files.readAllBytes(file)
        assertTrue(Files.exists(file))
        assertTrue(pendingBytes.contentEquals(Files.readAllBytes(file)))

        journal.recoverWarpTunnel(backend)

        assertEquals(2, recoveries)
        assertFalse(Files.exists(file))
    }

    @Test
    fun `truncated WARP identity is retained and never sent to recovery backend`() {
        val journal = WindowsNetworkServiceJournal(temp)
        journal.persistWarpPending(UUID.randomUUID(), "S-1-5-21-1-2-3-1001", "ozero123456789")
        val file = temp.resolve("warp-lease.bin")
        val truncated = Files.readAllBytes(file).dropLast(1).toByteArray()
        Files.write(file, truncated)
        var backendCalled = false

        assertThrows(EOFException::class.java) {
            journal.recoverWarpTunnel(warpBackend { backendCalled = true })
        }

        assertFalse(backendCalled)
        assertTrue(Files.exists(file))
        assertTrue(Files.readAllBytes(file).contentEquals(truncated))
    }

    private fun warpBackend(onRecover: (String) -> Unit) = object : WindowsWarpTunnelBackend {
        override fun validateAndBuildPlan(
            configIni: String,
            tunnelName: String,
            bypassLan: Boolean,
            egressOnly: Boolean,
        ): RoutePlan = error("not used")

        override fun install(configIni: String, tunnelName: String): AutoCloseable = error("not used")

        override fun recover(tunnelName: String) = onRecover(tunnelName)
    }
}
