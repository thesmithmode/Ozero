package ru.ozero.desktop

import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.tooling.CompositionData
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.settings.DesktopAutoStartManager
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.captureXdgDisableReceipt
import ru.ozero.desktop.settings.runPendingXdgDisableCrashChild

@EnabledOnOs(OS.LINUX)
@OptIn(ExperimentalTestApi::class, InternalComposeApi::class)
internal class MainLinuxPendingDisableRecoveryTest : MainOrchestrationFixture() {
    @ParameterizedTest
    @ValueSource(strings = ["pending", "manual-identical", "replaced-identical"])
    fun `actual startup reconciles explicit pending disable and preserves unrelated identical entry`(scenario: String) {
        val fakePackage = home.resolve("fixture-package")
        val fakeRuntime = Files.createDirectories(fakePackage.resolve("lib/runtime"))
        val fakeLauncher = fakePackage.resolve("bin/Ozero")
        Files.createDirectories(fakeLauncher.parent)
        Files.writeString(fakeLauncher, "Synthetic executable - never launched")
        assertTrue(fakeLauncher.toFile().setExecutable(true, true))
        val config = DesktopPaths.current.configHome
        assertTrue(config.startsWith(home))
        val entry = config.resolve("autostart/ozero.desktop")
        val fakeManager = DesktopAutoStartManager("Linux", { fakeLauncher }, { config })
        fakeManager.enable()
        val original = Files.readAllBytes(entry)
        val store = DesktopPreferencesStore()
        val disabled = DesktopUserPreferences(autoConnect = false, manualEngineId = "SINGBOX")
        store.save(disabled.copy(autoConnect = true))
        when (scenario) {
            "pending" -> {
                // Actual user-toggle persistence boundary, abruptly halted before removal.
                runPendingXdgDisableCrashChild(fakeLauncher, config, DesktopPaths.current.preferences())
            }
            "replaced-identical" -> {
                val receipt = checkNotNull(fakeManager.captureXdgDisableReceipt())
                store.save(disabled, onboardingPending = false, pendingDisable = receipt)
                store.pendingAutoStartDisable.confirmDurable(receipt)
            }
            else -> store.save(disabled)
        }
        if (scenario == "replaced-identical") {
            val replacement = Files.createTempFile(entry.parent, "fixture-replacement-", ".tmp")
            Files.write(replacement, original)
            Files.move(replacement, entry, StandardCopyOption.REPLACE_EXISTING)
        }
        val previousRuntime = System.getProperty("java.home")
        try {
            System.setProperty("java.home", fakeRuntime.toString())
            assertEquals(fakeLauncher, DesktopAutoStartManager.defaultPackagedLauncher("Linux"))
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
                    assertFalse(state.autoConnectAtLaunch)
                    assertFalse(state.userPreferences.autoConnect)
                    assertNull(state.preferencesStore.pendingAutoStartDisable.read())
                    if (scenario == "pending") {
                        assertFalse(Files.exists(entry))
                        assertFalse(state.autoStartManager.isEnabled())
                    } else {
                        assertArrayEquals(original, Files.readAllBytes(entry))
                    }
                }
            }
        } finally {
            System.setProperty("java.home", previousRuntime)
        }
        assertEquals(disabled, DesktopPreferencesStore().load())
    }

    @Test
    fun `explicit normal Linux toggle removes entry and retires pending receipt`() {
        val fakePackage = home.resolve("fixture-package")
        val fakeRuntime = Files.createDirectories(fakePackage.resolve("lib/runtime"))
        val launcher = fakePackage.resolve("bin/Ozero")
        Files.createDirectories(launcher.parent)
        Files.writeString(launcher, "Synthetic executable - never launched")
        assertTrue(launcher.toFile().setExecutable(true, true))
        val config = DesktopPaths.current.configHome
        assertTrue(config.startsWith(home))
        val entry = config.resolve("autostart/ozero.desktop")
        DesktopPreferencesStore().save(DesktopUserPreferences(autoConnect = false, manualEngineId = "SINGBOX"))
        val previousRuntime = System.getProperty("java.home")
        try {
            System.setProperty("java.home", fakeRuntime.toString())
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
                    runOnIdle {
                        state.updateAutoStartPreference(true)
                        assertTrue(state.userPreferences.autoConnect)
                        assertTrue(Files.exists(entry))
                        state.updateAutoStartPreference(false)
                        assertFalse(state.userPreferences.autoConnect)
                        assertNull(state.autoStartError)
                        assertNull(state.preferencesStore.pendingAutoStartDisable.read())
                        assertFalse(Files.exists(entry))
                        assertFalse(state.preferencesStore.load().autoConnect)
                    }
                }
            }
        } finally {
            System.setProperty("java.home", previousRuntime)
        }
    }
}
