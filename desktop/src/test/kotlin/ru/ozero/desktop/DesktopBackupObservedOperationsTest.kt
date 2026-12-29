package ru.ozero.desktop

import java.io.File
import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopBackupArchive
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

internal class DesktopBackupObservedOperationsTest : MainDesktopActionFixture() {
    @Test
    fun `every observed disconnect prevents restore and settings changes until idle`() {
        with(desktop) {
            val connectionIdle = connectionSnapshot
            val proxyIdle = proxyConnectionSnapshot
            val warpIdle = warpConnectionSnapshot
            val fptnIdle = fptnSnapshot
            val byeDpiIdle = byeDpiState
            val urIdle = urNetworkSnapshot
            var dialogs = 0
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean): File? {
                    dialogs++
                    return null
                }

                override fun requestPassword(confirm: Boolean): CharArray? = error("No file selected")
            }
            val operations = listOf<() -> Unit>(
                { connectionSnapshot = connectionIdle.copy(disconnecting = true) },
                { proxyConnectionSnapshot = proxyIdle.copy(disconnecting = true) },
                { connectionSnapshot = connectionIdle.copy(operationPending = true) },
                { proxyConnectionSnapshot = proxyIdle.copy(operationPending = true) },
                { warpConnectionSnapshot = warpIdle.copy(operationPending = true) },
                { warpConnectionSnapshot = warpIdle.copy(sessionPresent = true) },
                { fptnSnapshot = fptnIdle.copy(operationPending = true) },
                { fptnSnapshot = fptnIdle.copy(state = State.STOPPING) },
                { byeDpiState = State.STOPPING },
                { urNetworkSnapshot = urIdle.copy(state = UrnetworkDesktopConnection.State.STARTING) },
                {
                    urNetworkSnapshot = urIdle.copy(
                        state = UrnetworkDesktopConnection.State.FAILED,
                        cleanupPending = true,
                    )
                },
            )
            for (begin in operations) {
                begin()
                assertTrue(backupImportBlocked)
                assertTrue(settingsChangeBlocked)
                assertTrue(cachedSingboxSelectionBlocked(includeLive = false))
                importDesktopBackupCategories(setOf(BackupCategory.CORE))
                assertEquals(0, dialogs)
                connectionSnapshot = connectionIdle
                proxyConnectionSnapshot = proxyIdle
                warpConnectionSnapshot = warpIdle
                fptnSnapshot = fptnIdle
                byeDpiState = byeDpiIdle
                urNetworkSnapshot = urIdle
            }
            assertFalse(backupImportBlocked)
            assertFalse(settingsChangeBlocked)
            importDesktopBackupCategories(setOf(BackupCategory.CORE))
            assertEquals(1, dialogs)
        }
    }

    @Test
    fun `profile choices permit a stable session but block operations and transitions`() {
        with(desktop) {
            val idle = connectionSnapshot
            connectionSnapshot = idle.copy(state = State.VERIFIED)
            assertFalse(singboxChoicesBlocked(includeLive = false))
            assertTrue(cachedSingboxSelectionBlocked(includeLive = false))
            for (state in listOf(State.STARTING, State.STOPPING, State.FAILED)) {
                connectionSnapshot = idle.copy(state = state)
                assertTrue(singboxChoicesBlocked(includeLive = false))
            }
            connectionSnapshot = idle.copy(state = State.VERIFIED, operationPending = true)
            assertTrue(singboxChoicesBlocked(includeLive = false))
            connectionSnapshot = idle.copy(state = State.VERIFIED, disconnecting = true)
            assertTrue(singboxChoicesBlocked(includeLive = false))
            connectionSnapshot = idle
            desktopBackupRestoring = true
            assertTrue(singboxChoicesBlocked(includeLive = false))
            desktopBackupRestoring = false
        }
    }

    @Test
    fun `subscription refresh blocks restore while cached selection remains available`() {
        with(desktop) {
            refreshingSubscriptionId = "refreshing"
            assertTrue(backupImportBlocked)
            assertTrue(settingsChangeBlocked)
            assertFalse(cachedSingboxSelectionBlocked(includeLive = false))
            refreshingSubscriptionId = null
            assertFalse(backupImportBlocked)
        }
    }

    @Test
    fun `pending application operations block restore until each finishes`() {
        with(desktop) {
            val operations = listOf<(Boolean) -> Unit>(
                { desktopBackupBusy = it },
                { masqueBusy = it },
                { autoConnectPending = it },
                { byeDpiOperationPending = it },
            )
            for (setPending in operations) {
                setPending(true)
                assertTrue(backupImportBlocked)
                assertTrue(settingsChangeBlocked)
                setPending(false)
                assertFalse(backupImportBlocked)
                assertFalse(settingsChangeBlocked)
            }
        }
    }

    @Test
    fun `partial export does not read or overwrite corrupt unselected core settings`() {
        val preferences = DesktopPaths.current.preferences()
        val subscriptions = DesktopPaths.current.subscriptions()
        Files.createDirectories(preferences.parent)
        Files.writeString(preferences, "languageTag=\\uZZZZ\n")
        Files.createDirectories(subscriptions.parent)
        Files.writeString(subscriptions, "{broken")
        val destination = home.resolve("partial.ozbk")
        val password = "partial backup password".toCharArray()
        with(desktop) {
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
            exportDesktopBackup(setOf(BackupCategory.BYEDPI, BackupCategory.MASQUE))
        }
        awaitUi { !desktopBackupBusy && desktopBackupMessage != null }
        assertEquals("Зашифрованная резервная копия сохранена.", desktop.desktopBackupMessage)
        assertTrue(password.all { it == '\u0000' })
        val archive = DesktopBackupArchive.read(destination, "partial backup password".toCharArray())
        assertEquals(setOf(BackupCategory.BYEDPI, BackupCategory.MASQUE), archive.categories)
        assertEquals("languageTag=\\uZZZZ\n", Files.readString(preferences))
        assertEquals("{broken", Files.readString(subscriptions))
    }
}
