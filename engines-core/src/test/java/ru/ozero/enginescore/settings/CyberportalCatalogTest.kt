package ru.ozero.enginescore.settings

import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class CyberportalCatalogTest {
    private fun item(id: String, path: String = id) =
        """{"id":"$id","label":"fixture","url":"${CyberportalCatalog.ORIGIN}/$path"}"""

    private fun body(items: String) = """{"success":true,"items":[$items]}"""

    @Test
    fun `catalog accepts complete valid list and rejects invalid lists atomically`() {
        val catalog = CyberportalCatalog { _, _ -> error("unexpected request") }
        val valid = body(item("CP-001") + "," + item("CP-002"))
        val accepted = catalog.parse(valid)
        assertEquals(listOf("CP-001", "CP-002"), accepted.map { it.id })
        assertFalse(accepted.toString().contains(CyberportalCatalog.ORIGIN))
        val invalid = listOf(
            body(""),
            body(List(65) { item("CP-%03d".format(it)) }.joinToString(",")),
            body(item("CP-001") + "," + item("CP-001")),
            body(item("CP-01")),
            body(item("CP-001", "CP-002")),
            body(item("CP-001", "CP-001?fixture=1")),
        )
        invalid.forEach { assertThrows(IOException::class.java) { catalog.parse(it) } }
        assertEquals(listOf("CP-001", "CP-002"), accepted.map { it.id })
    }

    @Test
    fun `fetch uses fixed catalog address and forwards address family`() {
        val calls = mutableListOf<Pair<String, Boolean>>()
        val catalog = CyberportalCatalog { uri, ipv6 ->
            calls += uri.toString() to ipv6
            body(item("CP-001"))
        }
        assertEquals("CP-001", catalog.fetch(false).single().id)
        assertEquals(listOf(CyberportalCatalog.CATALOG_URL to false), calls)
    }
}
