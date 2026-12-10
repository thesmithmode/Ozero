package ru.ozero.desktop.engines.gfvpn

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GfVpnDesktopServerCatalogTest {
    @Test
    fun `country and server selections resolve to their catalog country`() {
        GfVpnDesktopServerCatalog.countries.forEach { (country, servers) ->
            assertEquals(country, GfVpnDesktopServerCatalog.countryFor(country))
            servers.forEach { server ->
                assertEquals(country, GfVpnDesktopServerCatalog.countryFor(server), server)
            }
        }
    }

    @Test
    fun `catalog selections are unique and unknown values stay unresolved`() {
        val servers = GfVpnDesktopServerCatalog.countries.values.flatten()
        assertEquals(servers.size, servers.toSet().size)
        assertTrue(GfVpnDesktopServerCatalog.countries.isNotEmpty())
        assertNull(GfVpnDesktopServerCatalog.countryFor("unknown-server"))
        assertNull(GfVpnDesktopServerCatalog.countryFor("br1"))
    }
}
