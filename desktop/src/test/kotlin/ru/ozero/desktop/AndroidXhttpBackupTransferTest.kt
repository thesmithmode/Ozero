package ru.ozero.desktop

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.corebackup.contract.androidXhttpBackupJson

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
