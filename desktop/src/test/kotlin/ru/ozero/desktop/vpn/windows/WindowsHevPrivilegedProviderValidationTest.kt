package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedStartRequest
import ru.ozero.desktop.vpn.forwarder.HevRuntimeResolver
import ru.ozero.desktop.vpn.forwarder.HevSocksTunnelConfig
import ru.ozero.desktop.vpn.forwarder.SocksEndpoint
import ru.ozero.desktop.vpn.routing.RoutePlan

class WindowsHevPrivilegedProviderValidationTest {
    private val provider = WindowsHevPrivilegedProvider()

    @Test
    fun `legacy start without broker-owned route plan is refused`() {
        assertThrows(IllegalStateException::class.java) { provider.start(validRequest()) }
    }

    @Test
    fun `provider refuses to start on non Windows hosts before contacting broker`() = withOsName("Linux") {
        assertThrows(IllegalStateException::class.java) {
            provider.start(validRequest(), validRoutePlan())
        }
    }

    @Test
    fun `provider rejects runtime identity that differs from the packaged runtime`() = withWindowsRuntime {
        val request = validRequest().copy(runtime = validRequest().runtime.copy(executableSha256 = "0".repeat(64)))

        assertThrows(IllegalArgumentException::class.java) {
            provider.start(request, validRoutePlan())
        }
    }

    @Test
    fun `route plan must match requested tunnel interface and mtu`() = withWindowsRuntime {
        val request = validRequest()
        val wrongInterface = validRoutePlan().copy(interfaceName = "ozero-other")
        val wrongMtu = validRoutePlan().copy(mtu = 1400)

        assertThrows(IllegalArgumentException::class.java) { provider.start(request, wrongInterface) }
        assertThrows(IllegalArgumentException::class.java) { provider.start(request, wrongMtu) }
    }

    private fun validRequest(): HevPrivilegedStartRequest {
        val previous = System.getProperty("os.name")
        return try {
            System.setProperty("os.name", "Windows 11")
            HevPrivilegedStartRequest(
                runtime = HevRuntimeResolver.current(),
                proxyEndpoint = SocksEndpoint("127.0.0.1", 1080),
                tunnel = HevSocksTunnelConfig(interfaceName = "ozero-test"),
                socketMark = null,
            )
        } finally {
            restoreOsName(previous)
        }
    }

    private fun validRoutePlan() = RoutePlan(
        interfaceName = "ozero-test",
        mtu = 1500,
        fwmark = null,
        tunnelRoutes = listOf("0.0.0.0/0"),
        bypassRoutes = listOf("198.51.100.8/32"),
    )

    private fun withWindowsRuntime(block: () -> Unit) = withOsName("Windows 11", block)

    private fun withOsName(name: String, block: () -> Unit) {
        val previous = System.getProperty("os.name")
        try {
            System.setProperty("os.name", name)
            block()
        } finally {
            restoreOsName(previous)
        }
    }

    private fun restoreOsName(previous: String?) {
        if (previous == null) System.clearProperty("os.name") else System.setProperty("os.name", previous)
    }
}
