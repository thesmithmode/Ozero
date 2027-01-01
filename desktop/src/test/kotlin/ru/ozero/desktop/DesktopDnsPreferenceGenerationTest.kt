package ru.ozero.desktop

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX
import ru.ozero.desktop.settings.DesktopAutoStartManager
import ru.ozero.desktop.settings.DesktopBackupArchive
import ru.ozero.desktop.settings.DesktopBackupData
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences

@OptIn(ExperimentalTestApi::class)
internal class DesktopDnsPreferenceGenerationTest : MainAppContentFixture() {
    enum class Page(val destination: SettingsDestination) {
        TUN(SettingsDestination.Dns),
        SINGBOX(SettingsDestination.Singbox),
    }

    @ParameterizedTest
    @EnumSource(Page::class)
    fun `a delayed DNS choice cannot discard the restored preferences`(page: Page) {
        val previous = DesktopUserPreferences(dnsPresetId = "quad9", manualEngineId = "FPTN", languageTag = "ru")
        val replacement = previous.copy(dnsPresetId = "adguard", manualEngineId = "OPERA", ipv6Enabled = true)
        val file = home.resolve("recovery.ozbk")
        val captured = DesktopBackupData(replacement, emptyList(), categories = setOf(BackupCategory.CORE))
        DesktopBackupArchive.write(file, captured, MAIN_BACKUP_PASSWORD.toCharArray())
        val archive = DesktopBackupArchive.read(file, MAIN_BACKUP_PASSWORD.toCharArray())
        val store = DesktopPreferencesStore()
        store.save(previous)
        content(page.destination) { state ->
            val google = when (page) {
                Page.TUN -> {
                    onNodeWithText("DNS-сервер").performClick()
                    settle()
                    onNodeWithTag("desktop-dns-preset-google")
                }
                Page.SINGBOX -> {
                    click(onNodeWithTag("singbox_advanced_settings_button"))
                    singboxText("Google")
                }
            }
            val queued = checkNotNull(
                google.assertIsEnabled().fetchSemanticsNode().config[SemanticsActions.OnClick].action,
            )
            runOnIdle { state.desktopBackupRestoring = true }
            try {
                val restored = state.restoreDesktopBackup(
                    archive, setOf(BackupCategory.CORE), onboardingImport = false,
                    login = DesktopAutoStartManager("Linux", configHomeProvider = { home.resolve("login") }),
                )
                val committed = checkNotNull(store.snapshot())
                assertEquals(replacement, store.load())
                runOnIdle {
                    assertEquals(previous, state.userPreferences)
                    queued()
                    assertEquals(replacement, store.load(), "The earlier DNS click replaced the committed restore")
                    assertArrayEquals(committed, store.snapshot())
                    assertEquals(previous, state.userPreferences)
                    state.applyDesktopRestore(restored)
                }
            } finally {
                runOnIdle { state.desktopBackupRestoring = false }
            }
            settle()
            assertEquals(replacement, state.userPreferences)
            val now = when (page) {
                Page.TUN -> {
                    onNodeWithText("AdGuard · 94.140.14.14").assertExists()
                    onNodeWithText("DNS-сервер").performClick()
                    onNodeWithTag("desktop-dns-preset-google")
                }
                Page.SINGBOX -> singboxText("Google")
            }
            blockWrites(DesktopPaths.current.preferences()) {
                click(now)
                awaitMessage("Не удалось сохранить DNS-сервер.")
                assertEquals(replacement, state.userPreferences)
            }
            assertEquals(replacement, store.load())
            if (page == Page.TUN) onNodeWithText("DNS-сервер").performClick()
            click(now)
            assertEquals(replacement.copy(dnsPresetId = "google"), store.load())
            runOnIdle {
                assertFalse(state.onboarding)
                assertEquals("OPERA", state.userPreferences.manualEngineId)
                assertEquals(true, state.userPreferences.ipv6Enabled)
            }
        }
        DesktopAppTestFixture(home).use { fixture ->
            assertEquals(replacement.copy(dnsPresetId = "google"), fixture.contentState().userPreferences)
        }
    }

    @Test
    fun `the chosen TUN DNS is retained when selecting another engine and reopening settings`() {
        val initial = DesktopUserPreferences(dnsPresetId = "quad9", manualEngineId = "SINGBOX", languageTag = "ru")
        val store = DesktopPreferencesStore()
        store.save(initial)
        content(SettingsDestination.Dns) {
            click("DNS-сервер")
            onNodeWithTag("desktop-dns-preset-quad9").assertIsSelected()
            click(onNodeWithTag("desktop-dns-preset-google"))
            assertEquals(initial.copy(dnsPresetId = "google"), store.load())
        }
        content { state ->
            click(onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}FPTN"))
            assertEquals("FPTN", state.userPreferences.manualEngineId)
            assertEquals("google", store.load().dnsPresetId)
        }
        content(SettingsDestination.Dns) {
            onNodeWithText("Google · 8.8.8.8").assertExists()
            click("DNS-сервер")
            onNodeWithTag("desktop-dns-preset-google").assertIsSelected()
        }
        content(SettingsDestination.Singbox) {
            click(onNodeWithTag("singbox_advanced_settings_button"))
            click(singboxText("Quad9"))
            assertEquals(initial.copy(manualEngineId = "FPTN"), store.load())
        }
    }
}
