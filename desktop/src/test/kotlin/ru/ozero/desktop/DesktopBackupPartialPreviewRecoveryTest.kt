package ru.ozero.desktop

import java.io.File
import java.nio.file.Files
import javax.swing.SwingUtilities
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.corebackup.AppBackupData
import ru.ozero.corebackup.AppBackupSerializer
import ru.ozero.corebackup.BackupSettings
import ru.ozero.corebackup.BackupUrnetwork
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopByeDpiHostsMode
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.settings.DesktopColorMode
import ru.ozero.desktop.settings.DesktopStrings

internal class DesktopBackupPartialPreviewRecoveryTest : MainDesktopActionFixture() {
    @Test
    fun `empty Android preview releases ownership and partial retry restores only the confirmed snapshot`() {
        val input = home.resolve("import.ozb")
        val state = desktop
        val originalFilter =
            DesktopByeDpiSettings(hostsMode = DesktopByeDpiHostsMode.BLACKLIST, hosts = listOf("local.example"))
        state.userPreferences =
            state.userPreferences.copy(languageTag = "en", colorMode = DesktopColorMode.LIGHT, ipv6Enabled = true)
        state.preferencesStore.save(state.userPreferences)
        state.byeDpiSettingsStore.save(originalFilter)
        state.ui = DesktopAppUiOverrides()
        state.backupDialogLauncher = object : DesktopBackupDialogLauncher {
            override fun chooseBackupFile(save: Boolean): File = input.toFile()
            override fun requestPassword(confirm: Boolean): CharArray? = error("Unexpected password dialog")
        }
        val originalPreferences = checkNotNull(state.preferencesStore.snapshot())
        var preview: DesktopBackupPreview? = null
        Files.write(input, archive(null))
        SwingUtilities.invokeAndWait { state.previewDesktopBackup { preview = it } }
        awaitUi { !desktopBackupBusy && desktopBackupMessage != null }
        assertNull(preview)
        assertEquals(DesktopStrings.get("desktop_android_backup_no_connections", "en"), state.desktopBackupMessage)
        assertFalse(state.desktopBackupRestoring)
        assertArrayEquals(originalPreferences, state.preferencesStore.snapshot())
        assertEquals(originalFilter, state.byeDpiSettingsStore.load())

        Files.write(input, archive("imported.example"))
        SwingUtilities.invokeAndWait { state.previewDesktopBackup { preview = it } }
        awaitUi { !desktopBackupBusy && preview != null }
        assertEquals(setOf(BackupCategory.BYEDPI), checkNotNull(preview).available)
        assertEquals(originalFilter, state.byeDpiSettingsStore.load())
        val later = archive("later.example")
        Files.write(input, later)
        SwingUtilities.invokeAndWait { checkNotNull(preview).confirm(setOf(BackupCategory.BYEDPI)) }
        awaitUi { !desktopBackupBusy && desktopBackupMessage != null }
        val expected = originalFilter.copy(hosts = listOf("imported.example"))
        assertEquals(expected, state.byeDpiSettingsStore.load())
        assertEquals(expected, state.byeDpiSettings)
        assertArrayEquals(originalPreferences, state.preferencesStore.snapshot())
        assertArrayEquals(later, Files.readAllBytes(input))
        assertFalse(state.desktopBackupRestoring)
    }

    private fun archive(host: String?): ByteArray = AppBackupSerializer.serializeEncrypted(
        AppBackupData(
            exportedAt = "2026-12-24T00:00:00Z",
            settings = BackupSettings(
                splitMode = null, ipv6Enabled = true, autoStart = null, manualEngine = null,
                bydpiWinningArgs = null, urnetworkEnabled = null, urnetworkJwt = null, customDnsServers = null,
                hostsMode = if (host != null) "BLACKLIST" else null, hostsList = host,
                uiLocaleTag = "fr", appMode = null,
            ),
            urnetwork = BackupUrnetwork(),
            warpSlots = emptyList(),
            splitRules = emptyList(),
        ),
    )
}
