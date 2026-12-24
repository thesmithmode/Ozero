package ru.ozero.desktop.engines.urnetwork

import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class UrnetworkDesktopLocationCatalogBoundaryTest {
    @Test
    fun `geographic categories preserve first match order and missing provider counts remain unknown`() {
        val germany = choice(1, "Germany", "country", "de").put("provider_count", 0)
        val alternate = choice(1, "Germany alternate", "country", "DE").put("provider_count", 500)
        val region = choice(2, "Bavaria", "region", "DE").put("provider_count", Int.MAX_VALUE.toLong())
        val city = choice(3, "Munich", "city", "DE").put("provider_count", Int.MAX_VALUE.toLong() + 1L)
        val unknown = choice(4, "Unknown providers", "city", "").put("provider_count", -1)
        val string = choice(5, "String count", "city", null).put("provider_count", "9")
        val fractional = choice(6, "Fractional count", "city", "DE").put("provider_count", 1.25)
        val root = JSONObject()
            .put("BestMatches", JSONArray().put(germany))
            .put("Promoted", JSONObject.NULL)
            .put("Countries", JSONArray().put(alternate).put("not a location"))
            .put("Regions", JSONArray().put(region))
            .put("Cities", JSONArray().put(city).put(unknown).put(string).put(fractional))
        val parsed = parseUrnetworkDesktopLocations(root.toString())
        assertEquals((1..6).map { UUID(0L, it.toLong()).toString() }, parsed.map { it.location.id })
        assertEquals(
            listOf("Germany", "Bavaria", "Munich", "Unknown providers", "String count", "Fractional count"),
            parsed.map { it.location.name },
        )
        assertEquals(listOf(0, Int.MAX_VALUE, null, null, null, null), parsed.map { it.providers })
        assertEquals("DE", parsed.first().location.countryCode)
        assertNull(parsed[3].location.countryCode)
        assertNull(parsed[4].location.countryCode)
        assertFalse(JSONObject(parsed[4].location.encode()).has("country_code"))
        assertEquals(parsed[4].location, UrnetworkDesktopLocationChoice.decode(parsed[4].location.encode()))
    }

    @Test
    fun `invalid geographic rows do not discard the remaining selectable locations`() {
        val good = choice(1, "Paris", "city", "FR")
        val badIdentity = choice(7, "Bad identity", "city", "FR")
            .put("connect_location_id", JSONObject().put("location_id", "7"))
        val candidates = JSONArray()
            .put(choice(2, " ", "city", "FR"))
            .put(choice(3, "x".repeat(161), "city", "FR"))
            .put(choice(4, "Invalid\u0000name", "city", "FR"))
            .put(choice(5, "Unsupported", "continent", null))
            .put(choice(6, "Bad country code", "city", "FRA"))
            .put(badIdentity)
            .put(JSONObject.NULL)
            .put(good)
        val locations = parseUrnetworkDesktopLocations(JSONObject().put("Cities", candidates).toString())
        assertEquals(
            UrnetworkDesktopLocationChoice(UUID(0L, 1L).toString(), "Paris", "city", "FR"),
            locations.single().location,
        )
        assertNull(locations.single().providers)
        assertEquals(
            emptyList<UrnetworkDesktopLocationItem>(),
            parseUrnetworkDesktopLocations(JSONObject().put("Cities", JSONObject.NULL).toString())
        )
    }

    @Test
    fun `large catalogs are bounded without reordering their first selectable geographic rows`() {
        val rows = JSONArray(List(2049) { index -> choice(index + 1, "City ${index + 1}", "city", "FR") })
        val parsed = parseUrnetworkDesktopLocations(JSONObject().put("Cities", rows).toString())
        assertEquals(2048, parsed.size)
        assertEquals("City 1", parsed.first().location.name)
        assertEquals("City 2048", parsed.last().location.name)
        assertEquals(2048, parsed.map { it.location.id }.toSet().size)

        val oversizedGroup = JSONObject().put("Cities", JSONArray(List(4097) { JSONObject.NULL }))
        assertThrows(IllegalArgumentException::class.java) { parseUrnetworkDesktopLocations(oversizedGroup.toString()) }
        assertThrows(IllegalArgumentException::class.java) {
            parseUrnetworkDesktopLocations(
                " ".repeat(
                    2 * 1024 * 1024 + 1
                )
            )
        }
        assertThrows(IllegalArgumentException::class.java) { UrnetworkDesktopLocationChoice.decode(" ".repeat(1025)) }
    }

    private fun choice(index: Int, name: String, type: String, country: String?): JSONObject =
        JSONObject()
            .put("connect_location_id", JSONObject().put("location_id", UUID(0L, index.toLong()).toString()))
            .put("name", name)
            .put("location_type", type)
            .apply { country?.let { put("country_code", it) } }
}
