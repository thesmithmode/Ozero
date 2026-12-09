package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsUnderlayFlowAddressClassificationTest {
    @Test
    fun `underlay flow accepts global IPv4 peers and excludes non-global address ranges`() {
        flow(remoteAddress = "8.8.8.8").validate(tunnelInterfaceIndex = 7)

        listOf(
            "0.1.2.3",       // 0.0.0.0/8
            "10.20.30.40",   // private use
            "100.64.0.1",    // shared address space
            "127.0.0.1",     // loopback
            "169.254.1.1",   // link local
            "172.20.1.1",    // private use
            "192.0.0.8",     // IETF protocol assignments
            "192.0.2.10",    // documentation
            "192.88.99.1",   // deprecated relay anycast
            "192.168.1.1",   // private use
            "198.18.1.1",    // benchmarking
            "198.51.100.10", // documentation
            "203.0.113.10",  // documentation
            "224.0.0.1",     // multicast
            "240.0.0.1",     // reserved
        ).forEach { address ->
            assertThrows(
                IllegalArgumentException::class.java,
                { flow(remoteAddress = address).validate(tunnelInterfaceIndex = 7) },
                address,
            )
        }
    }

    @Test
    fun `underlay flow requires a local unicast IPv4 address`() {
        listOf(
            "0.0.0.0",
            "127.0.0.1",
            "169.254.1.2",
            "224.0.0.1",
        ).forEach { address ->
            assertThrows(
                IllegalArgumentException::class.java,
                { flow(localAddress = address).validate(tunnelInterfaceIndex = 7) },
                address,
            )
        }

        assertDoesNotThrow { flow(localAddress = "192.168.10.20").validate(tunnelInterfaceIndex = 7) }
    }

    private fun flow(
        localAddress: String = "192.168.10.20",
        remoteAddress: String = "149.154.175.50",
    ) = WindowsEgressGuard.UnderlayFlow(
        interfaceIndex = 12,
        localAddress = localAddress,
        localPort = 50_123,
        remoteAddress = remoteAddress,
        remotePort = 443,
    )
}
