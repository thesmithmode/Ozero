package ru.ozero.enginescore

import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.settings.ByeDpiUiSettings

class DesktopByeDpiSectionTest {
    private fun section() = JSONObject()
        .put("args", "-s2")
        .put("hostsMode", "DISABLED")
        .put("hosts", JSONArray())

    @Test
    fun `legacy and current archive sections preserve their available fields`() {
        val old = DesktopByeDpiSection.decode(JSONObject().put("byeDpiSettings", section()), 6)
        assertFalse(old.hasSavedStrategies)
        assertEquals("-s2", old.settings.args)

        val saved = ByeDpiSavedStrategy("00000000-0000-0000-0000-000000000001", "Example", "-s3", true, 1)
        val current = section().put("savedStrategies", ByeDpiSavedStrategies.encode(listOf(saved)))
            .put("useUiMode", true).put("uiSettings", JSONObject(ByeDpiUiSettings.DEFAULT.toJson()))
            .put("dnsServers", JSONArray().put("9.9.9.9"))
        val decoded = DesktopByeDpiSection.decode(JSONObject().put("byeDpiSettings", current), 22)
        assertTrue(decoded.hasSavedStrategies)
        assertEquals(listOf(saved), decoded.settings.savedStrategies)
        assertTrue(decoded.settings.useUiMode)
        assertEquals(listOf("9.9.9.9"), decoded.settings.dnsServers)
    }

    @Test
    fun `malformed section fields fail before a plan can be made`() {
        val invalid = listOf(
            section().put("args", "--daemon"),
            section().put("hostsMode", "WHITELIST"),
            section().put("hosts", JSONArray().put("bad host")),
            section().put("unexpected", true),
        )
        invalid.forEach { value ->
            assertThrows(IOException::class.java) {
                DesktopByeDpiSection.decode(JSONObject().put("byeDpiSettings", value), 6)
            }
        }
    }

    @Test
    fun `version-specific strategy and ui requirements are enforced`() {
        val emptyLibrary = section().put("savedStrategies", JSONArray())
        assertThrows(IOException::class.java) {
            DesktopByeDpiSection.decode(JSONObject().put("byeDpiSettings", emptyLibrary), 15)
        }
        val missingLibrary = section().put("useUiMode", true)
            .put("uiSettings", JSONObject(ByeDpiUiSettings.DEFAULT.toJson()))
        assertThrows(IOException::class.java) {
            DesktopByeDpiSection.decode(JSONObject().put("byeDpiSettings", missingLibrary), 17)
        }
    }

    @Test
    fun `ui settings require complete matching values and types`() {
        fun decode(ui: JSONObject) = DesktopByeDpiSection.decode(
            JSONObject().put(
                "byeDpiSettings",
                section().put("savedStrategies", JSONArray()).put("useUiMode", true).put("uiSettings", ui),
            ),
            17,
        )
        fun defaults() = JSONObject(ByeDpiUiSettings.DEFAULT.toJson())
        assertEquals(ByeDpiUiSettings.DEFAULT, decode(defaults().put("maxConnections", 512.0)).settings.uiSettings)
        val malformed = listOf(
            defaults().apply { remove("maxConnections") },
            defaults().put("future", true),
            defaults().put("maxConnections", "512"),
            defaults().put("maxConnections", 512.5),
            defaults().put("noDomain", "false"),
            defaults().put("fakeSni", JSONObject.NULL),
            defaults().put("oobChar", "ab"),
            defaults().put("schemaVersion", 2),
        )
        malformed.forEach { ui -> assertThrows(IOException::class.java) { decode(ui) } }
    }
}
