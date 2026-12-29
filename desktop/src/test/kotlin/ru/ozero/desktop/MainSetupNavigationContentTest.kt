package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeState
import ru.ozero.desktop.settings.DesktopBackupArchive
import ru.ozero.desktop.settings.DesktopBackupData
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences

@OptIn(ExperimentalTestApi::class)
internal class MainSetupNavigationContentTest : MainAppContentFixture() {
    @Test
    fun `gfVPN settings entry opens the live gfVPN v2 catalogue and returns to settings`() {
        content(configure = { navigationState.openTab(DesktopTab.Settings) }) { state ->
            click(onNodeWithTag("settings_gfvpn_row"))
            assertEquals(SettingsDestination.GfVpn, state.navigationState.settingsDestinationState.value)
            assertEquals(DesktopTab.Settings, state.navigationState.selectedTabState.value)
            runOnIdle { state.navigationState.back() }
            assertNull(state.navigationState.settingsDestinationState.value)
            assertEquals(DesktopTab.Settings, state.navigationState.selectedTabState.value)
        }
    }

    @Test
    fun `language changes cannot finish onboarding until the settings are durable`() {
        content(configure = { onboarding = true }) { state ->
            val english = onNodeWithTag("onboarding_locale_en")
            blockWrites(DesktopPaths.current.preferences()) {
                click(english)
                onNodeWithTag("onboarding_locale_system").assertIsSelected()
            }
            click(english)
            english.assertIsSelected()
            assertTrue(state.preferencesStore.onboardingPending())
            assertEquals("en", state.preferencesStore.load().languageTag)
            repeat(3) {
                val next = hasTestTag("onboarding_next") and isEnabled()
                awaitState { onAllNodes(next).fetchSemanticsNodes().size == 1 }
                click(onNode(next))
            }
            awaitState { onAllNodes(hasTestTag("onboarding_finish") and isEnabled()).fetchSemanticsNodes().size == 1 }
            val finish = onNodeWithTag("onboarding_finish")
            blockWrites(DesktopPaths.current.preferences()) {
                click(finish)
                assertTrue(state.onboarding)
            }
            assertTrue(state.preferencesStore.onboardingPending())
            click(finish)
            onNodeWithTag("power_disc").assertExists()
            assertFalse(state.onboarding)
            assertFalse(state.preferencesStore.onboardingPending())
            assertEquals("en", state.preferencesStore.load().languageTag)
        }
    }

