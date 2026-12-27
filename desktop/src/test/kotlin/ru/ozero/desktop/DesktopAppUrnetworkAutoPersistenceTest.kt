package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopPreferencesStore

internal class DesktopAppUrnetworkAutoPersistenceTest : MainDesktopActionFixture() {
    @Test
    fun `choosing Auto retains URnetwork priority`() {
        val store = DesktopPreferencesStore()
        with(desktop) {
            val original = userPreferences.copy(
                manualEngineId = "WARP",
                engineAutoPriority = listOf("WARP", "URNETWORK", "SINGBOX"),
            )
            userPreferences = original
            store.save(original)
            assertTrue(selectManualEngine(null) {})
            assertEquals(original.copy(manualEngineId = null), store.load())
        }
    }
}
