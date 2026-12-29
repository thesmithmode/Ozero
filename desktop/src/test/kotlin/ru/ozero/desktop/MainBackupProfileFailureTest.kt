package ru.ozero.desktop

import java.io.File
import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopPaths

internal class MainBackupProfileFailureTest : MainDesktopActionFixture() {
    @Test
    fun `damaged local profile blocks core export but unrelated export can be cancelled`() {
        val file = DesktopPaths.current.singboxProfile()
        Files.createDirectories(file.parent)
        Files.writeString(file, "{broken")
        var dialogs = 0
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean): File? {
                    dialogs++
                    return null
                }

                override fun requestPassword(confirm: Boolean): CharArray? = error("Unexpected password dialog")
            }
            exportDesktopBackup(setOf(BackupCategory.CORE))
            assertEquals("Не удалось прочитать сохранённый профиль sing-box.", desktopBackupMessage)
            assertEquals(0, dialogs)
            assertFalse(desktopBackupBusy)

            desktopBackupMessage = null
            exportDesktopBackup(setOf(BackupCategory.MASQUE))
            assertEquals(1, dialogs)
            assertEquals(null, desktopBackupMessage)
            assertFalse(desktopBackupBusy)
        }
    }
}