    @Test
    fun `backup confirmation is discarded on navigation and a cancelled file picker requests no password`() {
        val fileRequests = mutableListOf<Boolean>()
        content(configure = {
            navigationState.openTab(DesktopTab.Settings)
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean): File? {
                    fileRequests += save
                    return null
                }

                override fun requestPassword(confirm: Boolean): Nothing = error("No archive selected")
            }
        }) { state ->
            val backup = "Экспорт / Импорт"
            val title = "Что бэкапить?"
            val back = onNodeWithContentDescription("Назад")
            scrollToTarget(
                state.settingsScrollState,
                DesktopSettingsNavTestTags.SCROLL_CONTAINER,
                onNodeWithText(backup),
            )
            click(backup)
            click("Экспортировать настройки")
            onNodeWithText(title).assertExists()
            click("Отмена")
            click(back)
            assertEquals(DesktopTab.Settings, state.selectedTab)
            assertNull(state.settingsDestination)
            scrollToTarget(
                state.settingsScrollState,
                DesktopSettingsNavTestTags.SCROLL_CONTAINER,
                onNodeWithText(backup),
            )
            click(backup)
            onNodeWithText(title).assertDoesNotExist()
            assertTrue(fileRequests.isEmpty())
            click("Импортировать настройки")
            assertEquals(listOf(false), fileRequests)
            assertFalse(state.desktopBackupBusy)
            assertNull(state.desktopBackupMessage)
            click(back)
            click(back)
            onNodeWithTag("power_disc").assertExists()
            assertEquals(DesktopTab.Home, state.selectedTab)
        }
    }

    @Test
    fun `restore rechecks subscription refresh after the archive preview`() {
        val target = home.resolve("pending.ozbk")
        val password = "local-backup-password".toCharArray()
        val backup = DesktopBackupData(DesktopUserPreferences(autoConnect = true), emptyList())
        DesktopBackupArchive.write(target, backup, password.copyOf())
        content(SettingsDestination.Backup, configure = {
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean) = target.toFile()
                override fun requestPassword(confirm: Boolean) = password
            }
        }) { state ->
            click("Импортировать настройки")
            awaitMessage("Что восстановить?")
            runOnIdle { state.refreshingSubscriptionId = "refresh" }
            click("Продолжить")
            awaitMessage("Перед восстановлением завершите все операции VPN и подписок.")
            assertFalse(state.desktopBackupBusy)
            assertFalse(DesktopPreferencesStore().load().autoConnect)
        }
    }

    @Test
    fun `restored catalog selection replaces a draft and stays selected after a failed clear`() {
        val slot = localWarpSlot("Fallback")
        val backup = DesktopBackupData(
            preferences = DesktopUserPreferences(lastEngineId = "gfvpn", selectedServerId = "DE7"),
            warpProfiles = listOf(slot),
        )
        val target = home.resolve("catalog.ozbk")
        val password = "local-backup-password".toCharArray()
        DesktopBackupArchive.write(target, backup, password.copyOf())
        content(SettingsDestination.Backup, configure = {
            selectedDesktopServerId = "CH2"
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean) = target.toFile()
                override fun requestPassword(confirm: Boolean) = password
            }
        }) { state ->
            confirmBackupImport()
            awaitMessage("Резервная копия восстановлена.")
            assertTrue(password.all { it == '\u0000' })
            assertEquals("DE7", state.selectedDesktopServerId)
            assertEquals("DE7", state.savedDesktopServerId)
            assertEquals(slot.id, state.preferredWarpProfileId)
            runOnIdle { state.navigationState.openTab(DesktopTab.Servers) }
            settle()
            onNodeWithTag(ru.ozero.desktop.settings.DESKTOP_GFVPN_SETTINGS_SCROLL_TEST_TAG).assertExists()
            blockWrites(DesktopPaths.current.preferences()) {
                runOnIdle { state.clearDesktopServerSelection() }
                settle()
                assertEquals("Не удалось очистить выбор сервера в настройках ПК.", state.desktopServerSelectionError)
                assertEquals("DE7", state.selectedDesktopServerId)
            }
            assertEquals("DE7", state.preferencesStore.load().selectedServerId)
            runOnIdle { state.clearDesktopServerSelection() }
            settle()
            assertNull(state.preferencesStore.load().selectedServerId)
            assertNull(state.desktopServerSelectionError)
            assertEquals(slot.id, state.warpProfileStore.load().single().id)
        }
    }

    @Test
    fun `startup waits for the WARP check before counting down and consumes a failed attempt only once`() {
        DesktopPreferencesStore().save(DesktopUserPreferences(autoConnect = true, manualEngineId = "WARP"))
        content(configure = {
            warpRuntimeSupport = warpRuntimeSupport.copy(state = DesktopWarpRuntimeState.CHECKING)
        }) { state ->
            mainClock.advanceTimeBy(11_000)
            assertTrue(state.awaitingWarp)
            assertFalse(state.autoConnectStartupHandled)
            assertNull(state.autoStartError)
            // The Windows broker finishes after the user leaves Home. A tab-scoped effect used
            // to silently drop the login attempt until the user happened to return to Home.
            runOnIdle {
                state.navigationState.openTab(DesktopTab.Settings)
                state.warpRuntimeSupport = windowsWarpSupport(serviceAvailable = false)
            }
            settle()
            mainClock.advanceTimeBy(11_000)
            settle()
            assertTrue(state.autoConnectStartupHandled)
            assertEquals(
                "Автоподключение не выполнено: настройте выбранный движок и его профиль.",
                state.autoStartError,
            )
            runOnIdle {
                state.autoStartError = null
                state.navigationState.openHomeDestination(SettingsDestination.Backup)
            }
            settle()
            click(onNodeWithContentDescription("Назад"))
            mainClock.advanceTimeBy(11_000)
            settle()
            assertNull(state.autoStartError)
            assertFalse(state.autoConnectPending)
            assertNull(state.warpRegistrationJob)
        }
    }

    @Test
    fun `turning off autoconnect while the startup probe is pending cancels this login attempt`() {
        DesktopPreferencesStore().save(DesktopUserPreferences(autoConnect = true, manualEngineId = "WARP"))
        content(configure = {
            warpRuntimeSupport = warpRuntimeSupport.copy(state = DesktopWarpRuntimeState.CHECKING)
        }) { state ->
            runOnIdle {
                state.navigationState.openTab(DesktopTab.Settings)
                state.userPreferences = state.userPreferences.copy(autoConnect = false)
                state.warpRuntimeSupport = windowsWarpSupport(serviceAvailable = false)
            }
            settle()
            mainClock.advanceTimeBy(11_000)
            assertNull(state.autoStartError)
            assertFalse(state.autoConnectPending)
            assertFalse(state.autoConnectStartupHandled)
        }
    }
}
