package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextReplacement
import java.nio.file.Files
import java.util.Base64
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
                onNodeWithText(error).assertExists()
                click(onNodeWithContentDescription("Назад"))
                assertEquals(DesktopTab.Home, fixture.navigationState.selectedTabState.value)
                assertEquals("{invalid-${destination.name}", Files.readString(file))
            }
        }
    }

    @Test
    fun `ByeDPI filter validation and storage failures preserve the draft until a valid save`() {
        val store = DesktopByeDpiSettingsStore()
        store.save(DesktopByeDpiSettings())
        app(SettingsDestination.ByeDpi) {
            click("Только указанные домены")
            click("Сохранить параметры")
            onNodeWithText("Для списка разрешённых доменов укажите хотя бы один host.").assertExists()
            val hosts = onNode(hasSetTextAction() and hasText("Домены, по одному на строку"))
            hosts.performTextReplacement("first.example\nsecond.example\nfirst.example")
            settle()
            blockWrites(DesktopPaths.current.byeDpi()) {
                click("Сохранить параметры")
                onNodeWithText("ByeDPI settings path is not a regular file").assertExists()
            }
            assertEquals(DesktopByeDpiSettings(), store.load())
            click("Сохранить параметры")
            onNodeWithText("ByeDPI settings path is not a regular file").assertDoesNotExist()
            assertEquals(DesktopByeDpiHostsMode.WHITELIST, store.load().hostsMode)
            assertEquals(listOf("first.example", "second.example"), store.load().hosts)
            click("Исключить указанные домены")
            click("Сохранить параметры")
            assertEquals(DesktopByeDpiHostsMode.BLACKLIST, store.load().hostsMode)
        }
    }

    @Test
    fun `FPTN domain editor rejects invalid input retries storage failure and persists the default reset`() {
        saveLocalFptnToken()
        val preferences = DesktopPreferencesStore()
        val initial = DesktopUserPreferences(manualEngineId = "FPTN")
        preferences.save(initial)
        app(SettingsDestination.Fptn) {
            val input = onNodeWithTag("fptn_sni_field")
            onNodeWithTag("fptn_sni_reset").assertIsNotEnabled()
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
            onNodeWithTag("fptn_sni_save").assertIsNotEnabled()
            click(onNodeWithTag("fptn_sni_reset"))
            assertEquals(DEFAULT_FPTN_SNI_DOMAIN, preferences.load().fptnSniDomain)
            onNodeWithTag("fptn_sni_reset").assertIsNotEnabled()
        }
        assertEquals(initial, preferences.load())
    }
}
