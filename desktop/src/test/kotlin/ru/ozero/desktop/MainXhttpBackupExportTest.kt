package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopBackupArchive
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSingboxProfileStore
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.singboxfmt.V2RayFmt

@OptIn(ExperimentalTestApi::class)
internal class MainXhttpBackupExportTest : MainOrchestrationFixture() {
    @Test
    fun `export and restore selected xhttp preserve a separately saved local profile`() {
        val bean = V2RayFmt.parseVLESS(
            "vless://b831381d-6324-4d53-ad4f-8cda48b30811@node.example:443?type=xhttp&security=tls",
        )
        val profile = DesktopSubscriptionProfile.importedXhttp("group", "Node", bean)
        val group = DesktopSubscriptionGroup(
            "group", "Group", "https://example.test/sub", autoUpdate = false, profiles = listOf(profile),
        )
        val selection = "sb-${profile.id}"
        val local = cachedSource("Local").profiles.first().profileJson
        val store = DesktopSingboxProfileStore()
        store.save(SingboxDesktopProfile.parse(local))
        DesktopSubscriptionStore().save(listOf(group))
        DesktopPreferencesStore().save(
            DesktopUserPreferences(
                manualEngineId = "SINGBOX", lastEngineId = "singbox", selectedServerId = selection,
                singboxSelectionId = selection, singboxAutoSelect = false,
            ),
        )
        val target = home.resolve("xhttp-export.ozbk")
        app(
            SettingsDestination.Backup,
            DesktopAppTestFixture(home, backupDialogLauncher = MainBackupTestDialogs(target)),
        ) {
            confirmBackupExport()
            awaitMessage("Зашифрованная резервная копия сохранена.")
        }
        val backup = DesktopBackupArchive.read(target, MAIN_BACKUP_PASSWORD.toCharArray())
        assertNull(backup.singboxProfileJson)
        assertEquals(local, backup.localSingboxProfileJson)
        assertFalse(backup.subscriptionGroups.single().autoUpdate)
        assertEquals(profile, backup.subscriptionGroups.single().profiles.single())
        store.save(null)
        app(
            SettingsDestination.Backup,
            DesktopAppTestFixture(home, backupDialogLauncher = MainBackupTestDialogs(target)),
        ) {
            confirmBackupImport()
            awaitMessage(MAIN_BACKUP_RESTORED)
        }
        assertEquals(local, store.load()?.sourceJson)
        assertEquals(selection, DesktopPreferencesStore().load().singboxSelectionId)
    }
}
