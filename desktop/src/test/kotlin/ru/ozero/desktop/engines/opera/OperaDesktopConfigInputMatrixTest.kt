package ru.ozero.desktop.engines.opera

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OperaDesktopConfigInputMatrixTest {
    @Test
    fun `non object and malformed JSON documents are rejected`() {
        listOf("", "not-json", "[]", "null", "true", "42", "\"profile\"").forEach { json ->
            assertThrows(RuntimeException::class.java) { OperaDesktopConfig.parse(json) }
        }
    }

    @Test
    fun `wrong enum and custom address JSON types are rejected`() {
        listOf(
            JSONObject().put("region", 1),
            JSONObject().put("selection", false),
            JSONObject().put("serverAddress", 443),
            JSONObject().put("serverAddress", JSONObject()),
        ).forEach { json ->
            assertThrows(IllegalArgumentException::class.java) { OperaDesktopConfig.parse(json.toString()) }
        }
    }

    @Test
    fun `explicit null options use their defaults and clear the optional endpoint`() {
        val config = OperaDesktopConfig.parse(
            JSONObject()
                .put("region", JSONObject.NULL)
                .put("selection", JSONObject.NULL)
                .put("alternateBootstrap", JSONObject.NULL)
                .put("serverAddress", JSONObject.NULL)
                .toString(),
        )

        assertEquals(OperaDesktopRegion.EU, config.region)
        assertEquals(OperaDesktopSelection.FASTEST, config.selection)
        assertFalse(config.alternateBootstrap)
        assertNull(config.serverAddress)
    }

    @Test
    fun `enum values are uppercased but surrounding whitespace is rejected`() {
        listOf("eu" to OperaDesktopRegion.EU, "am" to OperaDesktopRegion.AM).forEach { (region, expected) ->
            assertEquals(expected, OperaDesktopConfig.parse(JSONObject().put("region", region).toString()).region)
        }
        assertThrows(IllegalArgumentException::class.java) {
            OperaDesktopConfig.parse(JSONObject().put("region", " EU ").toString())
        }
        assertThrows(IllegalArgumentException::class.java) {
            OperaDesktopConfig.parse(JSONObject().put("selection", " first ").toString())
        }
    }

    @Test
    fun `alternate bootstrap is true only for true values and otherwise defaults false`() {
        listOf(false, "false", 1, JSONObject.NULL, "unknown").forEach { value ->
            assertFalse(
                OperaDesktopConfig.parse(JSONObject().put("alternateBootstrap", value).toString())
                    .alternateBootstrap
            )
        }
        assertTrue(
            OperaDesktopConfig.parse(JSONObject().put("alternateBootstrap", "TrUe").toString())
                .alternateBootstrap
        )
    }

    @Test
    fun `unknown envelope keys do not alter supported settings`() {
        val config = OperaDesktopConfig.parse(
            JSONObject().put("region", "AS").put("unused", "ignored").toString(),
        )

        assertEquals(OperaDesktopRegion.AS, config.region)
        assertEquals(OperaDesktopSelection.FASTEST, config.selection)
        assertFalse(config.alternateBootstrap)
    }
}
