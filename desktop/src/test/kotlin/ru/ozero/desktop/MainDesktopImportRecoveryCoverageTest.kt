package ru.ozero.desktop

import java.io.File
import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

internal class MainDesktopImportRecoveryCoverageTest : MainDesktopActionFixture() {
    @Test
    fun `warp import reports invalid oversized and unreadable files without replacing the catalog`() {
        val existing = localWarpSlot("Existing")
        with(desktop) {
            warpProfiles = listOf(existing)
            warpProfileStore.save(warpProfiles)
            ui = DesktopAppUiOverrides(chooseWarpProfileFile = { home.resolve("profile.conf").toFile() })
        }
        val cases = listOf<Pair<String, () -> DesktopWarpProfileResult>>(
            "Не удалось разобрать WARP .conf. Проверьте файл и попробуйте снова." to {
                DesktopWarpProfileResult.InvalidProfile
            },
            "Файл WARP .conf превышает допустимый размер." to { DesktopWarpProfileResult.TooLarge },
            DesktopStrings.get(
                "desktop_warp_unsupported_peer",
                DesktopStrings.resolveTag(desktop.userPreferences.languageTag),
            ) to {
                DesktopWarpProfileResult.UnsupportedPeerConfiguration
            },
            "WARP .conf должен быть в кодировке UTF-8." to { throw CharacterCodingException() },
            "Не удалось прочитать WARP .conf." to { throw IOException("unreadable") },
        )
        for ((message, read) in cases) {
            desktop.startWarpProfileImport { read() }
            awaitUi { warpProfileImportJob?.isCompleted == true && warpProfileError == message }
            assertEquals(listOf(existing.id), desktop.warpProfiles.map { it.id })
            assertEquals(listOf(existing.id), desktop.warpProfileStore.load().map { it.id })
            assertEquals(existing.id, desktop.selectedWarpProfileId)
        }
    }

    @Test
    fun `warp import rejects unavailable catalog and rechecks session after the picker`() {
        var picks = 0
        with(desktop) {
            val idle = warpConnectionSnapshot
            ui = DesktopAppUiOverrides(chooseWarpProfileFile = {
                picks++
                warpConnectionSnapshot = idle.copy(sessionPresent = true)
                home.resolve("profile.conf").toFile()
            })
            warpProfileStoreAvailable = false
            startWarpProfileImport { error("Unavailable catalog must not be read") }
            assertEquals(0, picks)
            warpProfileStoreAvailable = true
            warpRegistrationInProgress = true
            startWarpProfileImport { error("Registration must finish first") }
            assertEquals(0, picks)
            warpRegistrationInProgress = false
            startWarpProfileImport { error("Session started during picker") }
            assertEquals(1, picks)
            assertNull(warpProfileImportJob)
            assertEquals("Дождитесь завершения операции и отключите WARP перед импортом профиля.", warpProfileError)
            startWarpProfileImport { error("Busy import must not read the file") }
            assertEquals(1, picks)
            warpConnectionSnapshot = idle
            ui = DesktopAppUiOverrides(chooseWarpProfileFile = { home.resolve("profile.txt").toFile() })
            startWarpProfileImport { error("Wrong extension must not be read") }
            assertEquals("Выберите файл WARP с расширением .conf.", warpProfileError)
            assertTrue(warpProfiles.isEmpty())
        }
    }

    @Test
    fun `unreadable subscription data cannot overwrite an existing core backup`() {
        val state = desktop
        assertTrue(state.subscriptionStoreAvailable)
        val path = DesktopPaths.current.subscriptions()
        Files.createDirectories(path.parent)
        Files.writeString(path, "{broken")
        val destination = home.resolve("existing.backup")
        Files.writeString(destination, "previous")
        val password = "secret".toCharArray()
        with(state) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean): File {
                    assertTrue(save)
                    return destination.toFile()
                }

                override fun requestPassword(confirm: Boolean): CharArray {
                    assertTrue(confirm)
                    return password
                }
            }
            exportDesktopBackup(setOf(BackupCategory.CORE))
        }
        awaitUi { !desktopBackupBusy && desktopBackupMessage != null }
        assertEquals("Не удалось прочитать подписки, поэтому резервная копия не создана.", desktop.desktopBackupMessage)
        assertEquals("previous", Files.readString(destination))
        assertEquals("{broken", Files.readString(path))
        assertTrue(password.all { it == '\u0000' })
    }

    @Test
    fun `unreadable startup subscriptions prevent opening the export dialog`() {
        val path = DesktopPaths.current.subscriptions()
        Files.createDirectories(path.parent)
        Files.writeString(path, "{broken")
        val destination = home.resolve("existing.backup")
        Files.writeString(destination, "previous")
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            assertFalse(subscriptionStoreAvailable)
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean): File = error("Export must be blocked before the dialog")

                override fun requestPassword(confirm: Boolean): CharArray = error("Export must not request a password")
            }
            exportDesktopBackup(setOf(BackupCategory.CORE))
            assertEquals("Не удалось прочитать подписки, поэтому резервная копия не создана.", desktopBackupMessage)
            assertFalse(desktopBackupBusy)
        }
        assertEquals("previous", Files.readString(destination))
        assertEquals("{broken", Files.readString(path))
    }

    @Test
    fun `backup import guards observed operations before opening a dialog`() {
        var picks = 0
        with(desktop) {
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean): File? {
                    picks++
                    return null
                }

                override fun requestPassword(confirm: Boolean): CharArray? = error("No file selected")
            }
            val idle = connectionSnapshot
            val proxyIdle = proxyConnectionSnapshot
            for (busy in listOf(
                idle.copy(state = State.STARTING),
                idle.copy(operationPending = true),
                idle.copy(disconnecting = true),
            )) {
                connectionSnapshot = busy
                assertTrue(backupImportBlocked)
                assertTrue(cachedSingboxSelectionBlocked(includeLive = false))
                importDesktopBackupCategories(setOf(BackupCategory.CORE))
                assertEquals(0, picks)
                assertFalse(desktopBackupRestoring)
            }
            connectionSnapshot = idle
            proxyConnectionSnapshot = proxyIdle.copy(disconnecting = true)
            assertTrue(backupImportBlocked)
            assertTrue(cachedSingboxSelectionBlocked(includeLive = false))
            importDesktopBackupCategories(setOf(BackupCategory.CORE))
            assertEquals(0, picks)
            proxyConnectionSnapshot = proxyIdle
            refreshingSubscriptionId = "refresh"
            assertTrue(backupImportBlocked)
            assertFalse(cachedSingboxSelectionBlocked(includeLive = false))
            refreshingSubscriptionId = null
            importDesktopBackupCategories(emptySet())
            assertEquals(0, picks)
            importDesktopBackupCategories(setOf(BackupCategory.CORE))
            assertEquals(1, picks)
        }
    }
}
