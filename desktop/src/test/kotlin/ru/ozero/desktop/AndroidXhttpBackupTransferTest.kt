package ru.ozero.desktop

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.singboxfmt.PortableProfileJson
import ru.ozero.singboxfmt.V2RayFmt

class AndroidXhttpBackupTransferTest {
    @Test
    fun `missing android pin remains an unavailable desktop selection and conflicting markers fail`() {
        val root = androidXhttpBackupJson().apply {
            remove("selected")
            remove("pinnedProfile")
            put("missingPinnedProfile", true)
        }
        val restored = AndroidSingboxBackup.parse(root)
        val preferences = restored.preferences(DesktopUserPreferences())
        assertEquals(false, preferences.singboxAutoSelect)
        assertEquals("sb-${preferences.singboxPinnedProfileId}", preferences.singboxSelectionId)
        assertEquals(false, restored.groups.flatMap { it.profiles }.any { it.id == preferences.singboxPinnedProfileId })
        assertEquals(null, restored.selectedProfile)
        for (change in listOf<(JSONObject) -> Unit>(
            { it.put("missingPinnedProfile", false) },
            { it.put("missingPinnedProfile", "true") },
            { it.put("selected", -1) },
            { it.put("selected", 7).put("pinnedProfile", 7) },
            { it.put("pinnedProfile", 7) },
            { it.put("standalone", JSONObject()) },
        )) {
            val invalid = JSONObject(root.toString())
            change(invalid)
            assertThrows(IllegalArgumentException::class.java) { AndroidSingboxBackup.parse(invalid) }
        }
    }

    @Test
    fun `android backup clears device TLS exception before restoring xhttp`() {
        for (transport in listOf("xhttp", "splithttp")) {
            val root = androidXhttpBackupJson()
            val values = root.getJSONArray("groups").getJSONObject(0).getJSONArray("profiles")
                .getJSONObject(0).getJSONObject("profile").getJSONObject("values")
            values.put("type", transport).put("allowInsecure", true)

            val profile = AndroidSingboxBackup.parse(root).groups.single().profiles.single()
            val bean = requireNotNull(profile.importedXhttpBean())
            assertEquals(false, bean.allowInsecure)
            assertEquals("reality", bean.security)
            assertEquals("packet-up", bean.splithttpMode)
        }
    }

    @Test
    fun `android backup restores xhttp reality and its group on desktop`() {
        val root = androidXhttpBackupJson().put("selected", -1).apply { remove("pinnedProfile") }

        val restored = AndroidSingboxBackup.parse(root)
        val restoredGroup = restored.groups.single()
        val restoredBean = requireNotNull(restoredGroup.profiles.single().importedXhttpBean())
        assertEquals(restoredGroup.id, restored.preferences(DesktopUserPreferences()).singboxAutoGroupId)
        assertEquals("splithttp", restoredBean.type)
        assertEquals("packet-up", restoredBean.splithttpMode)
        assertEquals("front.example", restoredBean.host)
        assertEquals("/r?x=1", restoredBean.path)
        assertEquals("""{"noSSEHeader":true}""", restoredBean.splithttpExtra)
        assertEquals("reality", restoredBean.security)
        assertEquals("sni.example", restoredBean.sni)
        assertEquals("firefox", restoredBean.realityFingerprint)
        assertEquals("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", restoredBean.realityPublicKey)
        assertEquals("ab", restoredBean.realityShortId)
        assertEquals(false, restoredBean.allowInsecure)
        root.put("selected", 7).put("pinnedProfile", 7)
        val selected = AndroidSingboxBackup.parse(root)
        val selectedProfile = selected.groups.single().profiles.single()
        val preferences = selected.preferences(DesktopUserPreferences())
        assertEquals("sb-${selectedProfile.id}", preferences.singboxSelectionId)
        assertEquals(selectedProfile.id, preferences.singboxPinnedProfileId)
        root.getJSONArray("groups").getJSONObject(0).getJSONArray("profiles").getJSONObject(0)
            .getJSONObject("profile").getJSONObject("values").put("splithttpMode", "unsupported")
        assertThrows(IllegalArgumentException::class.java) { AndroidSingboxBackup.parse(root) }
    }
}

internal fun androidXhttpBackupJson(): JSONObject {
    val bean = V2RayFmt.parseVLESS(
        "vless://00000000-0000-4000-8000-000000000000@node.example:443" +
            "?type=xhttp&mode=packet-up&host=front.example&path=%2Fr%3Fx%3D1" +
            "&extra=%7B%22noSSEHeader%22%3Atrue%7D" +
            "&security=reality&sni=sni.example&fp=firefox&pbk=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA&sid=ab",
    )
    val row = JSONObject().put("id", 7).put("name", "Node").put("profile", PortableProfileJson.encode(bean))
    val group = JSONObject().put("id", 42).put("name", "Group").put("url", "https://sub.example/list")
        .put("builtIn", false).put("autoUpdate", false).put("whenConnected", false)
        .put("delay", 60).put("profiles", JSONArray().put(row))
    return JSONObject().put("groups", JSONArray().put(group)).put("chain", JSONArray())
        .put("selected", 7).put("pinnedProfile", 7).put("autoGroup", 42)
}
