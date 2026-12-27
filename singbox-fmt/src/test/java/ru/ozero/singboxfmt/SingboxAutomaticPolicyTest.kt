package ru.ozero.singboxfmt

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SingboxAutomaticPolicyTest {
    private data class Profile(val group: Long, val name: String)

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
    fun `country choices include stale exclusions and deduplicate current countries`() {
        assertEquals(setOf("DE", "FR"), singboxCountryChoices(listOf("🇩🇪 Berlin", "[DE] Frankfurt"), setOf("FR")))
    }

    @Test
    fun `empty matching group yields no fallback`() {
        val profiles = listOf(Profile(2, "🇩🇪 Frankfurt"))
        assertEquals(emptyList(), filterSingboxAutomaticProfiles(profiles, 1L, emptySet(), 50, Profile::group, Profile::name))
    }
}
