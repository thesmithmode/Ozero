package ru.ozero.desktop.engines.gfvpn

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GfVpnDesktopServerCatalogFilterMatrixTest {
    @Test
    fun `country filters resolve only exact group codes and member server ids`() {
        GfVpnDesktopServerCatalog.countries.forEach { (country, ids) ->
            assertEquals(country, GfVpnDesktopServerCatalog.countryFor(country))
            ids.forEach { id -> assertEquals(country, GfVpnDesktopServerCatalog.countryFor(id), id) }
        }

        listOf("", " us", "US ", "us", "US-3", "US03", "IP", "192.0.2.1", "443", "unknown")
            .forEach { selection -> assertNull(GfVpnDesktopServerCatalog.countryFor(selection), selection) }
    }

    @Test
    fun `catalog filter groups preserve their declared server membership and ordering`() {
        val selectedGroups = listOf("RU", "RU0", "SG", "SG0", "HK0")
        val filtered = GfVpnDesktopServerCatalog.countries.filterKeys { it in selectedGroups }

        assertEquals(selectedGroups.toSet(), filtered.keys)
        assertEquals(listOf("RU1"), filtered.getValue("RU"))
        assertEquals(
            listOf(
                "RU010", "RU011", "RU012", "RU013", "RU015", "RU016", "RU017",
                "RU018", "RU019", "RU02", "RU020", "RU03", "RU05",
            ),
            filtered.getValue("RU0"),
        )
        assertEquals(listOf("SG10", "SG11", "SG12", "SG5", "SG6", "SG8", "SG9"), filtered.getValue("SG"))
        assertTrue(filtered.values.flatten().distinct().size == filtered.values.flatten().size)
    }
}
