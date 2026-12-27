package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences

@OptIn(ExperimentalTestApi::class)
internal class MainUrnetworkPriorityRecoveryTest : MainOrchestrationFixture() {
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
