package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.masque.MasqueProfile
import ru.ozero.desktop.engines.masque.MasqueTransport
import ru.ozero.desktop.settings.DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY
import ru.ozero.desktop.settings.DesktopMasqueProfileStore
import ru.ozero.desktop.settings.DesktopMasqueSettings
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.DesktopUserPreferences

@OptIn(ExperimentalTestApi::class)
internal class MainEngineModePersistenceTest : MainOrchestrationFixture() {
    private data class PriorityCase(
        val destination: SettingsDestination,
        val id: String,
        val error: String,
        val label: String = "Использовать в Auto-режиме",
    )

    private val cases = listOf(
        PriorityCase(
            SettingsDestination.Masque,
            "MASQUE",
            "Не удалось сохранить Auto-приоритет MASQUE.",
            "Использовать в авторежиме",
        ),
        PriorityCase(
            SettingsDestination.Opera,
            "OPERA",
            "Не удалось сохранить Auto-приоритет Opera.",
            DesktopStrings.get("masque_auto_enabled", "ru"),
        ),
    )

    @Test
    fun `each engine priority switch rolls back failed saves then appends and removes only its own engine`() {
        val store = DesktopPreferencesStore()
        val initial = DesktopUserPreferences(
            manualEngineId = "SINGBOX",
            engineAutoPriority = listOf("FPTN", "SINGBOX"),
        )
        store.save(initial)
        app { fixture ->
            for (case in cases) {
                runOnIdle { fixture.navigationState.openHomeDestination(case.destination) }
                settle()
                if (case.destination == SettingsDestination.Masque) click(onNodeWithTag("warp_transport_masque"))
                val toggle = onNode(isToggleable() and hasAnySibling(hasText(case.label)))
                toggle.assertIsOff()
                blockWrites(DesktopPaths.current.preferences()) {
                    click(toggle)
                    toggle.assertIsOff()
                    onNodeWithText(case.error).assertExists()
                }
                assertEquals(initial, store.load())
                click(toggle)
                toggle.assertIsOn()
                onNodeWithText(case.error).assertDoesNotExist()
                assertEquals(initial.copy(engineAutoPriority = initial.engineAutoPriority + case.id), store.load())
                click(toggle)
                toggle.assertIsOff()
                assertEquals(initial, store.load())
                click(onNodeWithContentDescription("Назад"))
                assertEquals(DesktopTab.Home, fixture.navigationState.selectedTabState.value)
            }
        }
    }

    @Test
    fun `disabling the sole auto engine restores the desktop defaults without clearing manual selection`() {
        val store = DesktopPreferencesStore()
        for (case in cases) {
            val initial = DesktopUserPreferences(
                manualEngineId = "WARP",
                engineAutoPriority = listOf(case.id),
            )
            store.save(initial)
            app(case.destination) {
                if (case.destination == SettingsDestination.Masque) click(onNodeWithTag("warp_transport_masque"))
                val toggle = onNode(isToggleable() and hasAnySibling(hasText(case.label)))
                toggle.assertIsOn()
                click(toggle)
                assertEquals(initial.copy(engineAutoPriority = DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY), store.load())
            }
        }
    }

    @Test
    fun `switching manual engine retries after blocked writes`() {
        val store = DesktopPreferencesStore()
        val initial = DesktopUserPreferences(manualEngineId = "SINGBOX")
        store.save(initial)
        app {
            click(onNode(hasText("Настройки") and isSelectable()))
            onNodeWithTag(DesktopSettingsNavTestTags.SCROLL_CONTAINER).performScrollToIndex(2)
            val warp = onNodeWithTag("desktop-settings-engine-warp")
            blockWrites(DesktopPaths.current.preferences()) {
                click(warp)
                onNodeWithText("Не удалось сохранить выбранный движок в настройках ПК.").assertExists()
                onNodeWithTag("desktop-settings-engine-singbox").assertIsSelected()
            }
            assertEquals(initial, store.load())
            click(warp)
            onNodeWithText("Не удалось сохранить выбранный движок в настройках ПК.").assertDoesNotExist()
            assertEquals(initial.copy(manualEngineId = "WARP"), store.load())
        }
    }

