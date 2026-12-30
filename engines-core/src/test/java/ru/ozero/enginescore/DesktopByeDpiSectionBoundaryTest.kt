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

class DesktopByeDpiSectionBoundaryTest {
    private fun base() = JSONObject().put("args", "-s2").put("hostsMode", "DISABLED").put("hosts", JSONArray())

    private fun stored(version: Int): JSONObject = base().put("version", version).apply {
        if (version >= 2) put("savedStrategies", JSONArray())
        if (version >= 3) {
            put("useUiMode", false)
            put("uiSettings", JSONObject(ByeDpiUiSettings.DEFAULT.toJson()))
        }
        if (version >= 4) put("dnsServers", JSONArray().put("1.1.1.1"))
    }

    @Test
    fun `stored versions preserve available settings without changing input`() {
        for (version in 1..4) {
            val json = stored(version)
            val original = json.toString()
            val result = DesktopByeDpiSection.decodeStored(json, version)
            assertEquals("-s2", result.args)
            assertEquals(emptyList<ByeDpiSavedStrategy>(), result.savedStrategies)
            assertFalse(result.useUiMode)
            assertEquals(if (version == 4) listOf("1.1.1.1") else emptyList<String>(), result.dnsServers)
            assertEquals(original, json.toString())
        }
        listOf(0, 5).forEach { version ->
            assertThrows(IllegalArgumentException::class.java) { DesktopByeDpiSection.decodeStored(base(), version) }
        }
    }

    @Test
    fun `archive versions reject absent and inconsistent sections`() {
        val legacy = DesktopByeDpiSection.decode(JSONObject(), 5)
        assertEquals(DesktopByeDpiPortableSettings(), legacy.settings)
        assertFalse(legacy.hasSavedStrategies)
        assertThrows(IOException::class.java) { DesktopByeDpiSection.decode(JSONObject(), 6) }
        val dnsWithoutUi = base().put("dnsServers", JSONArray().put("1.1.1.1"))
        assertThrows(IOException::class.java) {
            DesktopByeDpiSection.decode(JSONObject().put("byeDpiSettings", dnsWithoutUi), 22)
        }
        val uiWithoutSaved = base().put("useUiMode", true)
            .put("uiSettings", JSONObject(ByeDpiUiSettings.DEFAULT.toJson()))
        assertThrows(IOException::class.java) {
            DesktopByeDpiSection.decode(JSONObject().put("byeDpiSettings", uiWithoutSaved), 18)
        }
    }

    @Test
    fun `stored data rejects incorrect field types and malformed collections`() {
        val malformed = listOf(
            base().put("args", 2),
            base().put("hostsMode", true),
            base().put("hosts", "example.com"),
            base().put("hosts", JSONArray().put(42)),
            stored(2).put("savedStrategies", "invalid"),
            stored(3).put("useUiMode", "false"),
            stored(4).put("dnsServers", JSONArray()),
            stored(4).put("dnsServers", JSONArray().put("01.1.1.1")),
        )
        malformed.forEachIndexed { index, value ->
            val version = when (index) {
                4 -> 2
                5 -> 3
                6, 7 -> 4
                else -> 1
            }
            assertThrows(IOException::class.java) { DesktopByeDpiSection.decodeStored(value, version) }
        }
    }

    @Test
    fun `portable versions round trip settings and normalise hosts`() {
        val strategy = ByeDpiSavedStrategy("00000000-0000-0000-0000-000000000001", "Example", "-s3", true, 1)
        val cases = listOf(
            DesktopByeDpiPortableSettings(args = "-s2"),
            DesktopByeDpiPortableSettings(args = "-s2", savedStrategies = listOf(strategy)),
            DesktopByeDpiPortableSettings(args = "-s2", useUiMode = true),
            DesktopByeDpiPortableSettings(args = "-s2", dnsServers = listOf("9.9.9.9")),
        )
        cases.forEachIndexed { index, settings ->
            val json = DesktopByeDpiSection.portableJson(settings)
            assertEquals(index + 1, json.getInt("version"))
            assertEquals(settings, DesktopByeDpiSection.decodeStored(json, index + 1))
        }
        assertEquals(
            listOf("Example.com", "cdn.example.com"),
            DesktopByeDpiSection.validateHosts(listOf(" Example.com ", "cdn.example.com", "Example.com")),
        )
    }

    @Test
    fun `host and dns validation reject invalid values and limits`() {
        assertThrows(IllegalArgumentException::class.java) {
            DesktopByeDpiSection.validateHosts(List(DesktopByeDpiSection.MAX_HOSTS + 1) { "example.com" })
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopByeDpiSection.portableJson(DesktopByeDpiPortableSettings(hostsMode = "UNKNOWN"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopByeDpiSection.portableJson(DesktopByeDpiPortableSettings(hostsMode = "WHITELIST"))
        }
        listOf("01.2.3.4", "256.1.1.1", "1.1.1", "example.com").forEach { server ->
            assertThrows(IllegalArgumentException::class.java) {
                DesktopByeDpiSection.validateDnsServers(listOf(server))
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopByeDpiSection.validateDnsServers(List(DesktopByeDpiSection.MAX_DNS_SERVERS + 1) { "1.1.1.1" })
        }
        assertEquals(listOf(1, 2, 3, 4), DesktopByeDpiSection.parseIpv4("1.2.3.4"))
    }

    @Test
    fun `ui validation rejects negative values and invalid fake sni`() {
        val default = ByeDpiUiSettings.DEFAULT
        val invalid = listOf(
            default.copy(maxConnections = -1), default.copy(bufferSize = -1), default.copy(defaultTtl = -1),
            default.copy(fakeTtl = -1), default.copy(udpFakeCount = -1), default.copy(oobChar = "ab"),
            default.copy(desyncMethod = ByeDpiUiSettings.DesyncMethod.FAKE, fakeSni = "localhost"),
            default.copy(desyncMethod = ByeDpiUiSettings.DesyncMethod.FAKE, fakeSni = "bad host.example"),
        )
        invalid.forEach { settings ->
            assertThrows(IllegalArgumentException::class.java) { DesktopByeDpiSection.validateUiSettings(settings) }
        }
        DesktopByeDpiSection.validateUiSettings(
            default.copy(desyncMethod = ByeDpiUiSettings.DesyncMethod.FAKE, fakeSni = "www.example.com"),
        )
        assertTrue(DesktopByeDpiSection.portableJson(DesktopByeDpiPortableSettings(useUiMode = true)).has("uiSettings"))
    }
}
