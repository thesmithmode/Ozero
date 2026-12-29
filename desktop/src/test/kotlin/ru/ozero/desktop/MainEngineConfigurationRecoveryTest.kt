package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextReplacement
import java.nio.file.Files
import java.util.Base64
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DEFAULT_FPTN_SNI_DOMAIN
import ru.ozero.desktop.settings.DesktopByeDpiHostsMode
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.settings.DesktopByeDpiSettingsStore
import ru.ozero.desktop.settings.DesktopFptnTokenStore
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences

internal fun saveLocalFptnToken() {
    val token = """
        {"version":1,"username":"user","password":"synthetic-secret","servers":[
            {"name":"Offline","host":"node.example","port":443,
             "md5_fingerprint":"offline-fingerprint","country_code":"US"}
        ]}
    """.trimIndent()
    DesktopFptnTokenStore().save("fptn:${Base64.getEncoder().encodeToString(token.toByteArray())}")
}

@OptIn(ExperimentalTestApi::class)
internal class MainEngineConfigurationRecoveryTest : MainOrchestrationFixture() {
    @Test
    fun `each malformed engine file reports its own error and navigation preserves the original bytes`() {
        val paths = DesktopPaths.current
        val cases = listOf(
            Triple(paths.warpProfiles(), SettingsDestination.Warp, "Не удалось загрузить сохранённые WARP-профили."),
            Triple(paths.masqueProfile(), SettingsDestination.Masque, "Не удалось загрузить MASQUE-профиль."),
            Triple(paths.byeDpi(), SettingsDestination.ByeDpi, "Не удалось загрузить параметры ByeDPI."),
            Triple(paths.fptnToken(), SettingsDestination.Fptn, "Не удалось загрузить сохранённый FPTN-токен."),
        )
        for ((file, destination) in cases) {
            Files.createDirectories(file.parent)
            Files.writeString(file, "{invalid-${destination.name}")
        }
        app { fixture ->
            for ((file, destination, error) in cases) {
                runOnIdle { fixture.navigationState.openHomeDestination(destination) }
                settle()
                if (destination == SettingsDestination.Masque) click(onNodeWithTag("warp_transport_masque"))
                val actualError = runOnIdle {
                    when (destination) {
                        SettingsDestination.Warp -> renderedState.warpProfileError
                        SettingsDestination.Masque -> renderedState.masqueError
                        SettingsDestination.ByeDpi -> renderedState.byeDpiSettingsError
                        SettingsDestination.Fptn -> renderedState.fptnImportError
                        else -> throw IllegalStateException("Unexpected destination: $destination")
                    }
                }
                assertEquals(error, actualError)
                onNodeWithText(error).assertExists()
                when (destination) {
                    SettingsDestination.Fptn -> click(onNodeWithTag("fptn_back"))
                    SettingsDestination.ByeDpi -> click(onNodeWithTag("byedpi_back"))
                    else -> click(onNodeWithContentDescription("Назад"))
                }
                assertEquals(DesktopTab.Home, fixture.navigationState.selectedTabState.value)
                assertEquals("{invalid-${destination.name}", Files.readString(file))
            }
        }
    }

    @Test
    fun `ByeDPI save failure preserves the draft and existing hosts`() {
        val store = DesktopByeDpiSettingsStore()
        val original = DesktopByeDpiSettings(
            hostsMode = DesktopByeDpiHostsMode.BLACKLIST,
            hosts = listOf("first.example", "second.example"),
        )
        store.save(original)
        app(SettingsDestination.ByeDpi) {
            onNodeWithTag("byedpi_args_field").performTextReplacement("-Kt,h -o2")
            settle()
            blockWrites(DesktopPaths.current.byeDpi()) {
                click(onNodeWithTag("byedpi_save_btn"))
                onNodeWithText("Не удалось сохранить параметры ByeDPI.").assertExists()
                onNodeWithText("ByeDPI settings path is not a regular file").assertDoesNotExist()
            }
            assertEquals(original, store.load())
            click(onNodeWithTag("byedpi_save_btn"))
            onNodeWithText("Не удалось сохранить параметры ByeDPI.").assertDoesNotExist()
            assertEquals("-Kt,h -o2", store.load().args)
            assertEquals(original.hostsMode, store.load().hostsMode)
            assertEquals(original.hosts, store.load().hosts)
        }
    }

