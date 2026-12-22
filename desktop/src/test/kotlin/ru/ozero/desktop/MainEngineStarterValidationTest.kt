package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import ru.ozero.desktop.engines.fptn.FptnDesktopServer
import ru.ozero.desktop.engines.fptn.FptnDesktopToken
import ru.ozero.desktop.settings.DesktopMasqueSettings
import ru.ozero.desktop.settings.DesktopUserPreferences

internal class MainEngineStarterValidationTest : MainOrchestrationFixture() {
    @ParameterizedTest
    @CsvSource(
        "FPTN, Импортируйте токен и выберите сервер FPTN перед подключением.",
        "OPERA, Закрепите сервер Opera перед подключением.",
        "MASQUE, Зарегистрируйте MASQUE-профиль перед подключением.",
        "URNETWORK, Подтвердите условия URnetwork перед Auto-подключением.",
    )
    fun `handover refuses incomplete engine configuration`(engine: String, expected: String) {
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState().apply {
                fptnToken = null
                selectedFptnServer = null
                masqueSettings = DesktopMasqueSettings()
                userPreferences = DesktopUserPreferences()
            }
            assertEquals(expected, state.karingStartupSetupFailure(engine))
        }
    }

    @Test
    fun `accepted URnetwork passes handover validation`() {
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState().apply {
                userPreferences = DesktopUserPreferences(urNetworkTermsAccepted = true)
            }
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
