package ru.ozero.desktop.settings

import androidx.compose.ui.graphics.Color
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopPalette
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult

class DesktopSettingsValueObjectMatrixTest {
    @Test
    fun `split tunnel enum has stable persisted values`() {
        assertEquals(listOf("ALL", "BYPASS_LAN"), DesktopSplitTunnelMode.entries.map { it.name })
        assertEquals(DesktopSplitTunnelMode.ALL, DesktopSplitTunnelMode.valueOf("ALL"))
        assertEquals(DesktopSplitTunnelMode.BYPASS_LAN, DesktopSplitTunnelMode.valueOf("BYPASS_LAN"))
        assertNotEquals(DesktopSplitTunnelMode.ALL, DesktopSplitTunnelMode.BYPASS_LAN)
    }

    @Test
    fun `gfVPN server option label and data class operations preserve both fields`() {
        val option = DesktopGfVpnServerOption(id = "fr-1", catalogGroup = "France")
        val copy = option.copy()
        val (id, group) = copy

        assertEquals("France • fr-1", option.label)
        assertEquals(option, copy)
        assertEquals(option.hashCode(), copy.hashCode())
        assertEquals("fr-1", id)
        assertEquals("France", group)
        assertNotEquals(option, copy.copy(id = "fr-2"))
        assertNotEquals(option, copy.copy(catalogGroup = "Belgium"))
        assertTrue(option.toString().contains("catalogGroup=France"))
    }

    @Test
    fun `WARP profile slot data class retains supplied profile and generates UUID defaults`() {
        val profile = sampleProfile()
        val id = UUID.randomUUID().toString()
        val slot = DesktopWarpProfileSlot(id = id, name = "Primary", profile = profile)
        val copied = slot.copy()
        val (copiedId, copiedName, copiedProfile) = copied
        val generated = DesktopWarpProfileSlot(name = "Second", profile = profile)

        assertEquals(slot, copied)
        assertEquals(slot.hashCode(), copied.hashCode())
        assertEquals(id, copiedId)
        assertEquals("Primary", copiedName)
        assertSame(profile, copiedProfile)
        assertNotEquals(slot, copied.copy(id = UUID.randomUUID().toString()))
        assertNotEquals(slot, copied.copy(name = "Other"))
        assertNotEquals(slot, copied.copy(profile = sampleProfileDifferentEndpoint()))
        assertEquals(UUID.fromString(generated.id).toString(), generated.id)
        assertTrue(generated.toString().contains("name=Second"))
    }

    @Test
    fun `about link color policy maps all enabled and disabled colors exactly`() {
        listOf(DesktopPalette.Dark, DesktopPalette.Light).forEach { palette ->
            val policy = desktopAboutLinkButtonColorPolicy(palette)
            val container = policy.component1()
            val content = policy.component2()
            val disabledContainer = policy.component3()
            val disabledContent = policy.component4()
            val disabledBorder = policy.component5()
            val copied = policy.copy()

            assertEquals(palette.StateConnected, container)
            assertEquals(palette.Ink, content)
            assertEquals(palette.Bg1, disabledContainer)
            assertEquals(palette.Text2, disabledContent)
            assertEquals(palette.StateOff, disabledBorder)
            assertEquals(policy, copied)
            assertEquals(policy.hashCode(), copied.hashCode())
            assertNotEquals(policy, copied.copy(containerColor = Color.Unspecified))
            assertNotEquals(policy, copied.copy(contentColor = Color.Unspecified))
            assertNotEquals(policy, copied.copy(disabledContainerColor = Color.Unspecified))
            assertNotEquals(policy, copied.copy(disabledContentColor = Color.Unspecified))
            assertNotEquals(policy, copied.copy(disabledBorderColor = Color.Unspecified))
            assertNotEquals(Color.Unspecified, copied.containerColor)
            assertTrue(policy.toString().contains("disabledBorderColor"))
        }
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

    private fun sampleProfileDifferentEndpoint(): DesktopWarpProfile = when (
        val result = DesktopWarpProfile.parse(
            """
            [Interface]
            PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            Address = 10.64.0.2/32
            [Peer]
            PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            AllowedIPs = 0.0.0.0/0
            Endpoint = 198.51.100.2:2408
            """.trimIndent(),
        )
    ) {
        is DesktopWarpProfileResult.Parsed -> result.profile
        else -> error("Expected valid test profile")
    }
}
