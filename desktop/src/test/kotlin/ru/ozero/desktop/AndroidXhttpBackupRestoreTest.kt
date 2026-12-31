package ru.ozero.desktop

import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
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

    private fun androidArchive(): ByteArray {
        return AppBackupSerializer.serializeEncrypted(
            AppBackupData(
                exportedAt = "2026-12-24T00:00:00Z",
                settings = BackupSettings(null, null, null, null, null, null, null, null, null, null, null, null),
                urnetwork = BackupUrnetwork(),
                warpSlots = emptyList(),
                splitRules = emptyList(),
                singbox = BackupSingbox(androidXhttpBackupJson().toString()),
            ),
        )
    }
}
