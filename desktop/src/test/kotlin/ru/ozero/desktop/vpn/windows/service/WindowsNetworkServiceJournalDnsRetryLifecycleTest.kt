package ru.ozero.desktop.vpn.windows.service

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.routing.WindowsDnsLease
import ru.ozero.desktop.vpn.routing.WindowsDnsOwner
import ru.ozero.desktop.vpn.routing.WindowsDnsBackend
import ru.ozero.desktop.vpn.routing.WindowsDnsSnapshot

class WindowsNetworkServiceJournalDnsRetryLifecycleTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `identical effective addresses restore automatic or static assignment after close or restart`() {
        val originalAddress = listOf("192.0.2.53")
        val renewed = listOf("192.0.2.54")
        for (automatic in listOf(false, true)) {
            for (restart in listOf(false, true)) {
                val directory = Files.createDirectory(temp.resolve("$automatic-$restart"))
                val original = WindowsDnsSnapshot(originalAddress, emptyList(), ipv4Automatic = automatic)
                var actual = original
                val backend = object : WindowsDnsBackend {
                    override fun owner(interfaceIndex: Int, expectedName: String) =
                        WindowsDnsOwner(interfaceIndex, "00000000-0000-0000-0000-000000000001", expectedName)
                    override fun snapshot(interfaceIndex: Int) = actual
                    override fun set(interfaceIndex: Int, ipv4: List<String>, ipv6: List<String>) {
                        actual = if (ipv4.isEmpty()) {
                            WindowsDnsSnapshot(renewed, ipv6, ipv4Automatic = true)
                        } else {
                            WindowsDnsSnapshot(ipv4, ipv6)
                        }
                    }
                }
                val lease = WindowsDnsLease.install(
                    17, originalAddress, backend, WindowsNetworkServiceJournal(directory), "ozeroTest",
                )
                assertFalse(actual.ipv4Automatic)
                if (restart) WindowsNetworkServiceJournal(directory).recover(backend) else lease.close()
                assertEquals(automatic, actual.ipv4Automatic)
                assertEquals(if (automatic) renewed else originalAddress, actual.ipv4)
                assertFalse(Files.exists(directory.resolve("dns-recovery.bin")))
            }
        }
    }

    @Test
    fun `DNS recovery retains exact snapshot after failed confirmation and replays it after service restart`() {
        val original = WindowsDnsSnapshot(
            ipv4 = listOf("192.0.2.53", "198.51.100.53"),
            ipv6 = listOf("2001:db8::53"),
        )
        val initialJournal = WindowsNetworkServiceJournal(temp)
        initialJournal.recordTestDns(17, original)
        val journalFile = temp.resolve("dns-recovery.bin")
        val pendingRecord = Files.readAllBytes(journalFile)
        var actual = WindowsDnsSnapshot(emptyList(), emptyList())
        var writes = 0
        val backend = object : WindowsDnsBackend {
            override fun owner(interfaceIndex: Int, expectedName: String) =
                ru.ozero.desktop.vpn.routing.WindowsDnsOwner(
                    interfaceIndex,
                    "00000000-0000-0000-0000-000000000001",
                    expectedName,
                )

            override fun snapshot(interfaceIndex: Int): WindowsDnsSnapshot {
                assertEquals(17, interfaceIndex)
                return actual
            }

            override fun set(interfaceIndex: Int, ipv4: List<String>, ipv6: List<String>) {
                assertEquals(17, interfaceIndex)
                writes++
                actual = if (writes == 1) {
                    WindowsDnsSnapshot(emptyList(), emptyList())
                } else {
                    WindowsDnsSnapshot(ipv4, ipv6)
                }
            }
        }

        assertThrows(IllegalStateException::class.java) { initialJournal.recover(backend) }

        assertTrue(Files.exists(journalFile))
        assertTrue(pendingRecord.contentEquals(Files.readAllBytes(journalFile)))
        assertEquals(WindowsDnsSnapshot(emptyList(), emptyList()), actual)

        WindowsNetworkServiceJournal(temp).recover(backend)

        assertEquals(2, writes)
        assertEquals(original, actual)
        assertFalse(Files.exists(journalFile))
    }
}
