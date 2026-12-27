package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
    fun `browsing WARP settings never writes the manual engine`(initial: String) {
        val destination = if (initial == "WARP") SettingsDestination.Warp else SettingsDestination.Masque
        val other = if (initial == "WARP") SettingsDestination.Masque else SettingsDestination.Warp
        content(destination, configure = {
            userPreferences = userPreferences.copy(manualEngineId = initial)
            preferencesStore.save(userPreferences)
        }) { state ->
            blockWrites(DesktopPaths.current.preferences()) {
                for (page in listOf(other, destination)) {
                    runOnIdle { state.settingsDestination = page }
                    settle()
                    val tab = if (page == SettingsDestination.Warp) "warp_transport_awg" else "warp_transport_masque"
                    onNodeWithTag(tab).performClick()
                    settle()
                    onNodeWithTag(tab).assertIsSelected()
                    if (page == SettingsDestination.Warp) {
                        onNodeWithTag("warp_info_button").assertExists()
                    } else {
                        onNodeWithText("Зарегистрировать WARP").assertExists()
                    }
                    assertEquals(initial, state.userPreferences.manualEngineId)
                    assertNull(state.profileSaveError)
                }
            }
            assertEquals(initial, state.userPreferences.manualEngineId)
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
            awaitState { state.warpProfiles.size == 2 }
            assertEquals(1, state.warpImportSuccessCount)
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
            awaitMessage("Достигнут лимит сохранённых WARP-профилей.")
            assertEquals(1, state.warpImportSuccessCount)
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
                assertFalse(state.editWarpProfile(draft.copy(name = "   ")))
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
    fun `a queued profile action cannot mutate the WARP catalog after a session or restore has started`() {
        val original = localWarpSlot("Original")
        val second = localWarpSlot("Second")
        content(SettingsDestination.Warp, configure = {
            warpProfiles = listOf(original, second)
            warpProfileStore.save(warpProfiles)
            saveWarpProfileSelection(original.id)
        }) { state ->
            runOnIdle {
                val copy = state.createWarpProfileCopy
                val edit = state.editWarpProfile
                val delete = state.deleteWarpProfile
                val idle = state.warpConnectionSnapshot
                val draft = draftFromConfig(original.profile.config, original.id, "Edited")
                fun staleActionsMustNotWrite() {
                    copy()
                    assertFalse(edit(draft))
                    delete(original.id)
                    val expected = listOf(original, second).map { it.id to it.name }
                    assertEquals(expected, state.warpProfiles.map { it.id to it.name })
                    assertEquals(expected, state.warpProfileStore.load().map { it.id to it.name })
                    assertEquals(original.id, state.selectedWarpProfileId)
                }
                state.desktopBackupRestoring = true
                staleActionsMustNotWrite()
                state.desktopBackupRestoring = false
                state.warpConnectionSnapshot = idle.copy(sessionPresent = true)
                staleActionsMustNotWrite()
                state.warpConnectionSnapshot = idle
                delete(second.id)
                assertEquals(original.id, state.warpProfileStore.load().single().id)
            }
        }
    }

    @Test
    fun `failed WARP selection keeps the profile used by the next connection and can be retried`() {
        val previous = localWarpSlot("Previous")
        val requested = localWarpSlot("Requested")
        content(SettingsDestination.Warp, configure = {
            warpProfiles = listOf(previous, requested)
            saveWarpProfileSelection(previous.id)
        }) { state ->
            blockWrites(DesktopPaths.current.preferences()) {
                runOnIdle { state.saveWarpProfileSelection(requested.id) }
                settle()
                onNodeWithText("Не удалось сохранить выбранный WARP-профиль в настройках ПК.").assertExists()
                assertEquals(previous.id, state.selectedWarpProfileId)
                assertEquals(previous.id, state.savedWarpProfileId)
            }
            assertEquals("warp-profile-${previous.id}", state.preferencesStore.load().selectedServerId)
            runOnIdle { state.saveWarpProfileSelection(requested.id) }
            settle()
            assertEquals(requested.id, state.selectedWarpProfileId)
            assertEquals(requested.id, state.savedWarpProfileId)
            assertEquals("warp-profile-${requested.id}", state.preferencesStore.load().selectedServerId)
            assertNull(state.warpProfileError)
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
            onNodeWithTag(ru.ozero.desktop.settings.DESKTOP_GFVPN_SETTINGS_SCROLL_TEST_TAG).assertExists()
        }
    }
}
