package ru.ozero.desktop

import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.WindowsRunRegistry

internal class DesktopLoginRollbackConcurrencyTest : MainDesktopActionFixture() {
    @Test
    fun `failed login registration preserves an independently saved setting`() {
        val state = desktop
        val original = state.userPreferences.copy(autoConnect = false)
        state.preferencesStore.save(original)
        val language = if (original.languageTag == "fr") "en" else "fr"
        var registrationAttempted = false
        val registry = object : WindowsRunRegistry {
            override fun put(name: String, command: String) {
                registrationAttempted = true
                state.preferencesStore.save(state.preferencesStore.load().copy(languageTag = language))
                throw IOException("registration failed")
            }

            override fun remove(name: String) = Unit
            override fun contains(name: String) = false
            override fun get(name: String): String? = null
        }
        state.installTestRegistry(registry, home)

        state.updateAutoStartPreference(true)

        assertTrue(registrationAttempted)
        assertFalse(state.autoStartManager.isEnabled())
        assertNotNull(state.autoStartError)
        assertEquals(original.copy(languageTag = language), state.preferencesStore.load())
    }
}
