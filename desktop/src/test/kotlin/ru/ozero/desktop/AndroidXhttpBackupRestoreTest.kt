package ru.ozero.desktop

import java.nio.file.Files
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.corebackup.contract.androidModernBackupJson
import ru.ozero.corebackup.contract.androidXhttpBackupJson
import ru.ozero.corebackup.AppBackupData
import ru.ozero.corebackup.AppBackupSerializer
import ru.ozero.corebackup.BackupSettings
import ru.ozero.corebackup.BackupSingbox
import ru.ozero.corebackup.BackupUrnetwork
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopBackupData
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences

internal class AndroidXhttpBackupRestoreTest : MainOrchestrationFixture() {
    @Test
    fun `selected xhttp group survives android archive restore and disk reload`() {
        val archive = home.resolve("android.ozrb")
        Files.write(archive, androidArchive())
        val existing = DesktopBackupData(DesktopUserPreferences(), emptyList())
        val backup = AndroidConnectionBackup.read(archive, existing, setOf(BackupCategory.CORE)).data

        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            val prepared = state.restoreDesktopBackup(backup, setOf(BackupCategory.CORE), onboardingImport = false)
            state.applyDesktopRestore(prepared)
        }

        val group = DesktopSubscriptionStore().load().single()
        val profile = group.profiles.single()
        val preferences = DesktopPreferencesStore().load()
        assertEquals("Group", group.name)
        assertEquals("https://sub.example/list", group.url)
        assertEquals(group.id, preferences.singboxAutoGroupId)
        assertEquals("sb-${profile.id}", preferences.singboxSelectionId)
        assertEquals(profile.id, preferences.singboxPinnedProfileId)
        val bean = requireNotNull(profile.importedXhttpBean())
        assertEquals("splithttp", bean.type)
        assertEquals("packet-up", bean.splithttpMode)
        assertEquals("front.example", bean.host)
        assertEquals("/r?x=1", bean.path)
        assertEquals("""{"noSSEHeader":true}""", bean.splithttpExtra)
        assertEquals("reality", bean.security)
        assertEquals("sni.example", bean.sni)
        assertEquals("firefox", bean.realityFingerprint)
        assertEquals("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", bean.realityPublicKey)
        assertEquals("ab", bean.realityShortId)
    }

    @Test
    fun `modern android profiles survive archive restore and disk reload`() {
        val archive = home.resolve("android-modern.ozrb")
        Files.write(archive, androidArchive(androidModernBackupJson()))
        val existing = DesktopBackupData(DesktopUserPreferences(), emptyList())
        val backup = AndroidConnectionBackup.read(archive, existing, setOf(BackupCategory.CORE)).data
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            val prepared = state.restoreDesktopBackup(backup, setOf(BackupCategory.CORE), onboardingImport = false)
            state.applyDesktopRestore(prepared)
        }

        val group = DesktopSubscriptionStore().load().single()
        val preferences = DesktopPreferencesStore().load()
        assertEquals("Group", group.name)
        assertEquals("https://sub.example/list", group.url)
        assertEquals(false, group.autoUpdate)
        assertEquals(60, group.autoUpdateDelayMinutes)
        val profiles = group.profiles.associateBy { it.name }
        assertEquals(setOf("HY", "TUIC", "AnyTLS"), profiles.keys)
        val selected = requireNotNull(profiles["TUIC"])
        assertEquals(group.id, preferences.singboxAutoGroupId)
        assertEquals("sb-${selected.id}", preferences.singboxSelectionId)
        assertEquals(selected.id, preferences.singboxPinnedProfileId)
        fun outbound(name: String, type: String): JSONObject {
            val outbounds = JSONObject(requireNotNull(profiles[name]).profileJson).getJSONArray("outbounds")
            return (0 until outbounds.length()).map(outbounds::getJSONObject).single { it.optString("type") == type }
        }
        val hy = outbound("HY", "hysteria2")
        assertEquals("hy.example", hy.getString("server"))
        assertEquals(443, hy.getInt("server_port"))
        assertEquals("hy-secret", hy.getString("password"))
        assertEquals(12, hy.getInt("up_mbps"))
        assertEquals("salamander", hy.getJSONObject("obfs").getString("type"))
        assertEquals("mask", hy.getJSONObject("obfs").getString("password"))
        val tuic = outbound("TUIC", "tuic")
        assertEquals("tuic.example", tuic.getString("server"))
        assertEquals(8443, tuic.getInt("server_port"))
        assertEquals("tuic-secret", tuic.getString("password"))
        assertEquals("12345678-1234-1234-1234-123456789abc", tuic.getString("uuid"))
        assertEquals("bbr", tuic.getString("congestion_control"))
        assertEquals("quic", tuic.getString("udp_relay_mode"))
        val any = outbound("AnyTLS", "anytls")
        assertEquals("any.example", any.getString("server"))
        assertEquals(443, any.getInt("server_port"))
        assertEquals("any-secret", any.getString("password"))
        assertEquals("45s", any.getString("idle_session_timeout"))
        assertEquals(2, any.getInt("min_idle_session"))
        listOf(hy, tuic, any).forEachIndexed { index, node ->
            val tls = node.getJSONObject("tls")
            assertEquals("cert.example", tls.getString("server_name"))
            assertEquals(if (index == 2) "h2" else "h3", tls.getJSONArray("alpn").getString(0))
        }
    }

    private fun androidArchive(singbox: JSONObject = androidXhttpBackupJson()): ByteArray {
        return AppBackupSerializer.serializeEncrypted(
            AppBackupData(
                exportedAt = "2026-12-24T00:00:00Z",
                settings = BackupSettings(null, null, null, null, null, null, null, null, null, null, null, null),
                urnetwork = BackupUrnetwork(),
                warpSlots = emptyList(),
                splitRules = emptyList(),
                singbox = BackupSingbox(singbox.toString()),
            ),
        )
    }
}
