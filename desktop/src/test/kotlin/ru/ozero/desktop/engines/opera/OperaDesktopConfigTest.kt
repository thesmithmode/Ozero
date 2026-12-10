package ru.ozero.desktop.engines.opera

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OperaDesktopConfigTest {
    @Test
    fun `missing options use defaults and blank server address is absent`() {
        val config = OperaDesktopConfig.parse("{}")
        val blankAddress = OperaDesktopConfig.parse(JSONObject().put("serverAddress", "  ").toString())

        assertEquals(OperaDesktopRegion.EU, config.region)
        assertEquals(OperaDesktopSelection.FASTEST, config.selection)
        assertFalse(config.alternateBootstrap)
        assertNull(config.serverAddress)
        assertNull(blankAddress.serverAddress)
    }

    @Test
    fun `case insensitive enum names parse alongside alternate bootstrap and custom address`() {
        val config = OperaDesktopConfig.parse(
            JSONObject()
                .put("region", "am")
                .put("selection", "random")
                .put("alternateBootstrap", true)
                .put("serverAddress", " vpn.example,192.0.2.9:8443 ")
                .toString(),
        )

        assertEquals(OperaDesktopRegion.AM, config.region)
        assertEquals(OperaDesktopSelection.RANDOM, config.selection)
        assertTrue(config.alternateBootstrap)
        assertEquals("vpn.example,192.0.2.9:8443", config.serverAddress)
    }

    @Test
    fun `all declared region and selection choices are accepted`() {
        OperaDesktopRegion.entries.forEach { region ->
            assertEquals(region, OperaDesktopConfig.parse(JSONObject().put("region", region.name).toString()).region)
        }
        val arguments = mapOf("FIRST" to "first", "RANDOM" to "random", "FASTEST" to "fastest")
        OperaDesktopSelection.entries.forEach { selection ->
            assertEquals(
                selection,
                OperaDesktopConfig.parse(JSONObject().put("selection", selection.name).toString()).selection,
            )
            assertEquals(arguments.getValue(selection.name), selection.argument)
        }
    }

    @Test
    fun `unsupported enum and malformed custom address are rejected`() {
        listOf(
            JSONObject().put("region", "AFRICA"),
            JSONObject().put("selection", "CHEAPEST"),
            JSONObject().put("serverAddress", "vpn.example,192.0.2.999:443"),
            JSONObject().put("serverAddress", "vpn.example,192.0.2.9:0"),
        ).forEach { input ->
            assertThrows(IllegalArgumentException::class.java) {
                OperaDesktopConfig.parse(input.toString())
            }
        }
    }

    @Test
    fun `json boolean option preserves false and defaults missing value`() {
        val explicitFalse = OperaDesktopConfig.parse(
            JSONObject().put("alternateBootstrap", false).toString(),
        )
        val nonBoolean = OperaDesktopConfig.parse(
            JSONObject().put("alternateBootstrap", "not-a-boolean").toString(),
        )

        assertFalse(explicitFalse.alternateBootstrap)
        assertFalse(nonBoolean.alternateBootstrap)
    }
}
