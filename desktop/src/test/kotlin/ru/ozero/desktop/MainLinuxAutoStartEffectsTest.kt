package ru.ozero.desktop

import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.tooling.CompositionData
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.settings.DesktopAutoStartManager
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences

@EnabledOnOs(OS.LINUX)
@OptIn(ExperimentalTestApi::class, InternalComposeApi::class)
internal class MainLinuxAutoStartEffectsTest : MainOrchestrationFixture() {
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `launch preserves existing XDG entries and reports when it cannot enable autostart`(managed: Boolean) {
        val path = DesktopPaths.current.configHome.resolve("autostart/ozero.desktop")
        assertTrue(path.startsWith(home))
        Files.createDirectories(path.parent)
        val entry = "[Desktop Entry]\nExec=/example/Ozero\nX-Ozero-Managed=$managed\n"
        Files.writeString(path, entry)
        val preferences = DesktopUserPreferences(autoConnect = true, manualEngineId = "SINGBOX")
        DesktopPreferencesStore().save(preferences)
        DesktopAppTestFixture(home).use { fixture ->
            fixture.navigationState.openTab(DesktopTab.Settings)
            runComposeUiTest {
                mainClock.autoAdvance = false
                lateinit var data: CompositionData
                setContent {
                    data = currentComposer.compositionData
                    fixture.Content()
                }
                settle()
                val state = runOnIdle { data.rememberedAppState() }
                assertTrue(state.autoConnectAtLaunch)
                assertEquals(managed, state.autoStartManager.isEnabled())
                val error = state.autoStartManager.availabilityError()
                    ?: if (managed) {
                        DesktopAutoStartManager.REGISTRATION_MISMATCH
                    } else {
                        "Для Ozero уже есть сторонняя запись автозапуска XDG."
                    }
                assertEquals(error, state.autoStartError)
                runOnIdle { state.userPreferences = preferences.copy(languageTag = "en") }
                val english = when {
                    state.autoStartManager.availabilityError() != null ->
                        "To start at sign-in, install the Ozero package for Windows or Linux."
                    managed ->
                        "Start at sign-in is not registered for this Ozero installation. Check system startup settings."
                    else -> "An unmanaged XDG autostart entry already exists for Ozero."
                }
                assertEquals(english, state.autoStartError)
                assertNull(state.activeEngineId)
            }
        }
        assertEquals(entry, Files.readString(path))
        assertEquals(preferences, DesktopPreferencesStore().load())
    }
}
