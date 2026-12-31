package ru.ozero.desktop

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onNodeWithText
import java.io.IOException
import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeState
import ru.ozero.desktop.settings.DesktopAutoStartManager
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.WindowsRunRegistry

@OptIn(ExperimentalTestApi::class)
internal class MainSettingsSideEffectsTest : MainAppContentFixture() {
    private class Registry : WindowsRunRegistry {
        val commands = mutableMapOf<String, String>()
        var unavailable = false

        override fun put(name: String, command: String) {
            if (unavailable) throw IOException()
            commands[name] = command
        }

        override fun remove(name: String) {
            commands.remove(name)
        }

        override fun contains(name: String) = name in commands
        override fun get(name: String): String? = commands[name]
    }

    private val autoStart = isToggleable() and isEnabled() and !hasTestTag("desktop-ipv6-toggle")

    private fun DesktopAppState.settingsWithRegistry(registry: Registry) {
        val launcher = Files.createFile(home.resolve("Ozero VPN.exe"))
        launcher.toFile().setExecutable(true, true)
        val manager = DesktopAutoStartManager(
            osName = "Windows",
            launcherProvider = { launcher },
            windowsRunRegistry = registry,
        )
        val field = DesktopAppState::class.java.getDeclaredField("autoStartManager")
        field.isAccessible = true
        field.set(this, manager)
        assertSame(manager, autoStartManager)
        navigationState.openTab(DesktopTab.Settings)
    }

