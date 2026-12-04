package ru.ozero.desktop.engines.tgwss

import org.junit.jupiter.api.Assertions.assertEquals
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
}
