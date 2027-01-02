package ru.ozero.desktop

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.settings.engines.SINGBOX_BYEDPI_CHAIN_LABEL
import ru.ozero.desktop.settings.DesktopBackupArchive
import ru.ozero.desktop.settings.DesktopBackupData
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.DesktopUserPreferences

@OptIn(ExperimentalTestApi::class)
internal class RestoredSingboxChainSettingsTest : MainDesktopActionFixture() {
    @Test
    fun `restored unsupported upstream can be identified and removed without losing its subscription route`() {
        val first = cachedSource("Reachable")
        val second = cachedSource("Later", 1)
        val tail = second.profiles.last()
        val hops = first.profiles.map { it.id }.reversed()
        val chosen = "sb-${tail.id}"
        val original = DesktopUserPreferences(
            languageTag = "ru", lastEngineId = "singbox", selectedServerId = chosen,
            desktopProxyChainEnabled = true, singboxChainProfileIds = hops,
        )
        val archive = home.resolve("route.ozbk")
        DesktopBackupArchive.write(
            archive,
            DesktopBackupData(original, emptyList(), subscriptionGroups = listOf(first, second)),
            MAIN_BACKUP_PASSWORD.toCharArray(),
        )
        val dialogs = MainBackupTestDialogs(archive)
        app(SettingsDestination.Backup, DesktopAppTestFixture(home, backupDialogLauncher = dialogs)) {
            confirmBackupImport()
            awaitMessage(MAIN_BACKUP_RESTORED)
        }
        val restored = DesktopPreferencesStore().load()
        assertEquals(chosen, restored.singboxSelectionId)
        assertEquals(hops, restored.singboxChainProfileIds)
        assertEquals(true, restored.desktopProxyChainEnabled)
        assertFalse(desktop.byeDpiCapabilities.availableForFullTunnel)
        desktop.navigationState.openHomeDestination(SettingsDestination.Singbox)
        val scroll = LazyListState()
        desktop.singboxSettingsScrollState = scroll
        withLazyState(scroll) {
            runComposeUiTest {
                mainClock.autoAdvance = false
                setContent { desktop.AppSettings(Modifier.size(460.dp, 800.dp)) }
                settle()
                val switch = locateSingbox(hasTestTag("singbox_bye_dpi_chain"))
                switch.assertIsEnabled().assertIsOn()
                switch.assert(hasContentDescription(SINGBOX_BYEDPI_CHAIN_LABEL) or hasText(SINGBOX_BYEDPI_CHAIN_LABEL))
                blockWrites(DesktopPaths.current.preferences()) {
                    click(switch)
                    awaitMessage(DesktopStrings.get("desktop_onboarding_save_failed", "ru"))
                    switch.assertIsOn()
                    assertEquals(restored, desktop.userPreferences)
                }
                assertEquals(restored, DesktopPreferencesStore().load())
                click(switch)
                onNodeWithTag("singbox_bye_dpi_chain").assertDoesNotExist()
            }
        }
        val saved = restored.copy(desktopProxyChainEnabled = false)
        assertEquals(saved, DesktopPreferencesStore().load())
        DesktopAppTestFixture(home).use { fixture ->
            val reopened = fixture.contentState()
            assertEquals(saved, reopened.userPreferences)
            assertEquals(tail.profileJson, reopened.profile?.sourceJson)
            assertEquals(listOf(first.id, second.id), reopened.subscriptionGroups.map { it.id })
        }
    }
}
