package ru.ozero.desktop.engines.warp

import java.net.InetAddress
import java.net.InetSocketAddress
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LegacyWarpRoutesTest {
    @Test
    fun `underlay address list matches the supported Telegram destinations`() {
        val addresses = LegacyWarpRoutes.underlayAddresses()

        assertTrue(addresses.isNotEmpty())
        assertEquals(addresses.size, addresses.distinct().size)
        addresses.forEach { address ->
            assertTrue(LegacyWarpRoutes.allows(address, 443))
            assertFalse(LegacyWarpRoutes.allows(address, 5223))
        }
    }

    @Test
    fun `all supported ports resolve identically and unsupported ports stay outside the tunnel`() {
        val address = "149.154.167.41"

        listOf(80, 443, 5222).forEach { port ->
            assertTrue(LegacyWarpRoutes.allows(address, port), "port=$port")
        }
        listOf(-1, 0, 1, 79, 81, 442, 444, 5221, 5223, 65535, 65536).forEach { port ->
            assertFalse(LegacyWarpRoutes.allows(address, port), "port=$port")
        }
        assertFalse(LegacyWarpRoutes.allows("149.154.167.41", 0))
        assertFalse(LegacyWarpRoutes.allows("149.154.167.42", 443))
    }

    @Test
    fun `scoped WARP target permits only exact Cloudflare DoH address on TCP 443`() {
        assertTrue(isScopedWarpDnsTarget(InetSocketAddress(InetAddress.getByName(WARP_DOH_IPV4), 443)))
        assertTrue(isScopedWarpTarget(InetSocketAddress(InetAddress.getByName(WARP_DOH_IPV4), 443)))
        assertTrue(isScopedWarpTargetAddress(WARP_DOH_IPV4, 443))
        assertFalse(isScopedWarpTargetAddress(WARP_DOH_IPV4, 80))
        assertFalse(isScopedWarpTargetAddress("1.0.0.1", 443))
        assertFalse(isScopedWarpTargetAddress("1.1.1.2", 443))
    }
}
