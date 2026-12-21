package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import ru.ozero.desktop.engines.fptn.FptnDesktopServer
import ru.ozero.desktop.engines.fptn.FptnDesktopToken
import ru.ozero.desktop.settings.DesktopMasterDnsConfig
import ru.ozero.desktop.settings.DesktopMasqueSettings
import ru.ozero.desktop.settings.DesktopUserPreferences

internal class MainEngineStarterValidationTest : MainOrchestrationFixture() {
    @ParameterizedTest
    @CsvSource(
        "FPTN, Импортируйте токен и выберите сервер FPTN перед подключением.",
        "MASTERDNS, Добавьте конфигурацию MasterDNS перед подключением.",
        "OPERA, Закрепите сервер Opera перед подключением.",
        "MASQUE, Зарегистрируйте MASQUE-профиль перед подключением.",
        "URNETWORK, Подтвердите условия URnetwork перед Auto-подключением.",
    )
    fun `handover refuses incomplete engine configuration`(engine: String, expected: String) {
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState().apply {
                fptnToken = null
                selectedFptnServer = null
                masterDnsConfig = DesktopMasterDnsConfig()
                masqueSettings = DesktopMasqueSettings()
                userPreferences = DesktopUserPreferences()
            }
            assertEquals(expected, state.karingStartupSetupFailure(engine))
        }
    }

    @Test
    fun `configured MasterDNS and accepted URnetwork pass handover validation`() {
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState().apply {
                masterDnsConfig = DesktopMasterDnsConfig("[client]", listOf("192.0.2.1:53"))
                userPreferences = DesktopUserPreferences(urNetworkTermsAccepted = true)
            }
            assertNull(state.karingStartupSetupFailure("MASTERDNS"))
            assertNull(state.karingStartupSetupFailure("URNETWORK"))
            assertNull(state.karingStartupSetupFailure("WARP"))
        }
    }

    @Test
    fun `FPTN requires both token and server`() {
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            val server = FptnDesktopServer("Test", "example.org", 443, "fingerprint", null)
            val token = FptnDesktopToken(1, "user", "password", listOf(server))
            state.fptnToken = null
            state.selectedFptnServer = null
            val missing = state.karingStartupSetupFailure("FPTN")
            state.selectedFptnServer = server
            assertEquals(missing, state.karingStartupSetupFailure("FPTN"))
            state.fptnToken = token
            assertNull(state.karingStartupSetupFailure("FPTN"))
            state.selectedFptnServer = null
            assertEquals(missing, state.karingStartupSetupFailure("FPTN"))
        }
    }

    @Test
    fun `MasterDNS requires both configuration and resolvers`() {
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            state.masterDnsConfig = DesktopMasterDnsConfig("  ", listOf("192.0.2.1:53"))
            val missing = state.karingStartupSetupFailure("MASTERDNS")
            state.masterDnsConfig = DesktopMasterDnsConfig("[client]", emptyList())
            assertEquals(missing, state.karingStartupSetupFailure("MASTERDNS"))
            state.masterDnsConfig = DesktopMasterDnsConfig("[client]", listOf("192.0.2.1:53"))
            assertNull(state.karingStartupSetupFailure("MASTERDNS"))
        }
    }

    @Test
    fun `singbox requires a selected profile`() {
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            state.profile = null
            assertEquals(
                "Импортируйте профиль sing-box в настройках движка.",
                state.karingStartupSetupFailure("SINGBOX"),
            )
            state.profile = ru.ozero.desktop.engines.singbox.SingboxDesktopProfile.parse(
                cachedSource("Local").profiles.first().profileJson,
            )
            state.userPreferences = DesktopUserPreferences()
            assertNull(state.karingStartupSetupFailure("SINGBOX"))
        }
    }
}
