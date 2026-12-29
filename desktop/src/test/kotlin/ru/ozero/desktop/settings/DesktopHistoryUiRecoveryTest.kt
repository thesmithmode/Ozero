package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.runComposeUiTest
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.DesktopLogsScreen
import ru.ozero.desktop.OzeroDesktopTheme

@OptIn(ExperimentalTestApi::class)
class DesktopHistoryUiRecoveryTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `a log recovers from refresh and export failures while protecting secrets`() =
        runComposeUiTest {
            val file = directory.resolve("log/current.log")
            val store = DesktopLogStore(file)
            store.append(DesktopLogStore.Level.INFO, "Desktop", "Запуск")
            store.append(DesktopLogStore.Level.ERROR, "WARP", "Другая запись")
            val destination = Files.createDirectory(directory.resolve("export.log"))
            var entries by mutableStateOf(store.readRecent())
            var error by mutableStateOf<String?>(null)
            var message by mutableStateOf<String?>(null)
            var copied = ""
            var theme by mutableStateOf(DesktopColorMode.LIGHT)
            fun refresh() {
                try {
                    entries = store.readRecent()
                    error = null
                } catch (_: IOException) {
                    error = "Не удалось обновить журнал"
                }
            }
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f, 1.4f)) {
                    OzeroDesktopTheme(theme) {
                        DesktopLogsScreen(
                            modifier = Modifier.size(460.dp, 720.dp),
                            entries = entries, error = error, actionMessage = message,
                            logLocation = "current.log", onRefresh = ::refresh,
                            onClear = {
                                store.clear()
                                refresh()
                            },
                            onCopy = { copied = it },
                            onExport = { contents ->
                                message = try {
                                    DesktopLogExport.write(destination, contents)
                                    "Файл сохранён"
                                } catch (_: IOException) {
                                    "Ошибка записи файла"
                                }
                            },
                        )
                    }
                }
            }
            onNode(hasClickAction() and hasText("Desktop")).performClick()
            onNodeWithTag("logs_filter_ERROR").assertIsDisplayed().performClick()
            onNodeWithText("Запуск").assertDoesNotExist()
            val old = Files.move(file, file.resolveSibling("old.log"))
            Files.createDirectory(file)
            runOnIdle { refresh() }
            assertEquals("Не удалось обновить журнал", error)
            Files.delete(file)
            Files.move(old, file)
            store.append(DesktopLogStore.Level.ERROR, "Desktop", "Сбой token=never-display-this")
            runOnIdle { refresh() }
            onNodeWithText("Сбой", substring = true).assertExists()
            onNodeWithTag("logs_export_footer").performClick()
            onNodeWithTag("logs_share_level_ERROR").performClick()
            runOnIdle { assertEquals("Ошибка записи файла", message) }
            assertTrue(Files.isDirectory(destination))
            theme = DesktopColorMode.DARK
            Files.delete(destination)
            onNodeWithTag("logs_export_footer").performClick()
            onNodeWithTag("logs_share_level_ERROR").performClick()
            onNodeWithTag("logs_copy_menu").performClick()
            onNodeWithTag("logs_copy_level_ERROR").performClick()
            runOnIdle {
                assertEquals("Файл сохранён", message)
                assertTrue(copied.contains("Сбой"))
                assertFalse(copied.contains("never-display-this"))
                assertTrue(copied.contains("Другая запись"))
                assertFalse(copied.contains("Запуск"))
                assertEquals("$copied\n", Files.readString(destination))
            }
            onNodeWithTag("logs_clear_footer").performClick()
            assertTrue(DesktopLogStore(file).readRecent().isEmpty())
            assertTrue(Files.isRegularFile(destination))
        }

    @Test
    fun `recovered interrupted sessions can be removed and a failed clear is retried after storage returns`() =
        runComposeUiTest {
            val file = directory.resolve("stats/history.json")
            val now = System.currentTimeMillis()
            val original = DesktopTrafficStatsStore(file)
            val first = original.startSession("WARP", now - 60_000)
            original.updateTraffic(first, 1024, 2048)
            original.finishSession(first, now - 40_000)
            val interrupted = original.startSession("SINGBOX", now - 20_000)
            val store = DesktopTrafficStatsStore(file) { now }
            var sessions by mutableStateOf(store.load())
            assertEquals(DesktopSessionStatus.FAILED, sessions.single { it.id == interrupted }.status)
            var error by mutableStateOf<String?>(null)
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f, 1.35f)) {
                    OzeroDesktopTheme(DesktopColorMode.LIGHT) {
                        Box(Modifier.size(460.dp, 740.dp)) {
                            DesktopTrafficStatsScreen(
                                sessions = sessions, error = error,
                                onDeleteSession = {
                                    store.deleteSession(it)
                                    sessions = store.load()
                                },
                                onClearSessions = {
                                    try {
                                        store.clearCompleted()
                                        error = null
                                    } catch (_: IOException) {
                                        error = "История не сохранена"
                                    }
                                    sessions = store.load()
                                },
                            )
                        }
                    }
                }
            }
            val list = onNodeWithTag(DESKTOP_TRAFFIC_STATS_LIST_TEST_TAG)
            list.performScrollToNode(hasTestTag("sessions_toggle"))
            onNodeWithTag("sessions_toggle").performClick()
            val remove = "desktop-traffic-session-delete-$interrupted"
            list.performScrollToNode(hasTestTag(remove))
            onNodeWithText("Сеанс завершился с ошибкой или приложение было закрыто.").assertExists()
            onNodeWithTag(remove).performClick()
            waitForIdle()
            assertEquals(first, DesktopTrafficStatsStore(file).load().single().id)

            fun clear() {
                list.performScrollToNode(hasTestTag("clear_sessions"))
                onNodeWithTag("clear_sessions").performClick()
                onNodeWithText("Очистить").performClick()
                waitForIdle()
            }
            val old = Files.move(file, file.resolveSibling("old.json"))
            Files.createDirectory(file)
            mainClock.autoAdvance = false
            clear()
            mainClock.advanceTimeBy(300)
            onNodeWithText("История не сохранена").assertIsDisplayed()
            mainClock.autoAdvance = true
            assertEquals(first, store.load().single().id)
            Files.delete(file)
            Files.move(old, file)
            clear()
            assertTrue(DesktopTrafficStatsStore(file).load().isEmpty())
            list.performScrollToNode(hasText("0 сессий"))
            onNodeWithText("0 сессий").assertIsDisplayed()
            onNodeWithTag("clear_sessions").assertDoesNotExist()
            onNodeWithText("История не сохранена").assertDoesNotExist()
        }
}
