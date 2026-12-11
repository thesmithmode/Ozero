package ru.ozero.desktop.vpn.windows

import java.net.InetAddress
import java.net.NetworkInterface
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

/** Covers flow admission predicates that are independent of the Windows Filtering Platform APIs. */
class WindowsEgressGuardAdmissionAndInterfaceMatrixTest {
    @Test
    fun `underlay flow rejects tunnel collision transport broadening and nonphysical local addresses`() {
        val invalidFlows = listOf(
            "same interface as the tunnel" to flow(interfaceIndex = 7),
            "UDP instead of TCP" to flow(protocol = 17),
            "destination port other than HTTPS" to flow(remotePort = 80),
            "zero destination port" to flow(remotePort = 0),
            "wildcard local address" to flow(localAddress = "0.0.0.0"),
            "loopback local address" to flow(localAddress = "127.0.0.1"),
            "link-local local address" to flow(localAddress = "169.254.10.20"),
            "multicast local address" to flow(localAddress = "224.0.0.1"),
            "IPv6 remote endpoint" to flow(remoteAddress = "2606:4700:4700::1111"),
            "link-local remote endpoint" to flow(remoteAddress = "169.254.10.20"),
        )

        invalidFlows.forEach { (reason, candidate) ->
            assertThrows(IllegalArgumentException::class.java, {
                candidate.validate(tunnelInterfaceIndex = 7)
            }, reason)
        }
    }

    @Test
    fun `physical interface validation rejects the loopback adapter and missing adapter`() {
        val loopback = checkNotNull(NetworkInterface.getByInetAddress(InetAddress.getLoopbackAddress()))
        val loopbackAddress = loopback.inetAddresses.asSequence().first().hostAddress.substringBefore('%')

        assertThrows(IllegalArgumentException::class.java, {
            flow(interfaceIndex = loopback.index, localAddress = loopbackAddress).validatePhysicalInterface()
        }, "loopback must never qualify as physical underlay")
        assertThrows(IllegalArgumentException::class.java, {
            flow(interfaceIndex = Int.MAX_VALUE).validatePhysicalInterface()
        }, "missing interface must be rejected")
    }

    private fun flow(
        interfaceIndex: Int = 12,
        localAddress: String = "192.168.10.20",
        localPort: Int = 51_234,
        remoteAddress: String = "149.154.175.50",
        remotePort: Int = 443,
        protocol: Int = 6,
    ) = WindowsEgressGuard.UnderlayFlow(
        interfaceIndex = interfaceIndex,
        localAddress = localAddress,
        localPort = localPort,
        remoteAddress = remoteAddress,
        remotePort = remotePort,
        protocol = protocol,
    )
}
