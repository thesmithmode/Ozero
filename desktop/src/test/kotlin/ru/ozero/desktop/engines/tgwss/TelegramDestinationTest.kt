package ru.ozero.desktop.engines.tgwss

import java.net.InetAddress
import java.net.InetSocketAddress
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TelegramDestinationTest {
    @Test
    fun `underlay address list matches the supported Telegram destinations`() {
        val addresses = TelegramDestination.underlayAddresses()

        assertTrue(addresses.isNotEmpty())
        assertEquals(addresses.size, addresses.distinct().size)
        addresses.forEach { address ->
            assertNotNull(TelegramDestination.resolve(address, 443))
            assertNull(TelegramDestination.resolve(address, 5223))
        }
    }

    @Test
    fun `kws1 web endpoint address is classified as Telegram DC1`() {
        val destination = TelegramDestination.resolve("149.154.174.100", 443)

        assertEquals(TelegramDestination(1, false), destination)
        assertEquals("kws1.web.telegram.org", destination?.host)
    }

    @Test
    fun `all supported ports resolve identically and unsupported ports stay outside the tunnel`() {
        val address = "149.154.167.41"
        val expected = TelegramDestination(2, false)

        listOf(80, 443, 5222).forEach { port ->
            assertEquals(expected, TelegramDestination.resolve(address, port), "port=$port")
        }
        listOf(-1, 0, 1, 79, 81, 442, 444, 5221, 5223, 65535, 65536).forEach { port ->
            assertNull(TelegramDestination.resolve(address, port), "port=$port")
        }
        assertNull(TelegramDestination.resolve("149.154.167.41", 0))
        assertNull(TelegramDestination.resolve("149.154.167.42", 443))
    }

    @Test
    fun `scoped WARP target permits only exact Cloudflare DoH address on TCP 443`() {
        assertTrue(isTelegramWssWarpDnsTarget(InetSocketAddress(InetAddress.getByName(WARP_DOH_IPV4), 443)))
        assertTrue(isTelegramWssWarpTarget(InetSocketAddress(InetAddress.getByName(WARP_DOH_IPV4), 443)))
        assertTrue(isTelegramWssWarpTargetAddress(WARP_DOH_IPV4, 443))
        assertFalse(isTelegramWssWarpTargetAddress(WARP_DOH_IPV4, 80))
        assertFalse(isTelegramWssWarpTargetAddress("1.0.0.1", 443))
        assertFalse(isTelegramWssWarpTargetAddress("1.1.1.2", 443))
        assertEquals(
            TelegramDestination.underlayAddresses() + WARP_DOH_IPV4,
            telegramWssWarpRouteAddresses(),
        )
    }

    @Test
    fun `media destinations expose media and regular Telegram hostname aliases`() {
        val dc1Media = TelegramDestination.resolve("149.154.175.52", 443)
        assertEquals(TelegramDestination(1, true), dc1Media)
        assertEquals("kws1-1.web.telegram.org", dc1Media?.host)
        assertEquals(
            listOf(
                "kws1-1.web.telegram.org",
                "kws1.web.telegram.org",
                "pluto-1.web.telegram.org",
                "pluto.web.telegram.org",
            ),
            dc1Media?.hosts,
        )

        val dc4Media = TelegramDestination.resolve("149.154.164.250", 5222)
        assertEquals("kws4-1.web.telegram.org", dc4Media?.host)
        assertEquals(
            listOf(
                "kws4-1.web.telegram.org",
                "kws4.web.telegram.org",
                "vesta-1.web.telegram.org",
                "vesta.web.telegram.org",
            ),
            dc4Media?.hosts,
        )
    }

    @Test
    fun `legacy dc203 destination aliases dc2 for host presentation`() {
        val destination = TelegramDestination.resolve("91.105.192.100", 443)

        assertEquals(TelegramDestination(203, false), destination)
        assertEquals("kws2.web.telegram.org", destination?.host)
        assertEquals(
            listOf("kws2.web.telegram.org", "venus.web.telegram.org", "venus-1.web.telegram.org"),
            destination?.hosts,
        )
    }
}
