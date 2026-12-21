package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore

internal class DesktopAppUrnetworkAutoPersistenceTest : MainDesktopActionFixture() {
    @Test
    fun `failed save preserves manual selection and consent until retry`() {
        val store = DesktopPreferencesStore()
        with(desktop) {
            val original = userPreferences.copy(
                manualEngineId = "WARP",
                engineAutoPriority = listOf("SINGBOX", "WARP", "BYEDPI"),
                urNetworkTermsAccepted = false,
            )
            userPreferences = original
            store.save(original)
            profileSaveError = "Previous save failed"
            blockWrites(DesktopPaths.current.preferences()) {
                assertFalse(enableUrnetworkAuto())
                assertEquals(original, userPreferences)
                assertEquals("Previous save failed", profileSaveError)
            }
            assertEquals(original, store.load())
            assertTrue(enableUrnetworkAuto())
            val expected = original.copy(
                manualEngineId = null,
                engineAutoPriority = listOf("SINGBOX", "WARP", "URNETWORK", "BYEDPI"),
                urNetworkTermsAccepted = true,
            )
            assertEquals(expected, userPreferences)
            assertEquals(expected, store.load())
            assertNull(profileSaveError)
        }
    }

    @Test
    fun `choosing Auto keeps an existing URnetwork position`() {
        val store = DesktopPreferencesStore()
        with(desktop) {
            val original = userPreferences.copy(
                manualEngineId = "WARP",
                engineAutoPriority = listOf("WARP", "URNETWORK", "SINGBOX"),
                urNetworkTermsAccepted = true,
            )
            userPreferences = original
            store.save(original)
            assertTrue(enableUrnetworkAuto())
            assertEquals(original.copy(manualEngineId = null), store.load())
            assertEquals(store.load(), userPreferences)
        }
    }
}
