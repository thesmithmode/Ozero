package ru.ozero.desktop

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopBackupArchive
import ru.ozero.desktop.settings.DesktopBackupData
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.singboxconfig.EnterpriseVpnConfig
import ru.ozero.singboxfmt.AbstractBean
import ru.ozero.singboxfmt.EnterpriseVpnBean
import ru.ozero.singboxfmt.LocalProxyBean
import ru.ozero.singboxfmt.PortableProfileJson

class AndroidManualProfileBackupTest {
    private fun profiles(): List<Pair<AbstractBean, String>> {
        val tor = LocalProxyBean().apply {
            protocol = "tor"
            serverPort = 9050
        }
        val psiphon = LocalProxyBean().apply {
            protocol = "psiphon"
            propagationChannelId = "channel"
            sponsorId = "sponsor"
            targetServerEntry = "ab".repeat(16)
            egressRegion = "US"
        }
        val vpns = listOf("openconnect", "ikev2").map { type ->
            EnterpriseVpnBean().apply {
                protocol = type
                name = "Office"
                serverAddress = "8.8.8.8"
                serverPort = if (type == "ikev2") 500 else 443
                serverName = "vpn.example.org"
                username = "fixture-user"
                password = "fixture-password"
                healthCheckUrl = "https://health.example.org/generate_204"
            }
        }
        return listOf(tor to tor.toJson(), psiphon to psiphon.toJson()) +
            vpns.map { it to EnterpriseVpnConfig.profile(it) }
    }

    @Test
    fun `Android manual profiles restore as standalone and local group entries`() {
        profiles().forEachIndexed { index, (bean, expected) ->
            val portable = PortableProfileJson.encode(bean)
            val standalone = AndroidSingboxBackup.parse(
                JSONObject().put("groups", JSONArray()).put("chain", JSONArray()).put("standalone", portable),
            )
            assertEquals(JSONObject(expected).toString(), JSONObject(standalone.localProfile!!.sourceJson).toString())
            assertTrue(standalone.localProfile!!.manualOnly)
            val row = JSONObject().put("id", index + 1).put("name", "Manual").put("profile", portable)
            val group = JSONObject().put("name", "Local").put("url", "").put("autoUpdate", false)
                .put("whenConnected", false).put("delay", 60).put("profiles", JSONArray().put(row))
            val restored = AndroidSingboxBackup.parse(
                JSONObject().put("groups", JSONArray().put(group)).put("chain", JSONArray())
                    .put("selected", index + 1),
            )
            assertEquals(JSONObject(expected).toString(), JSONObject(restored.selectedProfile!!.sourceJson).toString())
            assertEquals(1, restored.groups.single().profiles.size)
        }
    }

    @Test
    fun `Android subscription cannot carry manual profiles`() {
        profiles().forEach { (bean, _) ->
            val row = JSONObject().put("id", 1).put("name", "Manual")
                .put("profile", PortableProfileJson.encode(bean))
            val group = JSONObject().put("name", "Remote").put("url", "https://subscription.example/profile")
                .put("autoUpdate", false).put("whenConnected", false).put("delay", 60)
                .put("profiles", JSONArray().put(row))
            assertThrows(IllegalArgumentException::class.java) {
                AndroidSingboxBackup.parse(JSONObject().put("groups", JSONArray().put(group)).put("chain", JSONArray()))
            }
        }
    }

    @Test
    fun `desktop full and partial archives preserve only selected manual profiles`() {
        val password = "correct horse battery staple".toCharArray()
        profiles().forEach { (bean, profile) ->
            val row = JSONObject().put("id", 1).put("name", "Manual")
                .put("profile", PortableProfileJson.encode(bean))
            val group = JSONObject().put("name", "Local").put("url", "").put("autoUpdate", false)
                .put("whenConnected", false).put("delay", 60).put("profiles", JSONArray().put(row))
            val groups = AndroidSingboxBackup.parse(
                JSONObject().put("groups", JSONArray().put(group)).put("chain", JSONArray()),
            ).groups
            val source = DesktopBackupData(
                preferences = DesktopUserPreferences(),
                warpProfiles = emptyList(),
                localSingboxProfileJson = profile,
                subscriptionGroups = groups,
            )
            for (categories in listOf(BackupCategory.standard, setOf(BackupCategory.CORE))) {
                val archive = DesktopBackupArchive.encrypt(source.copy(categories = categories), password)
                assertFalse(archive.toString(Charsets.ISO_8859_1).contains("fixture-password"))
                val restored = DesktopBackupArchive.decrypt(archive, password)
                assertEquals(JSONObject(profile).toString(), JSONObject(restored.localSingboxProfileJson!!).toString())
                assertEquals(groups, restored.subscriptionGroups)
                assertFalse(restored.toString().contains("fixture-password"))
            }
            val excluded = source.copy(categories = setOf(BackupCategory.BYEDPI))
            val restored = DesktopBackupArchive.decrypt(DesktopBackupArchive.encrypt(excluded, password), password)
            assertNull(restored.localSingboxProfileJson)
            assertTrue(restored.subscriptionGroups.isEmpty())
        }
    }
}
