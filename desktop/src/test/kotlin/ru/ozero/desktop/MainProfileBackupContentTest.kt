package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopWarpProfileSlot
import ru.ozero.enginewarp.draftFromConfig

@OptIn(ExperimentalTestApi::class)
internal class MainProfileBackupContentTest : MainAppContentFixture() {
    @ParameterizedTest
    @ValueSource(strings = ["WARP", "MASQUE"])
    fun `transport switch retries after a failed manual engine save`(initial: String) {
        val wireguard = "warp_transport_wireguard"
        val masque = "warp_transport_masque"
        val destination = if (initial == "WARP") SettingsDestination.Warp else SettingsDestination.Masque
        val from = if (initial == "WARP") wireguard else masque
        val to = if (initial == "WARP") masque else wireguard
        val next = if (initial == "WARP") "MASQUE" else "WARP"
        content(destination, configure = {
            userPreferences = userPreferences.copy(manualEngineId = initial)
            preferencesStore.save(userPreferences)
        }) { state ->
            onNodeWithTag(from).assertIsSelected()
            blockWrites(DesktopPaths.current.preferences()) {
                click(onNodeWithTag(to))
                onNodeWithTag(to).assertIsSelected()
                assertEquals(initial, state.userPreferences.manualEngineId)
                assertEquals("Не удалось сохранить выбранный движок в настройках ПК.", state.profileSaveError)
            }
            assertEquals(initial, state.preferencesStore.load().manualEngineId)
            click(onNodeWithTag(from))
            click(onNodeWithTag(to))
            assertNull(state.profileSaveError)
            assertEquals(next, state.preferencesStore.load().manualEngineId)
            assertEquals(next, state.userPreferences.manualEngineId)
            click(onNodeWithTag(from))
            assertEquals(initial, state.preferencesStore.load().manualEngineId)
        }
    }

    @Test
    fun `WARP import assigns an unused name and refuses a fifty first profile`() {
        val original = localWarpSlot("Ozero-1")
        val file = home.resolve(".conf").toFile()
        file.writeText(original.profile.render())
        content(SettingsDestination.Warp, configure = {
            ui = ui.copy(chooseWarpProfileFile = { file })
            warpProfiles = listOf(original)
        }) { state ->
            click("Импорт из файла .conf")
            val imported = state.warpProfileStore.load()
            assertEquals(listOf("Ozero-1", "Ozero-2"), imported.map { it.name })
            val selected = imported.last().id
            assertEquals(selected, state.preferredWarpProfileId)
            val limit = imported + List(MAX_DESKTOP_WARP_PROFILES - imported.size) {
                DesktopWarpProfileSlot(name = "Local-$it", profile = original.profile)
            }
            state.warpProfileStore.save(limit)
            runOnIdle { state.warpProfiles = limit }
            settle()
            click("Импорт из файла .conf")
            onNodeWithText("Достигнут лимит сохранённых WARP-профилей.").assertExists()
            assertEquals(limit.map { it.id }, state.warpProfileStore.load().map { it.id })
            assertEquals(selected, state.preferredWarpProfileId)
        }
    }

    @Test
    fun `stale WARP edits cannot overwrite an active profile or change the selection`() {
        val original = localWarpSlot("Original")
        val other = localWarpSlot("Other")
        val draft = draftFromConfig(original.profile.config, original.id, "Edited")
        content(SettingsDestination.Warp) { state ->
            runOnIdle {
                state.createWarpProfileCopy()
                assertTrue(state.warpProfiles.isEmpty())
                state.warpProfiles = listOf(original, other)
                state.saveWarpProfileSelection(original.id)
                state.renameWarpProfile(original.id, "   ")
                assertEquals("Original", state.warpProfiles.first().name)
                assertFalse(state.editWarpProfile(draft.copy(slotId = "missing")))
            }
            settle()
            onNodeWithText("Проверьте поля профиля WARP и повторите сохранение.").assertExists()
            val idle = state.warpConnectionSnapshot
            runOnIdle {
                state.warpRegistrationInProgress = true
                assertFalse(state.editWarpProfile(draft))
                state.warpRegistrationInProgress = false
                state.warpConnectionSnapshot = idle.copy(operationPending = true)
                assertFalse(state.editWarpProfile(draft))
                state.warpConnectionSnapshot = idle.copy(sessionPresent = true)
                assertFalse(state.editWarpProfile(draft))
            }
            settle()
            onNodeWithText("Отключите WARP перед изменением профиля.").assertExists()
            runOnIdle {
                state.warpConnectionSnapshot = idle
                assertTrue(state.editWarpProfile(draft))
                assertEquals(listOf("Edited", "Other"), state.warpProfileStore.load().map { it.name })
                state.deleteWarpProfile(other.id)
            }
            settle()
            assertEquals("Edited", state.warpProfileStore.load().single().name)
            assertEquals("warp-profile-${original.id}", state.preferencesStore.load().selectedServerId)
        }
    }

    @Test
    fun `stale server IDs cannot replace the persisted server selection`() {
        content(configure = { navigationState.openTab(DesktopTab.Servers) }) { state ->
            val initial = state.preferencesStore.load()
            runOnIdle {
                state.selectedDesktopServerId = null
                state.saveDesktopServerSelection()
                state.selectedDesktopServerId = "missing-region"
                state.saveDesktopServerSelection()
            }
            settle()
            assertEquals(initial, state.preferencesStore.load())
            assertNull(state.savedDesktopServerId)
            onNodeWithText("Сохранить выбор").assertIsNotEnabled()
        }
    }
}
