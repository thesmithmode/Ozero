package ru.ozero.desktop

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.singboxfmt.PortableProfileJson
import ru.ozero.singboxfmt.VLESSBean

class AndroidSingboxPolicyTransferTest {
    @Test
    fun `portable policy references are mapped to imported groups and profiles`() {
        val bean = VLESSBean().apply {
            serverAddress = "example.test"
            serverPort = 443
            uuid = "00000000-0000-4000-8000-000000000000"
            encryption = "none"
            security = "tls"
        }
        val row = JSONObject().put("id", 7).put("name", "DE").put("profile", PortableProfileJson.encode(bean))
        val group = JSONObject().put("id", 42).put("name", "Group").put("url", "")
            .put("builtIn", false).put("autoUpdate", false).put("whenConnected", false)
            .put("delay", 60).put("profiles", JSONArray().put(row))
        val root = JSONObject().put("groups", JSONArray().put(group)).put("chain", JSONArray())
            .put("selected", 7).put("autoGroup", 42).put("pinnedProfile", 7)
            .put("autoExcludedCountries", JSONObject().put("42", JSONArray().put("DE")))
            .put("byeDpiUpstream", true)
        val restored = AndroidSingboxBackup.parse(root)
        val prefs = restored.preferences(DesktopUserPreferences())
        val mapped = restored.groups.single()
        assertEquals(mapped.id, prefs.singboxAutoGroupId)
        assertEquals(mapped.profiles.single().id, prefs.singboxPinnedProfileId)
        assertEquals(mapOf(mapped.id to setOf("DE")), prefs.singboxExcludedCountriesByGroup)
        assertEquals(true, prefs.desktopProxyChainEnabled)
    }
}