    @Test
    fun `Auto priority reorder retries a failed save without changing manual selection`() {
        val store = DesktopPreferencesStore()
        val initial = DesktopUserPreferences(
            manualEngineId = "SINGBOX",
            engineAutoPriority = listOf("FPTN", "SINGBOX", "WARP"),
        )
        store.save(initial)
        app(SettingsDestination.AutoMode) {
            val moveUp = onNodeWithTag("auto_priority_up_SINGBOX")
            onNodeWithTag("auto_priority_up_FPTN").assertIsNotEnabled()
            blockWrites(DesktopPaths.current.preferences()) {
                click(moveUp)
                onNodeWithText("Не удалось сохранить порядок Auto-режима.").assertExists()
            }
            assertEquals(initial, store.load())
            click(moveUp)
            onNodeWithText("Не удалось сохранить порядок Auto-режима.").assertDoesNotExist()
            assertEquals(initial.copy(engineAutoPriority = listOf("SINGBOX", "FPTN", "WARP")), store.load())
            click(onNodeWithTag("auto_priority_down_SINGBOX"))
            assertEquals(initial, store.load())
        }
    }

    @Test
    fun `WARP transport preview keeps selection until apply and retries failed persistence`() {
        val store = DesktopPreferencesStore()
        val initial = DesktopUserPreferences(manualEngineId = "WARP", warpTransportId = "WARP")
        store.save(initial)
        app(SettingsDestination.Warp) {
            onNodeWithTag("warp_transport_awg").assertIsSelected()
            onNodeWithTag("warp_transport_apply").assertIsNotEnabled()
            click(onNodeWithTag("warp_transport_masque"))
            onNodeWithTag("warp_transport_masque").assertIsSelected()
            assertEquals(initial, store.load())
            blockWrites(DesktopPaths.current.preferences()) {
                click(onNodeWithTag("warp_transport_apply"))
                onNodeWithText("Не удалось сохранить выбранный движок в настройках ПК.").assertExists()
            }
            assertEquals(initial, store.load())
            click(onNodeWithTag("warp_transport_apply"))
            assertEquals(initial.copy(warpTransportId = "MASQUE"), store.load())
            onNodeWithTag("warp_transport_apply").assertIsNotEnabled()
            click(onNodeWithContentDescription("Назад"))
        }
        app(SettingsDestination.Warp) {
            onNodeWithTag("warp_transport_masque").assertIsSelected()
            click(onNodeWithTag("warp_transport_awg"))
            assertEquals("MASQUE", store.load().warpTransportId)
            click(onNodeWithTag("warp_transport_apply"))
            assertEquals(initial, store.load())
        }
    }

    @Test
    fun `proxy chain preference survives navigation and failed edits leave the switch unchanged`() {
        val store = DesktopPreferencesStore()
        store.save(DesktopUserPreferences(engineAutoPriority = listOf("SINGBOX")))
        app(SettingsDestination.AutoMode) {
            val toggle = onNode(isToggleable() and hasAnySibling(hasText("Цепочка ByeDPI → Sing-box")))
            toggle.assertIsOff()
            blockWrites(DesktopPaths.current.preferences()) {
                click(toggle)
                toggle.assertIsOff()
                onNodeWithText("Не удалось сохранить настройку цепочки.").assertExists()
            }
            assertFalse(store.load().desktopProxyChainEnabled)
            click(toggle)
            onNodeWithText("Не удалось сохранить настройку цепочки.").assertDoesNotExist()
            assertTrue(store.load().desktopProxyChainEnabled)
            click(onNodeWithContentDescription("Назад"))
            click(onNode(hasText("Параметры") and isSelectable()))
            toggle.assertIsOn()
            click(toggle)
            assertFalse(store.load().desktopProxyChainEnabled)
        }
    }

    @Test
    fun `MASQUE cancel and cleanup failure keep keys until confirmed retry clears only the profile`() {
        val store = DesktopMasqueProfileStore()
        val profile = MasqueProfile.parse(
            """{"private_key":"synthetic-private-key","endpoint_pub_key":"synthetic-public-key",""" +
                """"endpoint_v4":"192.0.2.1","ipv4":"172.16.0.2",""" +
                """"ipv6":"2001:db8::2","id":"synthetic-account","access_token":"synthetic-access-token"}""",
        )
        store.save(DesktopMasqueSettings(profile, MasqueTransport.H2))
        app(SettingsDestination.Masque) {
            click(onNodeWithTag("warp_transport_masque"))
            click("Удалить профиль")
            click("Отмена")
            assertEquals(profile.exportJson(), store.load().profile?.exportJson())
            blockWrites(DesktopPaths.current.masqueProfile()) {
                click("Удалить профиль")
                click(onNodeWithTag("masque_confirm_clear"))
                awaitMessage("Не удалось удалить MASQUE-профиль.")
                onNodeWithText("Профиль зарегистрирован").assertExists()
            }
            assertEquals(profile.exportJson(), store.load().profile?.exportJson())
            click("Удалить профиль")
            click(onNodeWithTag("masque_confirm_clear"))
            awaitMessage("Профиль не зарегистрирован")
            assertNull(store.load().profile)
            assertEquals(MasqueTransport.H2, store.load().transport)
        }
    }
}
