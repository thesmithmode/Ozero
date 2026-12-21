package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsDnsLeasePartialFamilyRollbackTest {
    @Test
    fun `a failed update of either address family restores the other before clearing the journal`() {
        val previous = WindowsDnsSnapshot(listOf("192.0.2.53"), listOf("2001:db8::53"))
        val desired = WindowsDnsSnapshot(listOf("1.1.1.1"), listOf("2606:4700:4700::1111"))
        for (ipv4First in listOf(true, false)) {
            val events = mutableListOf<String>()
            var current = previous
            var firstWrite = true
            val backend = object : WindowsDnsBackend {
                override fun owner(interfaceIndex: Int, expectedName: String) =
                    WindowsDnsOwner(interfaceIndex, "00000000-0000-0000-0000-000000000001", expectedName)

                override fun snapshot(interfaceIndex: Int) = current

                override fun set(interfaceIndex: Int, ipv4: List<String>, ipv6: List<String>) {
                    if (firstWrite) {
                        firstWrite = false
                        events += "partial"
                        current = if (ipv4First) previous.copy(ipv4 = ipv4) else previous.copy(ipv6 = ipv6)
                        throw IllegalStateException("second address family failed")
                    }
                    events += "restore"
                    current = WindowsDnsSnapshot(ipv4, ipv6)
                }
            }
            val journal = object : WindowsDnsRecoveryJournal {
                override fun recordBeforeMutation(interfaceIndex: Int, snapshot: WindowsDnsSnapshot) {
                    assertEquals(previous, snapshot)
                    events += "record"
                }

                override fun clearAfterRestore(interfaceIndex: Int) {
                    assertEquals(previous, current)
                    events += "clear"
                }

                override fun recover(backend: WindowsDnsBackend) = Unit
            }

            val failure = assertThrows(RouteConfigurationException::class.java) {
                WindowsDnsLease.install(17, desired.ipv4 + desired.ipv6, backend, journal)
            }
            assertNotNull(failure.cause)
            assertEquals(previous, current)
            assertEquals(listOf("record", "partial", "restore", "clear"), events)
        }
    }
}
