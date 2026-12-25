package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult

class DesktopSettingsValuePoliciesTest {
    @Test
    fun `manual engine ordering preserves configured priority and appends missing engines once`() {
        val order = desktopManualEngineChipOrder(
            listOf("UNKNOWN", "SINGBOX", "WARP", "SINGBOX", "FUTURE_ENGINE"),
        )

        assertEquals(DesktopEngineOption.SINGBOX, order[0])
        assertEquals(DesktopEngineOption.WARP, order[1])
        assertEquals(DesktopEngineOption.entries.toSet() - DesktopEngineOption.MASQUE - DesktopEngineOption.TGWSS, order.toSet())
        assertEquals(order.size, order.distinct().size)
    }

    @Test
    fun `desktop selectable and unavailable engine catalogs stay disjoint`() {
        assertTrue(DESKTOP_SELECTABLE_ENGINE_IDS.containsAll(DESKTOP_ENGINE_EXPECTED_SELECTABLE))
        assertTrue(DESKTOP_UNAVAILABLE_ENGINE_IDS.containsAll(DESKTOP_ENGINE_EXPECTED_UNAVAILABLE))
        assertTrue(DESKTOP_SELECTABLE_ENGINE_IDS.intersect(DESKTOP_UNAVAILABLE_ENGINE_IDS).isEmpty())
        assertEquals(DESKTOP_SELECTABLE_ENGINE_IDS.size, DESKTOP_SELECTABLE_ENGINE_IDS.distinct().size)
    }

    @Test
    fun `desktop gfVPN selector flattens every catalog entry with its group label`() {
        val options = desktopGfVpnServerOptions()
        val expected = ru.ozero.desktop.engines.gfvpn.GfVpnDesktopServerCatalog.countries
            .flatMap { (group, ids) -> ids.map { "$group • $it" } }

        assertEquals(expected, options.map(DesktopGfVpnServerOption::label))
        assertEquals(expected.size, options.size)
        assertTrue(options.all { it.id.isNotBlank() && it.catalogGroup.isNotBlank() })
    }

    @Test
    fun `warp profile names reject blank control and path characters and allow the boundary`() {
        assertFalse(isSafeDesktopWarpProfileName(""))
        assertFalse(isSafeDesktopWarpProfileName(" \t"))
        assertFalse(isSafeDesktopWarpProfileName("line\nbreak"))
        assertFalse(isSafeDesktopWarpProfileName("forward/name"))
        assertFalse(isSafeDesktopWarpProfileName("back\\name"))
        assertFalse(isSafeDesktopWarpProfileName("x".repeat(65)))
        assertTrue(isSafeDesktopWarpProfileName("x".repeat(64)))
        assertTrue(isSafeDesktopWarpProfileName("Ozero • primary"))
    }

    @Test
    fun `next warp slot name fills the first numeric gap and ignores unrelated names`() {
        val profile = sampleProfile()
        val slots = listOf(
            DesktopWarpProfileSlot(name = "Ozero-1", profile = profile),
            DesktopWarpProfileSlot(name = "Ozero-3", profile = profile),
            DesktopWarpProfileSlot(name = "Ozero-03", profile = profile),
            DesktopWarpProfileSlot(name = "primary", profile = profile),
            DesktopWarpProfileSlot(name = "Ozero-999999999999999999999", profile = profile),
        )

        assertEquals("Ozero-2", nextDesktopWarpProfileSlotName(slots))
        assertEquals("Ozero-1", nextDesktopWarpProfileSlotName(emptyList()))
    }

    private fun sampleProfile(): DesktopWarpProfile = when (
        val result = DesktopWarpProfile.parse(
            """
            [Interface]
            PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            Address = 10.64.0.2/32
            [Peer]
            PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            AllowedIPs = 0.0.0.0/0
            Endpoint = 198.51.100.1:2408
            """.trimIndent(),
        )
    ) {
        is DesktopWarpProfileResult.Parsed -> result.profile
        else -> error("Expected valid test profile")
    }

    private companion object {
        val DESKTOP_ENGINE_EXPECTED_SELECTABLE = setOf(
            "WARP", "URNETWORK", "BYEDPI", "SINGBOX", "FPTN", "MASQUE", "OPERA", "GFVPN",
        )
        val DESKTOP_ENGINE_EXPECTED_UNAVAILABLE = setOf("TGWSS")
    }
}
