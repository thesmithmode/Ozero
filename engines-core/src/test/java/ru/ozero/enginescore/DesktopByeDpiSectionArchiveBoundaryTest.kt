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

class DesktopByeDpiSectionArchiveBoundaryTest {
    private fun base() = JSONObject().put("args", "-s2").put("hostsMode", "DISABLED").put("hosts", JSONArray())

    private fun decode(value: JSONObject, version: Int) =
        DesktopByeDpiSection.decode(JSONObject().put("byeDpiSettings", value), version)

    private fun withUi() = base().put("savedStrategies", JSONArray()).put("useUiMode", false)
        .put("uiSettings", JSONObject(ByeDpiUiSettings.DEFAULT.toJson()))

    @Test
    fun `archive versions accept fields only when introduced or present in later formats`() {
        val strategy = ByeDpiSavedStrategy("00000000-0000-0000-0000-000000000001", "Example", "-s3", true, 1)
        val saved = { base().put("savedStrategies", ByeDpiSavedStrategies.encode(listOf(strategy))) }
        assertEquals(listOf(strategy), decode(saved(), 15).settings.savedStrategies)
        assertEquals(listOf(strategy), decode(saved(), 16).settings.savedStrategies)
        assertFalse(decode(base(), 16).hasSavedStrategies)
        assertFalse(decode(base(), 18).hasSavedStrategies)
        assertTrue(decode(withUi(), 17).hasSavedStrategies)
        assertTrue(decode(withUi(), 18).hasSavedStrategies)
        val dns = { withUi().put("dnsServers", JSONArray().put("9.9.9.9")) }
        assertEquals(listOf("9.9.9.9"), decode(dns(), 21).settings.dnsServers)
        assertEquals(listOf("9.9.9.9"), decode(dns(), 22).settings.dnsServers)
        assertEquals(emptyList<String>(), decode(withUi(), 22).settings.dnsServers)
        assertThrows(IOException::class.java) { decode(withUi(), 21) }
        assertThrows(IOException::class.java) { decode(base().put("savedStrategies", JSONArray()), 16) }
    }

    @Test
    fun `archive rejects oversized dns array and mismatched boolean settings`() {
        val tooMany = JSONArray()
        repeat(DesktopByeDpiSection.MAX_DNS_SERVERS + 1) { tooMany.put("1.1.1.1") }
        assertThrows(IOException::class.java) { decode(withUi().put("dnsServers", tooMany), 22) }
        val ui = JSONObject(ByeDpiUiSettings.DEFAULT.toJson()).put("noDomain", "true")
        assertThrows(IOException::class.java) { decode(withUi().put("uiSettings", ui), 18) }
    }

    @Test
    fun `serialized settings enforce byte limit after host validation`() {
        val longLabel = "a".repeat(63)
        val hosts = List(DesktopByeDpiSection.MAX_HOSTS) { index ->
            val lastLabel = index.toString().padStart(61, 'b')
            "$longLabel.$longLabel.$longLabel.$lastLabel"
        }
        assertEquals(hosts, DesktopByeDpiSection.validateHosts(hosts))
        assertThrows(IOException::class.java) {
            DesktopByeDpiSection.portableJson(DesktopByeDpiPortableSettings(hostsMode = "WHITELIST", hosts = hosts))
        }
    }

    @Test
    fun `nondefault ui settings choose ui format even when mode is disabled`() {
        val ui = ByeDpiUiSettings.DEFAULT.copy(noDomain = true)
        val json = DesktopByeDpiSection.portableJson(DesktopByeDpiPortableSettings(uiSettings = ui))
        assertEquals(3, json.getInt("version"))
        assertEquals(ui, DesktopByeDpiSection.decodeStored(json, 3).uiSettings)
        DesktopByeDpiSection.validateUiSettings(
            ui.copy(desyncMethod = ByeDpiUiSettings.DesyncMethod.FAKE, fakeSni = ""),
        )
    }
}
