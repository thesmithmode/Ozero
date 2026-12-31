package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.enginescore.settings.ByeDpiUiSettings

@OptIn(ExperimentalTestApi::class)
class DesktopByeDpiSettingsScreenUiTest {
    @Test
    fun `successful normalized save clears drafts while failed save retains them`() = runComposeUiTest {
        var current by mutableStateOf(DesktopByeDpiSettings(args = "-s1", dnsServers = listOf("9.9.9.9")))
        var saveError by mutableStateOf<String?>(null)
        var fail = true
        setContent {
            OzeroDesktopTheme {
                ByeDpiDesktopSettingsScreen(
                    availability = ByeDpiScreenAvailability(true, ""),
                    state = DesktopVpnController.State.STOPPED,
                    failure = null, operationPending = false, settings = current,
                    settingsError = saveError, settingsEditable = true,
                    onSaveSettings = {
                        if (fail) {
                            saveError = "save failed"
                        } else {
                            current = it
                            saveError = null
                        }
                    },
                    onConnect = {}, onDisconnect = {}, onOpenStrategy = {},
                )
            }
        }
        val args = onNodeWithTag("byedpi_args_field")
        val dns = onNodeWithTag("byedpi_dns_field")
        val save = onNodeWithTag("byedpi_save_btn")
        args.performScrollTo().performTextReplacement("  -s1  ")
        dns.performScrollTo().performTextReplacement("  9.9.9.9  ")
        save.performScrollTo().performClick()
        args.assertTextContains("  -s1  ")
        dns.assertTextContains("  9.9.9.9  ")
        onNodeWithText("save failed").assertExists()
        runOnIdle { fail = false }
        save.performScrollTo().performClick()
        args.assertTextContains("-s1")
        dns.assertTextContains("9.9.9.9")
        save.assertIsNotEnabled()
    }

    @Test
    fun `reset persists factory options without DNS edits and Auto removes override`() = runComposeUiTest {
        val original = DesktopByeDpiSettings(
            args = "-Kt,h -o2", hosts = listOf("example.org"),
            uiSettings = ByeDpiUiSettings.DEFAULT.copy(maxConnections = 256),
            dnsServers = listOf("9.9.9.9"),
        )
        var current by mutableStateOf(original)
        var back = 0
        setContent {
            OzeroDesktopTheme {
                ByeDpiDesktopSettingsScreen(
                    availability = ByeDpiScreenAvailability(true, ""),
                    state = DesktopVpnController.State.STOPPED,
                    failure = null,
                    operationPending = false,
                    settings = current,
                    settingsError = null,
                    settingsEditable = true,
                    onSaveSettings = { current = it },
                    onConnect = { error("Unexpected connect") },
                    onDisconnect = { error("Unexpected disconnect") },
                    onBack = { back++ },
                    onOpenStrategy = { error("Unexpected strategy") },
                )
            }
        }
        val reset = onNodeWithTag("byedpi_reset_btn")
        val save = onNodeWithTag("byedpi_save_btn")
        val dns = onNodeWithTag("byedpi_dns_field")
        onNodeWithText("Сохранённый override активен").assertExists()
        reset.assertIsEnabled()
        save.assertIsNotEnabled()
        dns.assertTextContains("9.9.9.9")
        onNodeWithText("Google").performScrollTo().performClick()
        dns.assertTextContains("8.8.8.8, 8.8.4.4")
        onNodeWithText("Есть несохранённые изменения").assertDoesNotExist()
        onNodeWithText("Фильтр hosts").assertDoesNotExist()
        reset.performScrollTo().performClick()
        val defaults = original.copy(args = DesktopByeDpiSettings.DEFAULT_ARGS, uiSettings = ByeDpiUiSettings.DEFAULT)
        runOnIdle { assertEquals(defaults, current) }
        reset.assertIsNotEnabled()
        onNodeWithText("Используется default: ${DesktopByeDpiSettings.DEFAULT_ARGS}").assertExists()
        dns.assertTextContains("8.8.8.8, 8.8.4.4")
        save.performScrollTo().performClick()
        runOnIdle { assertEquals(listOf("8.8.8.8", "8.8.4.4"), current.dnsServers) }
        dns.performScrollTo().performTextReplacement("8.8.8.8, invalid")
        save.performScrollTo().performClick()
        onNodeWithText("Не удалось сохранить DNS-сервер.").assertExists()
        runOnIdle { assertEquals(listOf("8.8.8.8", "8.8.4.4"), current.dnsServers) }
        dns.performScrollTo().performTextReplacement(" 192.0.2.1 ")
        onNodeWithText("Не удалось сохранить DNS-сервер.").assertDoesNotExist()
        save.performScrollTo().performClick()
        runOnIdle { assertEquals(listOf("192.0.2.1"), current.dnsServers) }
        onNodeWithTag("byedpi_dns_preset_auto").performScrollTo().performClick().assertIsSelected()
        save.performScrollTo().performClick()
        runOnIdle { assertEquals(defaults.copy(dnsServers = emptyList()), current) }
        save.assertIsNotEnabled()
        onNodeWithTag("byedpi_back").performClick()
        runOnIdle { assertEquals(1, back) }
    }

    @Test
    fun `strategies open in a constrained viewport without a separate availability message`() = runComposeUiTest {
        var opened = 0
        val reason = "ByeDPI full-tunnel use is unavailable on Windows"
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.height(300.dp)) {
                    ByeDpiDesktopSettingsScreen(
                        availability = ByeDpiScreenAvailability(false, reason),
                        state = DesktopVpnController.State.STOPPED,
                        failure = null,
                        operationPending = false,
                        settings = DesktopByeDpiSettings(),
                        settingsError = null,
                        settingsEditable = false,
                        onSaveSettings = {},
                        onConnect = { error("Settings must not connect") },
                        onDisconnect = { error("Settings must not disconnect") },
                        onOpenStrategy = { opened++ },
                    )
                }
            }
        }
        onNodeWithText(reason).assertDoesNotExist()
        onNodeWithTag("byedpi_dns_field").assertIsNotEnabled()
        onNodeWithTag("byedpi_dns_preset_auto").assertIsNotEnabled()
        onNodeWithText("Подбор стратегий").performScrollTo().assertIsDisplayed().performClick()
        runOnIdle { assertEquals(1, opened) }
    }
}
