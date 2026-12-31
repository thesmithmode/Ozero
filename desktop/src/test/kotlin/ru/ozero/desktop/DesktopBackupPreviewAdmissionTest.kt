package ru.ozero.desktop

import java.nio.file.Files
import javax.swing.SwingUtilities
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopBackupArchive
import ru.ozero.desktop.settings.DesktopBackupData
import ru.ozero.desktop.settings.DesktopByeDpiHostsMode
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.DesktopUserPreferences

internal class DesktopBackupPreviewAdmissionTest : MainDesktopActionFixture() {
    @Test
    fun `confirmation revalidates work started while the category picker is open and permits retry`() {
        val original =
            DesktopByeDpiSettings(hostsMode = DesktopByeDpiHostsMode.BLACKLIST, hosts = listOf("local.example"))
        val restored = original.copy(hosts = listOf("archived.example"))
        val input = home.resolve("import.ozbk")
        val categories = setOf(BackupCategory.BYEDPI)
        val password = MAIN_BACKUP_PASSWORD.toCharArray()
        try {
            DesktopBackupArchive.write(
                input,
                DesktopBackupData(
                    DesktopUserPreferences(), emptyList(), categories = categories, byeDpiSettings = restored,
                ),
                password,
            )
        } finally {
            password.fill('\u0000')
        }
        val archiveBefore = Files.readAllBytes(input)
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "en", ipv6Enabled = true)
            preferencesStore.save(userPreferences)
            byeDpiSettingsStore.save(original)
            val preferencesBefore = checkNotNull(preferencesStore.snapshot())
            ui = DesktopAppUiOverrides()
            val dialogs = MainBackupTestDialogs(input)
            backupDialogLauncher = dialogs
            var preview: DesktopBackupPreview? = null
            SwingUtilities.invokeAndWait { previewDesktopBackup { preview = it } }
            awaitUi { !desktopBackupBusy && preview != null }
            assertEquals(categories, checkNotNull(preview).available)

            SwingUtilities.invokeAndWait {
                gfVpnAutoRefreshPending = true
                checkNotNull(preview).confirm(categories)
            }
            assertEquals(DesktopStrings.get("desktop_backup_wait_operations", "en"), desktopBackupMessage)
            assertFalse(desktopBackupBusy)
            assertFalse(desktopBackupRestoring)
            assertTrue(gfVpnAutoRefreshPending)
            assertEquals(original, byeDpiSettingsStore.load())
            assertArrayEquals(preferencesBefore, preferencesStore.snapshot())
            assertTrue(dialogs.passwords.single().all { it == '\u0000' })

            SwingUtilities.invokeAndWait {
                gfVpnAutoRefreshPending = false
                preview = null
                previewDesktopBackup { preview = it }
            }
            awaitUi { !desktopBackupBusy && preview != null }
            SwingUtilities.invokeAndWait { checkNotNull(preview).confirm(categories) }
            awaitUi { !desktopBackupBusy && desktopBackupMessage != null }
            assertEquals(restored, byeDpiSettingsStore.load())
            assertArrayEquals(preferencesBefore, preferencesStore.snapshot())
            assertArrayEquals(archiveBefore, Files.readAllBytes(input))
            assertTrue(dialogs.passwords.size == 2 && dialogs.passwords.all { value -> value.all { it == '\u0000' } })
            assertFalse(desktopBackupRestoring)
        }
    }
}