    @Test
    fun `FPTN token edit rejects invalid input and retries a failed save without replacing the original`() {
        saveLocalFptnToken()
        val store = DesktopFptnTokenStore()
        val original = requireNotNull(store.load()).rawToken
        val originalBytes = Files.readAllBytes(DesktopPaths.current.fptnToken())
        val replacementJson = """
            {"version":1,"username":"other","password":"synthetic-secret","servers":[
                {"name":"Second","host":"other.example","port":443,
                 "md5_fingerprint":"other-fingerprint","country_code":"US"}
            ]}
        """.trimIndent()
        val replacement = "fptn:${Base64.getEncoder().encodeToString(replacementJson.toByteArray())}"
        app(SettingsDestination.Fptn) {
            click(onNodeWithTag("fptn_token_edit"))
            val input = onNodeWithTag("fptn_token_field")
            input.performTextReplacement("fptn:invalid")
            click(onNodeWithTag("fptn_token_save"))
            onNodeWithText("Не удалось прочитать токен FPTN.").assertExists()
            assertArrayEquals(originalBytes, Files.readAllBytes(DesktopPaths.current.fptnToken()))
            assertEquals(original, requireNotNull(store.load()).rawToken)
            input.performTextReplacement("  $replacement  ")
            blockWrites(DesktopPaths.current.fptnToken()) {
                click(onNodeWithTag("fptn_token_save"))
                onNodeWithText("Не удалось сохранить токен FPTN.").assertExists()
            }
            assertArrayEquals(originalBytes, Files.readAllBytes(DesktopPaths.current.fptnToken()))
            assertEquals(original, requireNotNull(store.load()).rawToken)
            click(onNodeWithTag("fptn_token_save"))
            assertEquals(replacement, requireNotNull(store.load()).rawToken)
            onNodeWithTag("fptn_token_edit").assertExists()
        }
        app(SettingsDestination.Fptn) {
            onNodeWithTag("fptn_token_edit").assertExists()
            assertEquals(replacement, requireNotNull(store.load()).rawToken)
        }
    }

    @Test
    fun `FPTN domain editor rejects invalid input retries storage failure and persists the default reset`() {
        saveLocalFptnToken()
        val preferences = DesktopPreferencesStore()
        val initial = DesktopUserPreferences(manualEngineId = "FPTN")
        preferences.save(initial)
        app(SettingsDestination.Fptn) {
            click(onNodeWithTag("fptn_bypass_card"))
            val input = onNodeWithTag("fptn_sni_field")
            onNodeWithTag("fptn_sni_reset").assertIsEnabled()
            input.performTextReplacement("invalid..example")
            settle()
            click(onNodeWithTag("fptn_sni_save"))
            onNodeWithText("Укажите корректный домен SNI.").assertExists()
            assertEquals(initial, preferences.load())
            input.performTextReplacement("  valid.example  ")
            settle()
            blockWrites(DesktopPaths.current.preferences()) {
                click(onNodeWithTag("fptn_sni_save"))
                onNodeWithText("Не удалось сохранить домен SNI. Предыдущее значение сохранено.").assertExists()
            }
            assertEquals(initial, preferences.load())
            click(onNodeWithTag("fptn_sni_save"))
            assertEquals(initial.copy(fptnSniDomain = "valid.example"), preferences.load())
            onNodeWithTag("fptn_sni_save").assertIsEnabled()
            click(onNodeWithTag("fptn_sni_reset"))
            assertEquals(DEFAULT_FPTN_SNI_DOMAIN, preferences.load().fptnSniDomain)
            onNodeWithTag("fptn_sni_reset").assertIsEnabled()
        }
        assertEquals(initial, preferences.load())
    }
}
