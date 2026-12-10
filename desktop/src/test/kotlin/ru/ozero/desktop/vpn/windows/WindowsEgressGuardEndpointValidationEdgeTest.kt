package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsEgressGuardEndpointValidationEdgeTest {
    @Test
    fun `WARP endpoint validation rejects invalid tunnel index and nonallowlisted addresses`() {
        assertThrows(IllegalArgumentException::class.java) {
            WindowsEgressGuard.validateWarpTelegramEndpointsForTest(0, emptyList())
        }
        listOf(
            WindowsEgressGuard.WarpTelegramEndpoint("1.1.1.1", 12),
            WindowsEgressGuard.WarpTelegramEndpoint("2001:4860::1", 12),
            WindowsEgressGuard.WarpTelegramEndpoint("149.154.175.50", 0),
        ).forEach { endpoint ->
            assertThrows(IllegalArgumentException::class.java) {
                WindowsEgressGuard.validateWarpTelegramEndpointsForTest(7, listOf(endpoint))
            }
        }
    }

    @Test
    fun `WARP endpoint validation requires canonical IPv4 text`() {
        assertThrows(IllegalArgumentException::class.java) {
            WindowsEgressGuard.validateWarpTelegramEndpointsForTest(
                7,
                listOf(WindowsEgressGuard.WarpTelegramEndpoint("149.154.175.050", 12)),
            )
        }
    }
}
