package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextReplacement
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.DesktopWarpProfileStore
import ru.ozero.desktop.settings.desktopGfVpnServerOptions
import ru.ozero.desktop.settings.warpProfileAction

@OptIn(ExperimentalTestApi::class)
internal class MainProfileRecoveryTest : MainOrchestrationFixture() {
    @Test
    fun `servers tab shows the current gfVPN catalog without changing the legacy selection`() {
        val saved = desktopGfVpnServerOptions().first()
        val preferences = DesktopPreferencesStore()
        preferences.save(DesktopUserPreferences(lastEngineId = "gfvpn", selectedServerId = saved.id))
        app { fixture ->
            runOnIdle { fixture.navigationState.openTab(DesktopTab.Servers) }
            settle()
            onNodeWithTag(ru.ozero.desktop.settings.DESKTOP_GFVPN_SETTINGS_SCROLL_TEST_TAG).assertExists()
            assertEquals(saved.id, preferences.load().selectedServerId)
        }
    }

    @Test
    fun `warp edit retries invalid fields and blocked storage without losing the selected slot`() {
        val store = DesktopWarpProfileStore()
        val original = localWarpSlot("Original")
        store.save(listOf(original))
        val persisted = store.load().single().profile.render()
        app(SettingsDestination.Warp) {
            click(warpProfileAction("Original", edit = true))
            onNode(hasSetTextAction() and hasText("1280")).performTextReplacement("bad-mtu")
            settle()
            click("Сохранить")
            onNodeWithText("Проверьте значения и сохранение профиля.").assertExists()
            assertEquals(persisted, store.load().single().profile.render())
            onNode(hasSetTextAction() and hasText("bad-mtu")).performTextReplacement("1300")
            settle()
            blockWrites(DesktopPaths.current.warpProfiles()) {
                click("Сохранить")
                onNodeWithText("Проверьте значения и сохранение профиля.").assertExists()
                runOnIdle {
                    assertEquals("Не удалось безопасно сохранить профиль WARP.", renderedState.warpProfileError)
                }
            }
            assertEquals(persisted, store.load().single().profile.render())
            click("Сохранить")
            val edited = store.load().single()
            assertEquals(original.id, edited.id)
            assertEquals(1300, edited.profile.config.mtu)
        }
    }

    @Test
    fun `warp selection retries preference failure then deleting selected slots promotes the remaining profile`() {
        val store = DesktopWarpProfileStore()
        val preferences = DesktopPreferencesStore()
        val first = localWarpSlot("Primary")
        val second = localWarpSlot("Secondary")
        store.save(listOf(first, second))
        app(SettingsDestination.Warp) {
            click("Primary")
            blockWrites(DesktopPaths.current.preferences()) {
                click("Secondary")
                onNodeWithText("Не удалось сохранить выбранный WARP-профиль в настройках ПК.").assertExists()
            }
            assertEquals("warp-profile-${first.id}", preferences.load().selectedServerId)
            click("Secondary")
            assertEquals("warp-profile-${second.id}", preferences.load().selectedServerId)
            click(warpProfileAction("Secondary", edit = false))
            assertEquals(first.id, store.load().single().id)
            assertEquals("warp-profile-${first.id}", preferences.load().selectedServerId)
            click(warpProfileAction("Primary", edit = false))
            assertTrue(store.load().isEmpty())
            assertNull(preferences.load().selectedServerId)
        }
    }
}
