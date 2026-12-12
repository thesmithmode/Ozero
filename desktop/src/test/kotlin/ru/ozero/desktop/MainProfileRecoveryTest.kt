package ru.ozero.desktop

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextReplacement
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DESKTOP_GFVPN_SERVER_OPTION_TEST_TAG_PREFIX
import ru.ozero.desktop.settings.DESKTOP_GFVPN_SERVER_SELECTOR_TEST_TAG
import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.DesktopWarpProfileStore
import ru.ozero.desktop.settings.desktopGfVpnServerOptions

@OptIn(ExperimentalTestApi::class)
internal class MainProfileRecoveryTest : MainOrchestrationFixture() {
    @Test
    fun `read only gfVPN catalog retains the draft and persisted choice when clearing fails`() {
        val options = desktopGfVpnServerOptions()
        val saved = options.first()
        val draft = options.first { it.id != saved.id }
        val preferences = DesktopPreferencesStore()
        preferences.save(
            DesktopUserPreferences(
                appMode = DesktopAppMode.EXPERT,
                lastEngineId = "gfvpn",
                selectedServerId = saved.id,
            ),
        )
        app { fixture ->
            runOnIdle { fixture.navigationState.openTab(DesktopTab.Servers) }
            settle()
            val selector = onNodeWithTag(DESKTOP_GFVPN_SERVER_SELECTOR_TEST_TAG)
            click(selector)
            click(onNodeWithTag("$DESKTOP_GFVPN_SERVER_OPTION_TEST_TAG_PREFIX${draft.id}"))
            onNodeWithText("Сохранить выбор").assertIsNotEnabled()
            assertEquals(saved.id, preferences.load().selectedServerId)
            blockWrites(DesktopPaths.current.preferences()) {
                click("Очистить выбор")
                onNodeWithText("Не удалось очистить выбор сервера в настройках ПК.").assertExists()
                selector.assertTextContains(draft.label)
            }
            assertEquals(saved.id, preferences.load().selectedServerId)
            click("Очистить выбор")
            assertNull(preferences.load().selectedServerId)
            selector.assertTextContains("Выберите сервер")
        }
    }

    @Test
    fun `warp edit retries invalid fields and blocked storage without losing the selected slot`() {
        val store = DesktopWarpProfileStore()
        val original = localWarpSlot("Original")
        store.save(listOf(original))
        val persisted = store.load().single().profile.render()
        app(SettingsDestination.Warp) {
            click(profileActions("Изменить")[0])
            onNode(hasSetTextAction() and hasText("1280")).performTextReplacement("bad-mtu")
            settle()
            click("Сохранить")
            onNodeWithText("Проверьте значения и сохранение профиля.").assertExists()
            assertEquals(persisted, store.load().single().profile.render())
            onNode(hasSetTextAction() and hasText("bad-mtu")).performTextReplacement("1300")
            settle()
            blockWrites(DesktopPaths.current.warpProfiles()) {
                click("Сохранить")
                onNodeWithText("Не удалось безопасно сохранить профиль WARP.").assertExists()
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
            click(profileActions("Удалить")[1])
            click(onNode(hasText("Удалить") and hasClickAction() and hasAnyAncestor(isDialog())))
            assertEquals(first.id, store.load().single().id)
            assertEquals("warp-profile-${first.id}", preferences.load().selectedServerId)
            click(profileActions("Удалить")[0])
            click(onNode(hasText("Удалить") and hasClickAction() and hasAnyAncestor(isDialog())))
            assertTrue(store.load().isEmpty())
            assertNull(preferences.load().selectedServerId)
        }
    }

    private fun ComposeUiTest.profileActions(label: String) =
        onAllNodes((hasText(label) or hasContentDescription(label)) and hasClickAction())
}
