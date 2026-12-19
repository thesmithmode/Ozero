package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import java.io.IOException

@OptIn(ExperimentalTestApi::class)
internal class DesktopAppEngineSelectionTest : MainAppContentFixture() {
    @Test
    fun `settings engine selection clears stale home failure after a successful save`() {
        val store = DesktopPreferencesStore()
        store.save(DesktopUserPreferences(manualEngineId = "SINGBOX"))
        content(configure = {
            profileError = "Auto failure"
            warpProfileError = "WARP failure"
        }) { state ->
            click("Настройки")
            val byeDpi = onNodeWithTag("desktop-settings-engine-byedpi")
            blockWrites(ru.ozero.desktop.settings.DesktopPaths.current.preferences()) {
                click(byeDpi)
                assertEquals("Auto failure", state.profileError)
                assertNotNull(state.profileSaveError)
                assertThrows(IOException::class.java) { store.load() }
            }
            assertEquals("SINGBOX", store.load().manualEngineId)
            click(byeDpi)
            assertEquals("BYEDPI", store.load().manualEngineId)
            assertNull(state.profileError)
            assertNull(state.warpProfileError)
            click(onNodeWithTag("desktop-settings-engine-auto"))
            assertNull(store.load().manualEngineId)
        }
    }
}