    @Test
    fun `singbox shows the latest dns or profile failure and does not restore an older error`() {
        val initial = DesktopUserPreferences(languageTag = "ru", dnsPresetId = "quad9", autoConnect = false)
        DesktopPreferencesStore().save(initial)
        content(SettingsDestination.Singbox) { state ->
            click(onNode(androidx.compose.ui.test.hasTestTag("singbox_advanced_settings_button")))
            blockWrites(DesktopPaths.current.preferences()) {
                click(singboxText("Google"))
                awaitMessage("Не удалось сохранить DNS-сервер.")
                assertNull(state.dnsSaveError)
                assertEquals(initial.dnsPresetId, state.userPreferences.dnsPresetId)
                val firstEvent = state.profileSaveErrorMessage.eventSequence
                click(singboxText("Google"))
                assertTrue(state.profileSaveErrorMessage.eventSequence > firstEvent)
                runOnIdle {
                    state.desktopBackupRestoring = true
                    state.singboxProfileChangeBlocked()
                }
                awaitMessage("Дождитесь завершения операции и отключите VPN перед сменой профиля sing-box.")
                val profileEvent = state.profileSaveErrorMessage.eventSequence
                runOnIdle { state.singboxProfileChangeBlocked() }
                assertTrue(state.profileSaveErrorMessage.eventSequence > profileEvent)
                runOnIdle { state.desktopBackupRestoring = false }
            }
            click(singboxText("Google"))
            assertEquals("google", state.preferencesStore.load().dnsPresetId)
            assertEquals(
                "Дождитесь завершения операции и отключите VPN перед сменой профиля sing-box.",
                state.profileSaveError,
            )
            blockWrites(DesktopPaths.current.preferences()) {
                click(singboxText("Quad9"))
                awaitMessage("Не удалось сохранить DNS-сервер.")
                assertEquals("Не удалось сохранить DNS-сервер.", state.profileSaveError)
            }
            click(singboxText("Quad9"))
            assertEquals("quad9", state.preferencesStore.load().dnsPresetId)
            assertNull(state.profileSaveError)
            assertNull(state.dnsSaveError)
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a failed settings write reverses the registry change before the next toggle`(initial: Boolean) {
        val registry = Registry()
        content(configure = {
            settingsWithRegistry(registry)
            if (initial) autoStartManager.enable()
            userPreferences = userPreferences.copy(autoConnect = initial)
            preferencesStore.save(userPreferences)
        }) { state ->
            runOnIdle { state.settingsScrollState.requestScrollToItem(6) }
            settle()
            val toggle = onNode(autoStart)
            val previous = registry.commands.toMap()
            blockWrites(DesktopPaths.current.preferences()) {
                click(toggle)
                assertEquals(previous, registry.commands)
                assertEquals(initial, state.userPreferences.autoConnect)
                assertEquals(initial, state.autoStartManager.isEnabled())
                onNodeWithText(checkNotNull(state.autoStartError)).assertExists()
                if (initial) toggle.assertIsOn() else toggle.assertIsOff()
            }
            assertEquals(initial, state.preferencesStore.load().autoConnect)
            click(toggle)
            assertNull(state.autoStartError)
            assertEquals(!initial, state.autoStartManager.isEnabled())
            assertEquals(!initial, state.preferencesStore.load().autoConnect)
            if (initial) toggle.assertIsOff() else toggle.assertIsOn()
        }
    }

    @Test
    fun `a new login registration cannot resurrect the startup attempt cancelled earlier in the same session`() {
        DesktopPreferencesStore().save(DesktopUserPreferences(autoConnect = true, manualEngineId = "WARP"))
        val registry = Registry()
        registry.commands[DesktopAutoStartManager.APP_VALUE_NAME] = "\"C:\\fixture\\old\\Ozero.exe\""
        content(configure = {
            settingsWithRegistry(registry)
            warpRuntimeSupport = warpRuntimeSupport.copy(state = DesktopWarpRuntimeState.CHECKING)
        }) { state ->
            assertFalse(state.autoConnectStartupHandled)
            runOnIdle { state.settingsScrollState.requestScrollToItem(6) }
            settle()
            val toggle = onNode(autoStart)
            click(toggle)
            toggle.assertIsOff()
            assertTrue(state.autoConnectStartupHandled)
            click(toggle)
            toggle.assertIsOn()
            runOnIdle { state.warpRuntimeSupport = windowsWarpSupport(serviceAvailable = false) }
            settle()
            mainClock.advanceTimeBy(11_000)
            settle()
            assertNull(state.autoStartError)
            assertFalse(state.autoConnectPending)
            assertTrue(state.preferencesStore.load().autoConnect)
        }
    }

    @Test
    fun `disabling a foreign login command preserves saved intent until an owned entry can be removed`() {
        val registry = Registry()
        val original = "existing"
        registry.commands[DesktopAutoStartManager.APP_VALUE_NAME] = original
        content(configure = {
            settingsWithRegistry(registry)
            userPreferences = userPreferences.copy(autoConnect = true)
            preferencesStore.save(userPreferences)
        }) { state ->
            runOnIdle { state.settingsScrollState.requestScrollToItem(6) }
            settle()
            val toggle = onNode(autoStart)
            val previous = state.preferencesStore.snapshot()
            toggle.assertIsOn()
            click(toggle)
            toggle.assertIsOn()
            assertArrayEquals(previous, state.preferencesStore.snapshot())
            assertEquals(original, registry.commands[DesktopAutoStartManager.APP_VALUE_NAME])
            val failure = "Это приложение не управляет записью Ozero в разделе Run Windows."
            assertEquals(failure, state.autoStartError)
            onNodeWithText(failure).assertExists()
            val originalPreferences = state.userPreferences
            runOnIdle { state.userPreferences = originalPreferences.copy(languageTag = "en") }
            settle()
            val english = "The Windows Run entry for Ozero is not managed by this application."
            assertEquals(english, state.autoStartError)
            onNodeWithText(english).assertExists()
            runOnIdle { state.userPreferences = originalPreferences }
            settle()
            assertEquals(failure, state.autoStartError)
            assertTrue(state.preferencesStore.load().autoConnect)
            runOnIdle {
                registry.commands[DesktopAutoStartManager.APP_VALUE_NAME] = "\"C:\\fixture\\old\\Ozero.exe\""
            }
            click(toggle)
            toggle.assertIsOff()
            assertTrue(registry.commands.isEmpty())
            assertFalse(state.preferencesStore.load().autoConnect)
            assertNull(state.autoStartError)
        }
    }

    @Test
    fun `a stale disabled preference does not replace or delete an existing login command`() {
        val registry = Registry()
        val original = "managed-launcher --existing-option"
        registry.commands[DesktopAutoStartManager.APP_VALUE_NAME] = original
        content(configure = { settingsWithRegistry(registry) }) { state ->
            runOnIdle { state.settingsScrollState.requestScrollToItem(6) }
            settle()
            val toggle = onNode(autoStart)
            assertFalse(state.userPreferences.autoConnect)
            blockWrites(DesktopPaths.current.preferences()) {
                click(toggle)
                toggle.assertIsOff()
                assertEquals(original, registry.commands[DesktopAutoStartManager.APP_VALUE_NAME])
                onNodeWithText(checkNotNull(state.autoStartError)).assertExists()
            }
            click(toggle)
            toggle.assertIsOff()
            assertFalse(state.preferencesStore.load().autoConnect)
            assertEquals(original, registry.commands[DesktopAutoStartManager.APP_VALUE_NAME])
            assertEquals(DesktopAutoStartManager.REGISTRATION_MISMATCH, state.autoStartError)
        }
    }

    @Test
    fun `an unlabelled launcher failure leaves preferences intact and a retry installs the command`() {
        val registry = Registry().apply { unavailable = true }
        content(configure = { settingsWithRegistry(registry) }) { state ->
            runOnIdle { state.settingsScrollState.requestScrollToItem(6) }
            settle()
            val toggle = onNode(autoStart)
            val before = state.preferencesStore.snapshot()
            click(toggle)
            toggle.assertIsOff()
            assertArrayEquals(before, state.preferencesStore.snapshot())
            onNodeWithText("Не удалось сохранить настройку запуска при входе.").assertExists()
            assertFalse(state.preferencesStore.load().autoConnect)
            assertTrue(registry.commands.isEmpty())
            registry.unavailable = false
            click(toggle)
            toggle.assertIsOn()
            assertEquals("\"${home.resolve("Ozero VPN.exe")}\"", registry.commands.values.single())
            assertTrue(state.preferencesStore.load().autoConnect)
            assertNull(state.autoStartError)
        }
    }

    @Test
    fun `queued priority moves respect a new boundary or a removed engine`() {
        content(SettingsDestination.AutoMode, configure = {
            userPreferences = userPreferences.copy(engineAutoPriority = listOf("FPTN", "OPERA"))
            preferencesStore.save(userPreferences)
        }) { state ->
            val down = onNode(hasContentDescription("Ниже") and isEnabled())
            blockWrites(DesktopPaths.current.preferences()) {
                click(down)
                onNodeWithText("Не удалось сохранить порядок Auto-режима.").assertExists()
                val original = state.userPreferences
                runOnIdle { state.userPreferences = original.copy(languageTag = "en") }
                settle()
                onNodeWithText("Could not save the Auto mode order.").assertExists()
                runOnIdle { state.userPreferences = original }
                settle()
                assertEquals(listOf("FPTN", "OPERA"), state.userPreferences.engineAutoPriority)
            }
            val queued = checkNotNull(down.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            val moved = listOf("OPERA", "FPTN")
            val replacement = state.userPreferences.copy(engineAutoPriority = listOf("OPERA"))
            runOnIdle {
                queued()
                assertEquals(moved, state.preferencesStore.load().engineAutoPriority)
                blockWrites(DesktopPaths.current.preferences()) {
                    queued()
                    assertNull(state.profileSaveError)
                    assertEquals(moved, state.userPreferences.engineAutoPriority)
                }
                state.preferencesStore.save(replacement)
                state.userPreferences = replacement
                queued()
            }
            settle()
            onNodeWithText("Не удалось сохранить порядок Auto-режима.").assertDoesNotExist()
            assertEquals(replacement, state.userPreferences)
            assertEquals(replacement, state.preferencesStore.load())
        }
    }

    @Test
    fun `a preference write failure never exposes the settings path and follows language changes`() {
        content(configure = { settingsWithRegistry(Registry()) }) { state ->
            blockWrites(DesktopPaths.current.preferences()) {
                runOnIdle { state.updateAutoStartPreference(true) }
                assertEquals("Не удалось сохранить настройку запуска при входе.", state.autoStartError)
                runOnIdle { state.userPreferences = state.userPreferences.copy(languageTag = "en") }
                assertEquals("Could not save the start at sign-in setting.", state.autoStartError)
                assertFalse(state.userPreferences.autoConnect)
            }
        }
    }
}
