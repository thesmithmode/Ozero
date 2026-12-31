package ru.ozero.enginescore.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CyberportalImportTest {
    @Test
    fun `only exact catalog address opts in`() {
        assertTrue(isCyberportalCatalogImport(CyberportalCatalog.CATALOG_URL))
        assertFalse(isCyberportalCatalogImport(CyberportalCatalog.CATALOG_URL + "?other=1"))
        assertFalse(isCyberportalCatalogImport("https://example.test/subscription"))
    }

    @Test
    fun `only missing packs are planned without changing existing subscriptions`() {
        val first = CyberportalPack("CP-001", "first", "${CyberportalCatalog.ORIGIN}/CP-001")
        val second = CyberportalPack("CP-002", "second", "${CyberportalCatalog.ORIGIN}/CP-002")
        val existing = listOf(first.url, "https://example.test/ordinary")
        assertEquals(listOf(second), planCyberportalImport(listOf(first, second, second), existing))
        assertEquals(listOf(first.url, "https://example.test/ordinary"), existing)
        assertEquals(listOf(first, second), planCyberportalImport(listOf(first, second), emptyList()))
    }

    @Test
    fun `packs present at request start are not restored if deleted during request`() {
        val first = CyberportalPack("CP-001", "first", "${CyberportalCatalog.ORIGIN}/CP-001")
        val second = CyberportalPack("CP-002", "second", "${CyberportalCatalog.ORIGIN}/CP-002")
        assertEquals(listOf(second), planCyberportalImport(listOf(first, second), emptyList(), listOf(first.url)))
    }

    @Test
    fun `default https port identifies the same pack without matching unrelated urls`() {
        val first = CyberportalPack("CP-001", "first", "${CyberportalCatalog.ORIGIN}/CP-001")
        val withPort = first.copy(url = first.url.replace(".org/", ".org:443/"))
        val second = CyberportalPack("CP-002", "second", "${CyberportalCatalog.ORIGIN}/CP-002")
        val unrelated = listOf(
            "https://example.test/CP-001",
            first.url.replace(".org/", ".org:444/"),
            first.url + "?other=1",
            first.url.replace("https://", "http://"),
        )
        assertEquals(listOf(second), planCyberportalImport(listOf(first, withPort, second), listOf(withPort.url)))
        assertEquals(listOf(second), planCyberportalImport(listOf(withPort, first, second), listOf(first.url)))
        assertEquals(listOf(second), planCyberportalImport(listOf(first, withPort, second), emptyList(), listOf(withPort.url)))
        assertEquals(listOf(second), planCyberportalImport(listOf(withPort, first, second), emptyList(), listOf(first.url)))
        assertEquals(listOf(first, second), planCyberportalImport(listOf(first, withPort, second), unrelated))
        assertEquals(listOf(withPort, second), planCyberportalImport(listOf(withPort, first, second), unrelated))
    }
}
