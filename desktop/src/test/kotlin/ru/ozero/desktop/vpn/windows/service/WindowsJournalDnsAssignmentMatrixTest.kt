package ru.ozero.desktop.vpn.windows.service

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.routing.WindowsDnsBackend
import ru.ozero.desktop.vpn.routing.WindowsDnsOwner
import ru.ozero.desktop.vpn.routing.WindowsDnsRecord
import ru.ozero.desktop.vpn.routing.WindowsDnsSnapshot

class WindowsJournalDnsAssignmentMatrixTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `restart restores each family assignment mode from the durable journal`() {
        val owner = WindowsDnsOwner(17, "00000000-0000-0000-0000-000000000001", "ozeroTest")
        for (previousV4Auto in listOf(false, true)) {
            for (previousV6Auto in listOf(false, true)) {
                for (desiredV4Auto in listOf(false, true)) {
                    for (desiredV6Auto in listOf(false, true)) {
                        val directory = Files.createTempDirectory(temp, "dns-")
                        val previous = WindowsDnsSnapshot(
                            listOf("192.0.2.53"), listOf("2001:db8::53"), previousV4Auto, previousV6Auto,
                        )
                        val desired = WindowsDnsSnapshot(
                            listOf("198.51.100.53"), listOf("2001:db8::54"), desiredV4Auto, desiredV6Auto,
                        )
                        var current = desired
                        var writes = 0
                        val backend = object : WindowsDnsBackend {
                            override fun owner(interfaceIndex: Int, expectedName: String): WindowsDnsOwner = owner

                            override fun snapshot(interfaceIndex: Int): WindowsDnsSnapshot = current

                            override fun set(interfaceIndex: Int, ipv4: List<String>, ipv6: List<String>) {
                                assertEquals(owner.index, interfaceIndex)
                                writes++
                                current = WindowsDnsSnapshot(
                                    ipv4.ifEmpty { listOf("192.0.2.99") },
                                    ipv6.ifEmpty { listOf("2001:db8::99") },
                                    ipv4Automatic = ipv4.isEmpty(),
                                    ipv6Automatic = ipv6.isEmpty(),
                                )
                            }
                        }
                        WindowsNetworkServiceJournal(directory).recordOwned(WindowsDnsRecord(owner, previous, desired))
                        WindowsNetworkServiceJournal(directory).recover(backend)
                        assertEquals(if (desired.sameConfiguration(previous)) 0 else 1, writes)
                        assertTrue(current.sameConfiguration(previous))
                        assertFalse(Files.exists(directory.resolve("dns-recovery.bin")))
                    }
                }
            }
        }
    }
}
