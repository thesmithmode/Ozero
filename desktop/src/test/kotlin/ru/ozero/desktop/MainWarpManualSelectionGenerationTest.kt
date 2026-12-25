package ru.ozero.desktop

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.warp.DesktopWarpConnection

@OptIn(ExperimentalTestApi::class)
internal class MainWarpManualSelectionGenerationTest : MainAppContentFixture() {
    @ParameterizedTest
    @ValueSource(
        strings = [
            "restoring", "recovery", "export", "catalog commit", "removed row", "registration", "pending", "active",
        ],
    )
    fun `queued local WARP row selection respects stored catalog and preference ownership`(condition: String) {
        val selected = localWarpSlot("Fixture primary")
        val alternate = localWarpSlot("Fixture alternate")
        val slots = listOf(selected, alternate)
        content(destination = SettingsDestination.Warp, configure = {
            warpProfiles = slots
            warpProfileStore.save(slots)
            preferredWarpProfileId = selected.id
            userPreferences = userPreferences.copy(
                lastEngineId = WARP_ENGINE_ID,
                selectedServerId = WARP_PROFILE_ID_PREFIX + selected.id,
            )
            preferencesStore.save(userPreferences)
        }) { state ->
            val row = onNode(hasText(alternate.name) and hasClickAction())
            row.performScrollTo().assertIsEnabled()
            val queued = checkNotNull(row.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            runOnIdle {
                val previous = state.userPreferences
                val bytes = checkNotNull(state.preferencesStore.snapshot())
                val previousWarpSnapshot = state.warpConnectionSnapshot
                try {
                    when (condition) {
                        "restoring" -> state.desktopBackupRestoring = true
                        "recovery" -> state.desktopBackupRecoveryRequired = true
                        "export" -> state.desktopBackupBusy = true
                        "catalog commit" -> state.subscriptionCatalogCommitting = true
                        "registration" -> state.warpRegistrationInProgress = true
                        "pending" -> state.warpConnectionSnapshot = previousWarpSnapshot.copy(operationPending = true)
                        "active" -> {
                            state.warpConnectionSnapshot = previousWarpSnapshot.copy(
                                state = DesktopWarpConnection.State.VERIFIED,
                            )
                        }
                        "removed row" -> {
                            state.warpProfiles = listOf(selected)
                            state.warpProfileStore.save(state.warpProfiles)
                        }
                    }
                    queued()
                    assertEquals(previous, state.userPreferences)
                    assertArrayEquals(bytes, state.preferencesStore.snapshot())
                    assertEquals(selected.id, state.preferredWarpProfileId)
                    assertEquals(previous, state.preferencesStore.load())
                } finally {
                    state.warpConnectionSnapshot = previousWarpSnapshot
                    state.warpRegistrationInProgress = false
                    state.desktopBackupRestoring = false
                    state.desktopBackupRecoveryRequired = false
                    state.desktopBackupBusy = false
                    state.subscriptionCatalogCommitting = false
                    if (condition == "removed row") {
                        state.warpProfiles = slots
                        state.warpProfileStore.save(slots)
                    }
                }
            }
            settle()
            onNode(hasText(alternate.name) and hasClickAction()).performScrollTo().assertIsEnabled().performClick()
            settle()
            runOnIdle {
                assertEquals(WARP_PROFILE_ID_PREFIX + alternate.id, state.userPreferences.selectedServerId)
                assertEquals(alternate.id, state.preferredWarpProfileId)
                assertEquals(state.userPreferences, state.preferencesStore.load())
                assertEquals(slots.map { it.id }, state.warpProfileStore.load().map { it.id })
            }
        }
    }
}
