package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.settings.DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY
import ru.ozero.desktop.settings.DesktopPaths

internal class MainEngineAutoSettingsTest : MainDesktopActionFixture() {
    @ParameterizedTest
    @ValueSource(strings = ["MASQUE", "MASTERDNS", "GFVPN"])
    fun `auto settings preserve order and saved state across failed writes`(id: String) {
        with(desktop) {
            val setEnabled = when (id) {
                "MASQUE" -> setMasqueAutoEnabled
                "MASTERDNS" -> setMasterDnsAutoEnabled
                else -> setGfVpnAutoEnabled
            }
            fun errorMessage() = when (id) {
                "MASQUE" -> masqueError
                "MASTERDNS" -> masterDnsError
                else -> gfVpnError
            }

            userPreferences = userPreferences.copy(engineAutoPriority = listOf("FPTN"))
            setEnabled(true)
            setEnabled(true)
            val enabled = listOf("FPTN", id)
            assertEquals(enabled, preferencesStore.load().engineAutoPriority)
            blockWrites(DesktopPaths.current.preferences()) {
                setEnabled(false)
                assertEquals(true, errorMessage() != null)
                assertEquals(enabled, userPreferences.engineAutoPriority)
            }
            setEnabled(false)
            assertNull(errorMessage())
            assertEquals(listOf("FPTN"), preferencesStore.load().engineAutoPriority)

            userPreferences = userPreferences.copy(engineAutoPriority = listOf(id))
            setEnabled(false)
            assertEquals(DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY, preferencesStore.load().engineAutoPriority)
        }
    }
}
