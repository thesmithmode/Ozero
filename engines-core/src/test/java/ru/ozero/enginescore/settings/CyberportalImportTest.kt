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
}
