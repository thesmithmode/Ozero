package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.tgwss.TelegramDestination
import ru.ozero.desktop.vpn.routing.UpstreamRoute

class WindowsWarpTelegramRouteSelectionMatrixTest {
    @Test
    fun `every allowlisted Telegram endpoint requires its exact selected WARP host route`() {
        TelegramDestination.underlayAddresses().forEach { endpoint ->
            assertDoesNotThrow(
                { requireWindowsWarpTelegramRouteSelection("ozero-warp", endpoint, selected(endpoint)) },
                "endpoint=$endpoint",
            )
        }
    }

    @Test
    fun `interface names enforce reserved namespace and maximum length boundaries`() {
        val validNames = listOf("ozero", "OZERO", "ozero0", "ozero123456789")
        validNames.forEach { name ->
            assertDoesNotThrow {
                requireWindowsWarpTelegramRouteSelection(name, "149.154.175.50", selected("149.154.175.50"))
            }
        }

        val invalidNames = listOf("", "oz", "xozero", "ozero/1", "ozero 1", "ozero1234567890")
        invalidNames.forEach { name ->
            assertThrows(IllegalArgumentException::class.java) {
                requireWindowsWarpTelegramRouteSelection(name, "149.154.175.50", selected("149.154.175.50"))
            }
        }
    }

    @Test
    fun `rejects malformed non Telegram IPv4 and IPv6 endpoints`() {
        val invalidEndpoints = listOf(
            "",
            "not-an-address",
            "149.154.175.50/32",
            "149.154.175.49",
            "1.1.1.1",
            "203.0.113.1",
            "2001:db8::1",
            "::ffff:149.154.175.50",
        )
        invalidEndpoints.forEach { endpoint ->
            assertThrows(IllegalArgumentException::class.java) {
                requireWindowsWarpTelegramRouteSelection("ozero-warp", endpoint, selected("149.154.175.50"))
            }
        }
    }

    @Test
    fun `rejects incomplete mismatched and overbroad selected routes`() {
        val endpoint = "149.154.175.50"
        val invalidRoutes = listOf(
            selected(endpoint).copy(tunnelIfIndex = 0),
            selected(endpoint).copy(interfaceIndex = 0),
            selected(endpoint).copy(interfaceIndex = 13),
            selected(endpoint).copy(tunnelIfIndex = 13),
            selected(endpoint).copy(selectedPrefix = "149.154.175.0/24"),
            selected(endpoint).copy(selectedPrefix = "0.0.0.0/0"),
            selected(endpoint).copy(selectedPrefix = "149.154.175.51/32"),
        )
        invalidRoutes.forEach { route ->
            assertThrows(IllegalArgumentException::class.java) {
                requireWindowsWarpTelegramRouteSelection("ozero-warp", endpoint, route)
            }
        }
    }

    private fun selected(endpoint: String, interfaceIndex: Int = 12) = UpstreamRoute(
        tunnelIfIndex = interfaceIndex,
        interfaceIndex = interfaceIndex,
        nextHop = "0.0.0.0",
        selectedPrefix = "$endpoint/32",
        hardwareInterface = false,
    )
}
