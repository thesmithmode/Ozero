package ru.ozero.desktop.engines.gfvpn

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GfVpnDesktopOptionsBoundaryMatrixTest {
    @Test
    fun `all documented server modes transports and inclusive concurrency bounds are accepted`() {
        GfVpnDesktopOptions.SERVER_MODES.forEach { mode ->
            GfVpnDesktopOptions(serverSelection = mode)
        }
        GfVpnDesktopServerCatalog.countries.forEach { (country, ids) ->
            GfVpnDesktopOptions(serverSelection = country)
            ids.forEach { id -> GfVpnDesktopOptions(serverSelection = id) }
        }
        GfVpnDesktopOptions.TRANSPORTS.forEach { transport ->
            GfVpnDesktopOptions(transport = transport)
        }
        listOf(0, 4).forEach { connections ->
            listOf(0, 10).forEach { attempts ->
                GfVpnDesktopOptions(
                    simultaneousConnections = connections,
                    maxConcurrentAttempts = attempts,
                )
            }
        }
    }

    @Test
    fun `rejects adjacent out of range values and case or whitespace variants`() {
        listOf(-1, 5).forEach { value ->
            assertThrows(IllegalArgumentException::class.java) {
                GfVpnDesktopOptions(simultaneousConnections = value)
            }
        }
        listOf(-1, 11).forEach { value ->
            assertThrows(IllegalArgumentException::class.java) {
                GfVpnDesktopOptions(maxConcurrentAttempts = value)
            }
        }
        listOf("AUTO", " auto", "auto ", "us3", "US3 ", "US-3", "127.0.0.1", "443").forEach { selection ->
            assertThrows(IllegalArgumentException::class.java) {
                GfVpnDesktopOptions(serverSelection = selection)
            }
        }
        listOf("h2", " H2", "H2 ", "TCP", "UDP").forEach { transport ->
            assertThrows(IllegalArgumentException::class.java) {
                GfVpnDesktopOptions(transport = transport)
            }
        }
    }

    @Test
    fun `managed modes apply the correct fallback and retain unrelated preferences`() {
        val whitelist = GfVpnDesktopOptions(
            serverSelection = "whitelist-ru",
            transport = "VKT",
            simultaneousConnections = 4,
            maxConcurrentAttempts = 10,
            rotation = "true",
            autoUpdate = false,
            cachedNodes = false,
            bypassLocalServices = true,
        )
        val whitelistEffective = whitelist.effective()
        assertTrue(whitelist.managedConcurrency)
        assertEquals("", whitelistEffective.transport)
        assertEquals(0, whitelistEffective.simultaneousConnections)
        assertEquals(0, whitelistEffective.maxConcurrentAttempts)
        assertEquals("", whitelistEffective.rotation)
        assertFalse(whitelistEffective.autoUpdate)
        assertFalse(whitelistEffective.cachedNodes)
        assertTrue(whitelistEffective.bypassLocalServices)

        val vkt = GfVpnDesktopOptions(
            serverSelection = "auto",
            transport = "VKT",
            simultaneousConnections = 4,
            maxConcurrentAttempts = 10,
            rotation = "false",
        )
        assertTrue(vkt.managedConcurrency)
        assertEquals(vkt.copy(simultaneousConnections = 0, maxConcurrentAttempts = 0, rotation = ""), vkt.effective())

        val ordinary = GfVpnDesktopOptions(transport = "H2", simultaneousConnections = 4)
        assertFalse(ordinary.managedConcurrency)
        assertSame(ordinary, ordinary.effective())
    }

    @Test
    fun `decode defaults on each invalid serialized field and preserves valid fallback values`() {
        val invalidEncodings = listOf(
            "unknown|H2|1|1|true|true|true|false",
            "auto|unknown|1|1|true|true|true|false",
            "auto|H2|-1|1|true|true|true|false",
            "auto|H2|1|11|true|true|true|false",
            "auto|H2|1|1|yes|true|true|false",
            "auto|H2|1|1|true|TRUE|true|false",
            "auto|H2|1|1|true|true|false|1",
        )

        invalidEncodings.forEach { raw ->
            assertSame(GfVpnDesktopOptions.DEFAULT, GfVpnDesktopOptions.decode(raw), "decode($raw)")
        }

        val valid = "US3|WT|4|10|false|false|true|true"
        assertEquals(
            GfVpnDesktopOptions("US3", "WT", 4, 10, "false", false, true, true),
            GfVpnDesktopOptions.decode(valid),
        )
    }
}
