package ru.ozero.corebackup

import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class DesktopBackupGfVpnSectionTest {
    @Test
    fun `package urls and cached nodes survive repeated transfers`() {
        val urls = JSONArray().put("https://example.invalid/CP-002").put("https://example.invalid/CP-007")
        val nodes = JSONArray().put(node("node-one", "CP-002"))
            .put(node("node-two", "CP-007").put("country", "DE"))
        val section = section().put("subscriptionUrls", urls).put("cachedLinks", nodes)
        var root = archiveRoot(13, section)
        repeat(2) {
            val bytes = DesktopBackupEnvelope.encrypt(root.toString().toByteArray(), 13, password)
            val (opened, version) = DesktopBackupFormat.decryptRoot(bytes, password)
            val categories = DesktopBackupFormat.categories(opened, true, true)
            val restored = DesktopBackupFormat.gfVpnSection(opened, version, "GFVPN" in categories)!!
            assertSection(restored)
            root = archiveRoot(13, restored)
        }
    }

    @Test
    fun `versions and selected category govern section access`() {
        val root = JSONObject().put("gfVpn", section())
        assertNull(DesktopBackupFormat.gfVpnSection(root, 12, true))
        for (version in listOf(13, 14, 22)) {
            val restored = DesktopBackupFormat.gfVpnSection(root, version, true)!!
            assertEquals(1, restored.getInt("version"))
            assertEquals("", restored.getString("manualLinks"))
            assertThrows(IOException::class.java) { DesktopBackupFormat.gfVpnSection(root, version, false) }
        }
        root.put("gfVpn", JSONObject.NULL)
        assertNull(DesktopBackupFormat.gfVpnSection(root, 13, true))
        assertThrows(IOException::class.java) { DesktopBackupFormat.gfVpnSection(root, 13, false) }
        assertNull(DesktopBackupFormat.gfVpnSection(root, 14, false))
        root.remove("gfVpn")
        assertThrows(IOException::class.java) { DesktopBackupFormat.gfVpnSection(root, 14, true) }
        root.put("gfVpn", "invalid")
        assertThrows(IOException::class.java) { DesktopBackupFormat.gfVpnSection(root, 14, true) }
    }

    @Test
    fun `section rejects unknown fields invalid types and invalid nodes`() {
        val invalid = listOf(
            section().put("extra", true),
            section().also { it.remove("manualLinks") },
            section().put("version", 2),
            section().put("version", "1"),
            section().put("manualLinks", 1),
            section().put("backendSpec", JSONObject.NULL),
            section().put("backendApiKey", false),
            section().put("selection", JSONArray()),
            section().put("lastRefreshMs", -1),
            section().put("lastRefreshMs", 1.5),
            section().put("lastRefreshMs", "1"),
            section().put("subscriptionUrls", JSONArray().put(1)),
            section().put("subscriptionUrls", "url"),
            section().put("cachedLinks", JSONArray().put("node")),
            section().put("cachedLinks", JSONArray().put(JSONObject().put("link", "a"))),
            section().put("cachedLinks", JSONArray().put(node("a", "b").put("source", 1))),
            section().put("cachedLinks", JSONArray().put(node("a", "b").put("country", JSONObject.NULL))),
            section().put("cachedLinks", JSONArray().put(node("a", "b").put("extra", true))),
        )
        invalid.forEach { assertThrows(IOException::class.java) { DesktopBackupFormat.validateGfVpn(it) } }
    }

    @Test
    fun `section byte size is limited including utf8 encoding`() {
        val base = section()
        val remaining = DesktopBackupFormat.GFVPN_MAX_BYTES - base.toString().toByteArray(Charsets.UTF_8).size
        base.put("manualLinks", "a".repeat(remaining))
        DesktopBackupFormat.validateGfVpn(base)
        base.put("manualLinks", "a".repeat(remaining - 1) + "é")
        assertThrows(IOException::class.java) { DesktopBackupFormat.validateGfVpn(base) }
    }

    @Test
    fun `malformed encrypted data fails without exposing contents or password`() {
        val secret = "private-archive-content"
        val bytes = DesktopBackupEnvelope.encrypt("{\"gfVpn\":\"$secret\"".toByteArray(), 13, password)
        val failure = assertThrows(IOException::class.java) { DesktopBackupFormat.decryptRoot(bytes, password) }
        assertEquals("Backup data is invalid", failure.message)
        assertFalse(failure.toString().contains(secret))
        assertFalse(failure.toString().contains(String(password)))
    }

    private fun assertSection(restored: JSONObject) {
        assertEquals(1, restored.getInt("version"))
        for (field in listOf("manualLinks", "backendSpec", "backendApiKey", "selection")) {
            assertEquals("", restored.getString(field))
        }
        assertEquals(0L, restored.getLong("lastRefreshMs"))
        val urls = restored.getJSONArray("subscriptionUrls")
        assertEquals(2, urls.length())
        assertEquals("https://example.invalid/CP-002", urls.getString(0))
        assertEquals("https://example.invalid/CP-007", urls.getString(1))
        val nodes = restored.getJSONArray("cachedLinks")
        assertEquals(2, nodes.length())
        val first = nodes.getJSONObject(0)
        assertEquals("node-one", first.getString("link"))
        assertEquals("CP-002", first.getString("source"))
        assertFalse(first.has("country"))
        val second = nodes.getJSONObject(1)
        assertEquals("node-two", second.getString("link"))
        assertEquals("CP-007", second.getString("source"))
        assertEquals("DE", second.getString("country"))
    }

    private fun node(link: String, source: String) = JSONObject().put("link", link).put("source", source)

    private fun section() = JSONObject().put("version", 1).put("manualLinks", "")
        .put("subscriptionUrls", JSONArray()).put("backendSpec", "").put("backendApiKey", "")
        .put("selection", "").put("lastRefreshMs", 0).put("cachedLinks", JSONArray())

    private fun archiveRoot(version: Int, section: JSONObject) = JSONObject()
        .put("version", version).put("categories", JSONArray().put("GFVPN"))
        .put("preferences", JSONObject()).put("warpProfiles", JSONArray()).put("singboxProfile", JSONObject.NULL)
        .put("masqueProfile", JSONObject.NULL).put("fptnToken", JSONObject.NULL).put("masterDns", JSONObject.NULL)
        .put("subscriptionGroups", JSONArray()).put("byeDpiSettings", JSONObject())
        .put("localSingboxProfile", JSONObject.NULL).put("masqueTransport", "AUTO")
        .put("routingPolicy", JSONObject.NULL).put("gfVpn", section)

    private companion object {
        val password = "synthetic-password".toCharArray()
    }
}
