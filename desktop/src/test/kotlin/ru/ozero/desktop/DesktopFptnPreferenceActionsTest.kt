package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.fptn.FptnDesktopServer
import ru.ozero.desktop.engines.fptn.FptnDesktopToken
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.FptnDesktopServerSelection
import ru.ozero.desktop.vpn.core.DesktopVpnController.State
import ru.ozero.enginefptn.FptnBypassMethod

internal class DesktopFptnPreferenceActionsTest : MainDesktopActionFixture() {
    @Test
    fun `method selection persists only on successful write and respects busy state`() {
        with(desktop) {
            userPreferences =
                userPreferences.copy(languageTag = "en", ipv6Enabled = true, fptnBypassMethod = FptnBypassMethod.SNI)
            preferencesStore.save(userPreferences)
            val original = userPreferences
            val idle = fptnSnapshot
            fptnSnapshot = idle.copy(state = State.STARTING, operationPending = true)
            updateFptnBypassMethod(FptnBypassMethod.OBFUSCATION)
            assertEquals(original, preferencesStore.load())
            assertEquals(original, userPreferences)
            fptnSnapshot = idle

            blockWrites(DesktopPaths.current.preferences()) {
                updateFptnBypassMethod(FptnBypassMethod.OBFUSCATION)
                assertEquals(original, userPreferences)
                assertEquals(DesktopStrings.get("desktop_engine_fptn_bypass_save", "en"), fptnServerPreferenceError)
            }
            assertEquals(original, preferencesStore.load())
            updateFptnBypassMethod(FptnBypassMethod.OBFUSCATION)
            val expected = original.copy(fptnBypassMethod = FptnBypassMethod.OBFUSCATION)
            assertEquals(expected, userPreferences)
            assertEquals(expected, preferencesStore.load())
            assertNull(fptnServerPreferenceError)
        }
    }

    @Test
    fun `experimental preference save is all or nothing and can be retried`() {
        with(desktop) {
            userPreferences =
                userPreferences.copy(languageTag = "en", ipv6Enabled = true, fptnSniDomain = "fixture.example")
            preferencesStore.save(userPreferences)
            val original = userPreferences
            desktopBackupBusy = true
            updateFptnExperimentalSettings(false, true, 3, 7, false)
            assertEquals(original, preferencesStore.load())
            assertEquals(original, userPreferences)
            desktopBackupBusy = false
            desktopBackupRestoring = true
            updateFptnExperimentalSettings(false, true, 3, 7, false)
            assertEquals(original, preferencesStore.load())
            assertEquals(original, userPreferences)
            desktopBackupRestoring = false

            blockWrites(DesktopPaths.current.preferences()) {
                updateFptnExperimentalSettings(false, true, 3, 7, false)
                assertEquals(original, userPreferences)
                assertEquals(DesktopStrings.get("desktop_engine_fptn_settings_save", "en"), fptnServerPreferenceError)
            }
            assertEquals(original, preferencesStore.load())
            updateFptnExperimentalSettings(false, true, 3, 7, false)
            val expected = original.copy(
                fptnReconnectOnNetworkChange = false,
                fptnReconnectOnIpChange = true,
                fptnMaxReconnectAttempts = 3,
                fptnReconnectPauseSeconds = 7,
                fptnResetServerOnDisconnect = false,
            )
            assertEquals(expected, userPreferences)
            assertEquals(expected, preferencesStore.load())
            assertNull(fptnServerPreferenceError)
        }
    }

    @Test
    fun `server and automatic selection keep old preference and row after a write failure`() {
        val first = FptnDesktopServer("First", "first.example", 443, "first-fingerprint", null)
        val second = FptnDesktopServer("Second", "second.example", 443, "second-fingerprint", null)
        val stale = FptnDesktopServer("Stale", "stale.example", 443, "stale-fingerprint", null)
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "en")
            fptnToken = FptnDesktopToken(1, "fixture", "fixture", listOf(first, second))
            selectFptnServer(second)
            val selected = userPreferences
            assertEquals(FptnDesktopServerSelection.serverId(second), selected.fptnServerId)
            selectFptnServer(stale)
            assertEquals(selected, userPreferences)
            assertEquals(second, selectedFptnServer)

            blockWrites(DesktopPaths.current.preferences()) {
                selectFptnServer(first)
                assertEquals(selected, userPreferences)
                assertEquals(second, selectedFptnServer)
                assertEquals(DesktopStrings.get("desktop_engine_fptn_server_save", "en"), fptnServerPreferenceError)
                selectAutomaticFptnServer()
                assertEquals(selected, userPreferences)
                assertEquals(second, selectedFptnServer)
            }
            assertEquals(selected, preferencesStore.load())
            selectAutomaticFptnServer()
            val automatic = selected.copy(fptnServerId = null)
            assertEquals(automatic, preferencesStore.load())
            assertEquals(automatic, userPreferences)
            assertEquals(first, selectedFptnServer)
            assertNull(fptnServerPreferenceError)
        }
    }
}
