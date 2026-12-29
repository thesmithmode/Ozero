package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import java.awt.HeadlessException
import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopSplitTunnelMode
import ru.ozero.desktop.vpn.routing.DesktopRoutingConfigJson

@OptIn(ExperimentalTestApi::class)
internal class MainExportActionsTest : MainAppContentFixture() {
    @Test
    fun `copy and file export redact the filtered log and recover from an unavailable chooser`() {
        val output = home.resolve("selected.log")
        val copied = mutableListOf<String>()
        var clipboardBusy = true
        val entries = listOf(
            "2026-12-08T10:00:00Z INFO [WARP] ready",
            "2026-12-08T10:01:00Z ERROR [Desktop] failed token=private-detail",
        )
        content(SettingsDestination.Logs, configure = {
            desktopLogEntries = entries
            ui = ui.copy(
                chooseLogExportFile = { null },
                copyText = {
                    check(!clipboardBusy) { "Clipboard is busy" }
                    copied += it
                },
            )
        }) { state ->
            fun exportErrors() {
                click("Экспорт .log")
                click(onNodeWithTag("logs_share_level_ERROR"))
            }
            fun copyLevel(level: String) {
                click("Копировать")
                click(onNodeWithTag("logs_copy_level_$level"))
            }
            click(onNodeWithTag("logs_filter_ERROR"))
            exportErrors()
            assertNull(state.desktopLogActionMessage)
            runOnIdle { state.ui = state.ui.copy(chooseLogExportFile = { throw HeadlessException() }) }
            exportErrors()
            onNodeWithText("Не удалось сохранить файл журнала.").assertExists()
            copyLevel("ERROR")
            onNodeWithText("Не удалось скопировать журнал.").assertExists()
            runOnIdle { state.userPreferences = state.userPreferences.copy(languageTag = "en") }
            settle()
            onNodeWithText("Could not copy the log.").assertExists()
            awaitState { onAllNodesWithText("Не удалось скопировать журнал.").fetchSemanticsNodes().isEmpty() }
            onNodeWithText("Не удалось скопировать журнал.").assertDoesNotExist()
            runOnIdle { state.userPreferences = state.userPreferences.copy(languageTag = "ru") }
            settle()
            assertTrue(copied.isEmpty())
            clipboardBusy = false
            copyLevel("ERROR")
            onNodeWithText("Журнал скопирован в буфер обмена.").assertExists()
            val filtered = copied.single()
            assertTrue("failed" in filtered)
            assertFalse("ready" in filtered || "private-detail" in filtered)
            runOnIdle { state.ui = state.ui.copy(chooseLogExportFile = { home.toFile() }) }
            exportErrors()
            onNodeWithText("Не удалось сохранить файл журнала.").assertExists()
            runOnIdle { state.ui = state.ui.copy(chooseLogExportFile = { output.toFile() }) }
            exportErrors()
            onNodeWithText("Файл журнала сохранён.").assertExists()
            assertEquals("$filtered\n", Files.readString(output))
            copyLevel("TRACE")
            assertEquals(entries.first() + "\n" + filtered, copied.last())
            assertEquals(entries, state.desktopLogEntries)
        }
    }

    @Test
    fun `log file picker receives the selected language each time it opens`() {
        val languages = mutableListOf<String?>()
        content(SettingsDestination.Logs, configure = {
            desktopLogEntries = listOf("2026-12-08T10:00:00Z INFO [WARP] ready")
            ui = ui.copy(chooseLogExportFile = {
                languages += it
                null
            })
        }) { state ->
            runOnIdle { state.userPreferences = state.userPreferences.copy(languageTag = "ru") }
            settle()
            click("Экспорт .log")
            click(onNodeWithTag("logs_share_level_INFO"))
            runOnIdle { state.userPreferences = state.userPreferences.copy(languageTag = "en") }
            settle()
            click("Export .log")
            click(onNodeWithTag("logs_share_level_INFO"))
            assertEquals(listOf("ru", "en"), languages)
        }
    }

    @Test
    fun `failed LAN bypass preference write preserves the selected mode and exportable policy`() {
        var copied: String? = null
        content(configure = {
            navigationState.openTab(DesktopTab.SplitTunnel)
            ui = ui.copy(copyText = { throw HeadlessException() })
            preferencesStore.save(userPreferences)
        }) { state ->
            val bypass = onNodeWithTag("split_tunnel_bypass_lan")
            val original = state.userPreferences
            val policy = state.routingEditor.config
            blockWrites(DesktopPaths.current.preferences()) {
                click(bypass)
                onNodeWithText("Не удалось сохранить режим раздельного туннелирования.").assertExists()
                bypass.assertIsOff()
                assertEquals(original, state.userPreferences)
            }
            assertEquals(original, state.preferencesStore.load())
            click(bypass)
            bypass.assertIsOn()
            assertNull(state.splitTunnelError)
            assertEquals(DesktopSplitTunnelMode.BYPASS_LAN, state.preferencesStore.load().splitTunnelMode)
            click("Экспорт")
            onNodeWithText("Не удалось экспортировать правила маршрутизации.").assertExists()
            assertEquals(policy, state.routingEditor.config)
            runOnIdle { state.ui = state.ui.copy(copyText = { copied = it }) }
            click("Экспорт")
            onNodeWithText("Не удалось экспортировать правила маршрутизации.").assertDoesNotExist()
            onNodeWithText("JSON правил скопирован в буфер обмена.").assertExists()
            assertEquals(policy, DesktopRoutingConfigJson.fromJson(checkNotNull(copied)))
            click(bypass)
            bypass.assertIsOff()
            assertEquals(original, state.preferencesStore.load())
        }
    }
}
