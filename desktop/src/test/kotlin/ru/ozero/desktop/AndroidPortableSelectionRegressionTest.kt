package ru.ozero.desktop

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.corebackup.BackupCipher
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopBackupData
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.singboxfmt.PortableProfileJson
import ru.ozero.singboxfmt.VLESSBean
import java.util.UUID

internal class AndroidPortableSelectionRegressionTest {
    @Test
    fun `standalone selection replaces cached selection while preserving unrelated desktop preferences`() {
        val base = DesktopUserPreferences(
            lastEngineId = "WARP",
            selectedServerId = "old-selection",
            singboxAutoSelect = true,
            singboxChainProfileIds = listOf("old-chain"),
            languageTag = "en",
        )
        val standalone = profile(17)
        val data = AndroidSingboxBackup.parse(
            subscription(listOf(group("New", "", listOf(row(20)))), emptyList())
                .put("standalone", standalone),
        )
        val selected = checkNotNull(data.selectedProfile)
        assertEquals(selected.sourceJson, data.localProfile?.sourceJson)
        assertEquals("node-17.example", server(selected.sourceJson))
        assertEquals(
            base.copy(
                singboxSelectionId = selected.desktopSelectionId(),
                singboxAutoSelect = false,
                singboxChainProfileIds = emptyList(),
            ),
            data.preferences(base),
        )
        assertEquals("New", data.groups.single().name)
    }

    @Test
    fun `duplicate cached profiles keep first display row and remap selected alias to the retained row`() {
        val same = profile(10)
        val restored = AndroidSingboxBackup.parse(
            subscription(
                listOf(
                    group("Remote", "https://subscription.example/list", listOf(row(1, same), row(2, same))),
                    group("Local", "", listOf(row(3))),
                ),
                listOf(3),
            ).put("selected", 2),
        )
        val (remote, local) = restored.groups
        val retained = remote.profiles.single()
        assertEquals("Profile 1", retained.name)
        assertEquals(2, remote.serverCount)
        assertEquals(1, restored.omittedProfiles)
        assertEquals(retained.profileJson, restored.selectedProfile?.sourceJson)
        val prefs = restored.preferences(DesktopUserPreferences())
        assertEquals("sb-${retained.id}", prefs.singboxSelectionId)
        assertEquals(listOf(local.profiles.single().id), prefs.singboxChainProfileIds)
        assertTrue(remote.autoUpdate)
        assertFalse(local.autoUpdate)
        assertFalse(restored.pausedConnectedOnlyRefresh)
    }

    @Test
    fun `empty selection clears Android profile and auto preferences without losing group ordering`() {
        val base = DesktopUserPreferences(
            lastEngineId = SINGBOX_ENGINE_ID,
            selectedServerId = "old-selection",
            singboxAutoSelect = true,
            singboxChainProfileIds = listOf("old-chain"),
            languageTag = "en",
        )
        val restored = AndroidSingboxBackup.parse(
            subscription(
                listOf(
                    group("Z first", "https://subscription.example/one", listOf(row(8)), delay = 1),
                    group("A second", "https://subscription.example/two", listOf(row(9)), delay = Int.MAX_VALUE),
                ),
                emptyList(),
            ),
        )
        assertEquals(listOf("Z first", "A second"), restored.groups.map { it.name })
        assertEquals(listOf(0, 1), restored.groups.map { it.userOrder })
        assertEquals(
            listOf(DesktopSubscriptionStore.MIN_UPDATE_MINUTES, DesktopSubscriptionStore.MAX_UPDATE_MINUTES),
            restored.groups.map { it.autoUpdateDelayMinutes },
        )
        assertNull(restored.localProfile)
        assertNull(restored.selectedProfile)
        assertEquals(
            base.copy(singboxSelectionId = null, singboxAutoSelect = false, singboxChainProfileIds = emptyList()),
            restored.preferences(base),
        )
    }

    @Test
    fun `imported groups discard policy references to old desktop groups`() {
        val base = DesktopUserPreferences(
            lastEngineId = "warp",
            selectedServerId = "warp-profile-existing",
            singboxAutoGroupId = "old-group",
            singboxPinnedProfileId = "old-profile",
            singboxExcludedCountriesByGroup = mapOf("old-group" to setOf("US")),
        )
        val imported = AndroidSingboxBackup.parse(
            subscription(listOf(group("New", "", listOf(row(1)))), emptyList()).put("selected", -1),
        ).preferences(base)
        assertEquals("warp", imported.lastEngineId)
        assertEquals("warp-profile-existing", imported.selectedServerId)
        assertNull(imported.singboxAutoGroupId)
        assertNull(imported.singboxPinnedProfileId)
        assertTrue(imported.singboxExcludedCountriesByGroup.isEmpty())
    }

    @Test
    fun `Sing-box-only legacy archive keeps unrelated desktop connection configuration`() {
        val base = DesktopUserPreferences(
            languageTag = "en",
            operaRegion = "AS",
            operaSelection = "FIRST",
            operaServerAddress = "node.example,192.0.2.5:443",
        )
        val existing = DesktopBackupData(base, emptyList(), fptnToken = "previous-token")
        val root = JSONObject().put("version", 1).put(
            "singbox",
            subscription(listOf(group("Local", "", listOf(row(4)))), listOf(4)).put("selected", -1),
        )
        val transfer = AndroidConnectionBackup.decode(
            BackupCipher.encrypt(root.toString().toByteArray()),
            existing,
            setOf(BackupCategory.CORE),
        )
        val data = transfer.data
        assertEquals(setOf(BackupCategory.CORE), data.categories)
        assertEquals(existing.fptnToken, data.fptnToken)
        assertFalse(data.containsFptnTokenSection)
        assertTrue(data.containsSubscriptionSection)
        val remembered = data.subscriptionGroups.single().profiles.single()
        assertEquals(listOf(remembered.id), data.preferences.singboxChainProfileIds)
        assertTrue(data.preferences.singboxAutoSelect)
        assertNull(data.singboxProfileJson)
        assertNull(data.localSingboxProfileJson)
        assertEquals(base.operaRegion, data.preferences.operaRegion)
        assertEquals(base.operaServerAddress, data.preferences.operaServerAddress)
        assertEquals(base.languageTag, data.preferences.languageTag)
    }

    private fun subscription(groups: List<JSONObject>, chain: List<Int>) =
        JSONObject().put("groups", JSONArray(groups)).put("chain", JSONArray(chain))

    private fun group(name: String, url: String, rows: List<JSONObject>, delay: Int = 60) =
        JSONObject().put("name", name).put("url", url).put("builtIn", false).put("autoUpdate", true)
            .put("whenConnected", false).put("delay", delay).put("profiles", JSONArray(rows))

    private fun row(id: Int, bean: JSONObject = profile(id)) =
        JSONObject().put("id", id).put("name", "Profile $id").put("profile", bean)

    private fun profile(id: Int) = PortableProfileJson.encode(
        VLESSBean().apply {
            serverAddress = "node-$id.example"
            serverPort = 443
            uuid = UUID(0, id.toLong()).toString()
            encryption = "none"
            security = "tls"
        },
    )

    private fun server(profile: String): String = JSONObject(profile)
        .getJSONArray("outbounds").getJSONObject(0).getString("server")
}
