package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsDnsLeaseTest {
    @Test
    fun `install applies negotiated servers and close restores both address families`() {
        val backend = FakeWindowsDnsBackend(
            WindowsDnsSnapshot(listOf("192.0.2.53"), listOf("2001:db8:0:0:0:0:0:53")),
        )

        val lease = WindowsDnsLease.install(17, listOf("1.1.1.1", "2606:4700:4700::1111"), backend)

        assertEquals(
            WindowsDnsSnapshot(listOf("1.1.1.1"), listOf("2606:4700:4700:0:0:0:0:1111")),
            backend.current,
        )
        lease.close()
        assertEquals(WindowsDnsSnapshot(listOf("192.0.2.53"), listOf("2001:db8:0:0:0:0:0:53")), backend.current)
    }

    @Test
    fun `failed partial apply restores the original DNS snapshot`() {
        val initial = WindowsDnsSnapshot(listOf("192.0.2.53"), listOf("2001:db8::53"))
        val backend = FakeWindowsDnsBackend(initial).apply { failAfterNextSet = true }

        assertThrows(RouteConfigurationException::class.java) {
            WindowsDnsLease.install(17, listOf("1.1.1.1", "2606:4700:4700::1111"), backend)
        }

        assertEquals(initial, backend.current)
    }

    @Test
    fun `DNS restoration remains retryable after transient failure`() {
        val initial = WindowsDnsSnapshot(listOf("192.0.2.53"), emptyList())
        val backend = FakeWindowsDnsBackend(initial)
        val lease = WindowsDnsLease.install(17, listOf("1.1.1.1"), backend)
        backend.failRestore = true

        assertThrows(IllegalStateException::class.java) { lease.close() }
        backend.failRestore = false
        lease.close()

        assertEquals(initial, backend.current)
    }

    private class FakeWindowsDnsBackend(initial: WindowsDnsSnapshot) : WindowsDnsBackend {
        var current = initial
        var failAfterNextSet = false
        var failRestore = false

        override fun snapshot(interfaceIndex: Int): WindowsDnsSnapshot = current

        override fun set(interfaceIndex: Int, ipv4: List<String>, ipv6: List<String>) {
            if (failRestore && ipv4 == listOf("192.0.2.53")) {
                throw IllegalStateException("transient DNS restore failure")
            }
            current = WindowsDnsSnapshot(ipv4, ipv6)
            if (failAfterNextSet) {
                failAfterNextSet = false
                throw IllegalStateException("simulated partial Windows DNS apply")
            }
        }
    }
}
