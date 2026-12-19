package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsSelected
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
import ru.ozero.shared.routingui.SplitTunnelContentTags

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
            click("Ошибка")
            click("Экспорт .log")
            assertNull(state.desktopLogActionMessage)
            runOnIdle { state.ui = state.ui.copy(chooseLogExportFile = { throw HeadlessException() }) }
            click("Экспорт .log")
            onNodeWithText("Не удалось сохранить файл журнала.").assertExists()
            click("Копировать")
            onNodeWithText("Не удалось скопировать журнал.").assertExists()
            assertTrue(copied.isEmpty())
            clipboardBusy = false
            click("Копировать")
            onNodeWithText("Журнал скопирован в буфер обмена.").assertExists()
            val filtered = copied.single()
            assertTrue("failed" in filtered)
            assertFalse("ready" in filtered || "private-detail" in filtered)
            runOnIdle { state.ui = state.ui.copy(chooseLogExportFile = { home.toFile() }) }
            click("Экспорт .log")
            onNodeWithText("Не удалось сохранить файл журнала.").assertExists()
            runOnIdle { state.ui = state.ui.copy(chooseLogExportFile = { output.toFile() }) }
            click("Экспорт .log")
            onNodeWithText("Файл журнала сохранён.").assertExists()
            assertEquals("$filtered\n", Files.readString(output))
            click("Копировать всё")
            assertEquals(entries.first() + "\n" + filtered, copied.last())
            assertEquals(entries, state.desktopLogEntries)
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
            val prefix = SplitTunnelContentTags.MODE_SEGMENT_PREFIX
            val all = onNodeWithTag(prefix + "all")
            val bypass = onNodeWithTag(prefix + "bypass_lan")
            val original = state.userPreferences
            val policy = state.routingEditor.config
            blockWrites(DesktopPaths.current.preferences()) {
                click(bypass)
                onNodeWithText("Не удалось сохранить режим раздельного туннелирования.").assertExists()
                all.assertIsSelected()
                assertEquals(original, state.userPreferences)
            }
            assertEquals(original, state.preferencesStore.load())
            click(bypass)
            bypass.assertIsSelected()
            assertNull(state.splitTunnelError)
            assertEquals(DesktopSplitTunnelMode.BYPASS_LAN, state.preferencesStore.load().splitTunnelMode)
            click("Экспортировать")
            onNodeWithText("Не удалось экспортировать правила маршрутизации.").assertExists()
            assertEquals(policy, state.routingEditor.config)
            runOnIdle { state.ui = state.ui.copy(copyText = { copied = it }) }
            click("Экспортировать")
            onNodeWithText("Не удалось экспортировать правила маршрутизации.").assertDoesNotExist()
            onNodeWithText("JSON правил скопирован в буфер обмена.").assertExists()
            assertEquals(policy, DesktopRoutingConfigJson.fromJson(checkNotNull(copied)))
            click(all)
            all.assertIsSelected()
            assertEquals(original, state.preferencesStore.load())
        }
    }
}
