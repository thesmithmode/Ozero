package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences

@OptIn(ExperimentalTestApi::class)
internal class MainUrnetworkPriorityRecoveryTest : MainOrchestrationFixture() {
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `an older priority gains URnetwork only on explicit successful save`(accepted: Boolean) {
        val store = DesktopPreferencesStore()
        val before = DesktopUserPreferences(
            manualEngineId = "WARP",
            engineAutoPriority = listOf("FPTN", "WARP", "SINGBOX", "OPERA"),
            urNetworkTermsAccepted = accepted,
            languageTag = "fr-CA",
        )
        store.save(before)
        val add = "Ajouter URnetwork après WARP"
        val after = before.copy(
            manualEngineId = null,
            engineAutoPriority = listOf("FPTN", "WARP", "URNETWORK", "SINGBOX", "OPERA"),
            urNetworkTermsAccepted = true,
        )
        app(SettingsDestination.AutoMode) {
            onNodeWithText(add).assertIsEnabled()
            assertEquals(before, store.load())
            if (!accepted) {
                click(add)
                click("Отмена")
                assertEquals(before, store.load())
                click(add)
            }
            val confirm = if (accepted) onNodeWithText(add) else onNodeWithTag("urnetwork_accept_terms")
            blockWrites(DesktopPaths.current.preferences()) {
                click(confirm)
                if (accepted) {
                    onNodeWithText("Impossible d’enregistrer le mode Auto.").assertExists()
                    onNodeWithText("Условия URnetwork").assertDoesNotExist()
                } else {
                    onNodeWithText("Не удалось сохранить подтверждение условий.").assertExists()
                    onNodeWithText("Условия URnetwork").assertExists()
                }
            }
            assertEquals(before, store.load())
            click(confirm)
            onNodeWithText(add).assertDoesNotExist()
            onNodeWithText("Условия URnetwork").assertDoesNotExist()
            assertEquals(after, store.load())
        }
        app(SettingsDestination.AutoMode) {
            onNodeWithText(add).assertDoesNotExist()
            onNodeWithText("Si WARP ne démarre pas", substring = true).assertExists()
            assertEquals(after, store.load())
        }
    }

    @Test
    fun `a custom priority without WARP is left alone`() {
        val store = DesktopPreferencesStore()
        val before = DesktopUserPreferences(
            engineAutoPriority = listOf("FPTN", "SINGBOX"),
            languageTag = "fr-CA",
        )
        store.save(before)
        app(SettingsDestination.AutoMode) {
            onNodeWithText("Ajouter URnetwork après WARP").assertDoesNotExist()
            onNodeWithText("URnetwork en secours de WARP").assertDoesNotExist()
        }
        assertEquals(before, store.load())
    }
}
