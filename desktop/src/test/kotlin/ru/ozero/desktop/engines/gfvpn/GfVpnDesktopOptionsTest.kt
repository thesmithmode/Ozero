package ru.ozero.desktop.engines.gfvpn

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GfVpnDesktopOptionsTest {
    @Test
    fun `options round trip through their encoded form`() {
        val options = GfVpnDesktopOptions(
            serverSelection = "performance",
            transport = "H2",
            simultaneousConnections = 3,
            maxConcurrentAttempts = 7,
            rotation = "true",
            autoUpdate = false,
            cachedNodes = false,
            bypassLocalServices = true,
        )
        assertEquals("performance|H2|3|7|true|false|false|true", options.encode())
        assertEquals(options, GfVpnDesktopOptions.decode(options.encode()))
        assertEquals(GfVpnDesktopOptions.DEFAULT, GfVpnDesktopOptions.decode(GfVpnDesktopOptions.DEFAULT.encode()))
    }

    @Test
    fun `catalog server ids are accepted as server selection`() {
        val serverId = GfVpnDesktopServerCatalog.countries.values.first().first()
        assertEquals(serverId, GfVpnDesktopOptions(serverSelection = serverId).serverSelection)
    }

    @Test
    fun `malformed or out of range encodings fall back to defaults`() {
        listOf(
            null,
            "",
            "auto|H2",
            "auto|H2|1|1|true|true|true|true|extra",
            "auto|H2|x|1|true|true|true|true",
            "auto|H2|1|1|true|yes|true|true",
            "auto|BOGUS|1|1|true|true|true|true",
            "nowhere|H2|1|1|true|true|true|true",
            "auto|H2|5|1|true|true|true|true",
            "auto|H2|1|11|true|true|true|true",
            "auto|H2|1|1|maybe|true|true|true",
        ).forEach { raw ->
            assertSame(GfVpnDesktopOptions.DEFAULT, GfVpnDesktopOptions.decode(raw), "decode($raw)")
        }
    }

    @Test
    fun `constructor rejects unsupported values`() {
        assertThrows(IllegalArgumentException::class.java) { GfVpnDesktopOptions(serverSelection = "nowhere") }
        assertThrows(IllegalArgumentException::class.java) { GfVpnDesktopOptions(transport = "QUIC") }
        assertThrows(IllegalArgumentException::class.java) { GfVpnDesktopOptions(simultaneousConnections = -1) }
        assertThrows(IllegalArgumentException::class.java) { GfVpnDesktopOptions(maxConcurrentAttempts = 11) }
        assertThrows(IllegalArgumentException::class.java) { GfVpnDesktopOptions(rotation = "sometimes") }
    }

    @Test
    fun `managed concurrency modes clear manual tuning`() {
        val unmanaged = GfVpnDesktopOptions(transport = "H2", simultaneousConnections = 2, rotation = "false")
        assertFalse(unmanaged.managedConcurrency)
        assertSame(unmanaged, unmanaged.effective())

        val whitelist = GfVpnDesktopOptions(
            serverSelection = "whitelist-ru",
            transport = "WT",
            simultaneousConnections = 2,
            maxConcurrentAttempts = 4,
            rotation = "true",
        )
        assertTrue(whitelist.managedConcurrency)
        assertEquals(
            whitelist.copy(transport = "", simultaneousConnections = 0, maxConcurrentAttempts = 0, rotation = ""),
            whitelist.effective(),
        )

        val vkt = GfVpnDesktopOptions(transport = "VKT", simultaneousConnections = 4, maxConcurrentAttempts = 9)
        assertTrue(vkt.managedConcurrency)
        assertEquals(
            vkt.copy(simultaneousConnections = 0, maxConcurrentAttempts = 0, rotation = ""),
            vkt.effective(),
        )
    }
}
