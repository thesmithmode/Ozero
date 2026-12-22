package ru.ozero.desktop

import java.io.File
import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.settings.BackupCategory

internal class MainBackupModalRevalidationTest : MainDesktopActionFixture() {
    @ParameterizedTest
    @ValueSource(strings = ["file", "password"])
    fun `restore rechecks operations started while a dialog is open`(during: String) {
        val password = "temporary".toCharArray()
        val target = home.resolve("missing.ozbk")
        val calls = mutableListOf<String>()
        with(desktop) {
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean): File {
                    calls += "file"
                    if (during == "file") refreshingSubscriptionId = "refresh"
                    return target.toFile()
                }

                override fun requestPassword(confirm: Boolean): CharArray {
                    calls += "password"
                    if (during == "password") refreshingSubscriptionId = "refresh"
                    return password
                }
            }
            importDesktopBackup()
            assertEquals(listOf("file", "password"), calls)
            assertEquals("Перед восстановлением завершите все операции VPN и подписок.", desktopBackupMessage)
            assertFalse(desktopBackupBusy)
            assertFalse(desktopBackupRestoring)
            assertEquals("refresh", refreshingSubscriptionId)
            assertArrayEquals(CharArray(password.size), password)
            assertFalse(Files.exists(target))
            refreshingSubscriptionId = null
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean): File? {
                    calls += "retry"
                    return null
                }

                override fun requestPassword(confirm: Boolean): CharArray? = error("Unexpected password")
            }
            importDesktopBackup()
            assertEquals("retry", calls.last())
        }
    }

    @Test
    fun `export cannot take ownership from an operation begun during password entry`() {
        val password = "temporary".toCharArray()
        val target = home.resolve("missing.ozbk")
        with(desktop) {
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean): File {
                    assertTrue(save)
                    return target.toFile()
                }

                override fun requestPassword(confirm: Boolean): CharArray {
                    assertTrue(confirm)
                    desktopBackupBusy = true
                    return password
                }
            }
            exportDesktopBackup(setOf(BackupCategory.BYEDPI))
            assertTrue(desktopBackupBusy)
            assertFalse(desktopBackupRestoring)
            assertArrayEquals(CharArray(password.size), password)
            assertFalse(Files.exists(target))
            desktopBackupBusy = false
        }
    }
}
