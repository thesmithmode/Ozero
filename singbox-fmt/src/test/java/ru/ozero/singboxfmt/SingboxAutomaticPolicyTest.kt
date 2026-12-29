package ru.ozero.singboxfmt

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SingboxAutomaticPolicyTest {
    private data class Profile(val group: Long, val name: String)

    @Test
    fun `country names in supported languages are recognized as complete words`() {
        listOf(
            "Germany", "Германия", "德国", "Alemania", "ألمانيا", "Allemagne", "जर्मनी", "Alemanha",
            "Deutschland", "ドイツ",
        )
            .forEach { assertEquals("DE", singboxCountryFromName("$it 01"), it) }
        assertEquals("RU", singboxCountryFromName("RUSSIA 01"))
        assertNull(singboxCountryFromName("supergermanyproxy"))
        assertEquals("FR", singboxCountryFromName("🇫🇷 Germany DE-01"))
        assertEquals("NL", singboxCountryFromName("[NL] Germany"))
        assertEquals("FR", singboxCountryFromName("FR Germany"))
    }

    @Test
    fun `country labels may touch numbers but not letters`() {
        assertEquals("DE", singboxCountryFromName("Germany1"))
        assertEquals("DE", singboxCountryFromName("DE1"))
        assertEquals("DE", singboxCountryFromName("德国1"))
        assertNull(singboxCountryFromName("superGermany1"))
        assertNull(singboxCountryFromName("GermanyProxy1"))
        assertNull(singboxCountryFromName("美国代理1"))
        assertNull(singboxCountryFromName("Germany\u20dd 01"))
    }

    @Test
    fun `localized country exclusions apply per group before the limit`() {
        val profiles = listOf(Profile(1, "Germany 01"), Profile(2, "Германия 02"), Profile(1, "Unknown"))
        val selected = filterSingboxAutomaticProfilesByGroup(
            profiles, null, mapOf(1L to setOf("DE")), 2, Profile::group, Profile::name,
        )
        assertEquals(listOf("Германия 02", "Unknown"), selected.map(Profile::name))
    }

    @Test
    fun `group and excluded countries are filtered before candidate limit`() {
        val profiles = listOf(
            Profile(1, "🇩🇪 Frankfurt"), Profile(2, "🇳🇱 Amsterdam"),
            Profile(1, "[DE] Berlin"), Profile(1, "🇫🇷 Paris"), Profile(1, "Unknown"),
        )
        val selected = filterSingboxAutomaticProfiles(profiles, 1L, setOf("DE"), 2, Profile::group, Profile::name)
        assertEquals(listOf("🇫🇷 Paris", "Unknown"), selected.map(Profile::name))
    }

    @Test
    fun `global automatic selection applies each group exclusion before the limit`() {
        val profiles = listOf(Profile(1, "DE-01"), Profile(1, "DE-02"), Profile(2, "DE-03"), Profile(1, "FR-01"))
        val selected = filterSingboxAutomaticProfilesByGroup(
            profiles, null, mapOf(1L to setOf("DE")), 2, Profile::group, Profile::name,
        )
        assertEquals(listOf("DE-03", "FR-01"), selected.map(Profile::name))
    }

    @Test
    fun `group exclusions normalize aliases and keep unknown countries eligible`() {
        val profiles = listOf(Profile(1, "UK-01"), Profile(1, "Unknown"), Profile(2, "GB-02"))
        val selected = filterSingboxAutomaticProfilesByGroup(
            profiles, null, mapOf(1L to setOf(" uk ", "invalid")), 2, Profile::group, Profile::name,
        )
        assertEquals(listOf(profiles[1], profiles[2]), selected)
    }

    @Test
    fun `unknown countries stay eligible and country codes normalize`() {
        assertEquals("DE", singboxCountryFromName("🇩🇪 Frankfurt"))
        assertEquals("GB", singboxCountryFromName("UK-1"))
        assertEquals("NL", singboxCountryFromName("[NL] Amsterdam"))
        assertNull(singboxCountryFromName("Unknown"))
    }

    @Test
    fun `protocols and ordinary words are not interpreted as countries`() {
        assertNull(singboxCountryFromName("SS server"))
        assertNull(singboxCountryFromName("IN test"))
        assertNull(singboxCountryFromName("NO proxy"))
        assertEquals("IN", singboxCountryFromName("🇮🇳 India"))
        assertEquals("US", singboxCountryFromName("US-01"))
        assertEquals("IT", singboxCountryFromName("[IT] Rome"))
        assertEquals("BY", singboxCountryFromName("BY"))
        assertEquals("DE", singboxCountryFromName("🇿🇿 [DE] Berlin"))
        assertNull(singboxCountryFromName("Servers IN Europe"))
    }

    @Test
    fun `explicit tokens normalize and unrecognized flags allow later country labels`() {
        assertEquals("GB", normalizeSingboxCountry(" uk "))
        assertNull(normalizeSingboxCountry("ZZ"))
        assertEquals("IT", singboxCountryFromName("IT server", allowAmbiguousTokens = true))
        assertNull(singboxCountryFromName("IT server"))
        assertNull(singboxCountryFromName("[SS] proxy"))
        assertEquals("FR", singboxCountryFromName("🇿🇿 FR-01"))
        assertNull(singboxCountryFromName("🇿🇿 Unknown"))
    }

    @Test
    fun `zero and negative limits yield no automatic candidates`() {
        val profiles = listOf(Profile(1, "DE-01"))
        for (limit in listOf(0, -1)) {
            assertEquals(
                emptyList(),
                filterSingboxAutomaticProfiles(profiles, null, emptySet(), limit, Profile::group, Profile::name),
            )
        }
    }

    @Test
    fun `country choices include stale exclusions and deduplicate current countries`() {
        assertEquals(setOf("DE", "FR"), singboxCountryChoices(listOf("🇩🇪 Berlin", "[DE] Frankfurt"), setOf("FR")))
    }

    @Test
    fun `empty matching group yields no fallback`() {
        val profiles = listOf(Profile(2, "🇩🇪 Frankfurt"))
        assertEquals(
            emptyList(),
            filterSingboxAutomaticProfiles(profiles, 1L, emptySet(), 50, Profile::group, Profile::name),
        )
    }
}
