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
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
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
import ru.ozero.desktop.engines.warp.DesktopWarpConnection

@OptIn(ExperimentalTestApi::class)
class DesktopHistoryUiRecoveryTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `a filtered log recovers from refresh and export failures without exposing unselected entries`() =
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
            fun action(label: String) = onNode(hasClickAction() and hasText(label))
            action("Desktop").performClick()
            action("Ошибка").performClick()
            onNodeWithText("0 / 2").assertIsDisplayed()
            action("Копировать").assertIsNotEnabled()
            action("Экспорт .log").assertIsNotEnabled()
            val old = Files.move(file, file.resolveSibling("old.log"))
            Files.createDirectory(file)
            action("Обновить").performClick()
            onNodeWithText("Не удалось обновить журнал").assertIsDisplayed()
            onNodeWithText("0 / 2").assertIsDisplayed()
            Files.delete(file)
            Files.move(old, file)
            store.append(DesktopLogStore.Level.ERROR, "Desktop", "Сбой token=never-display-this")
            action("Обновить").performClick()
            onNodeWithText("Не удалось обновить журнал").assertDoesNotExist()
            onNodeWithText("1 / 3").assertIsDisplayed()
            action("Экспорт .log").assertIsEnabled().performClick()
            onNodeWithText("Ошибка записи файла").assertIsDisplayed()
            assertTrue(Files.isDirectory(destination))
            theme = DesktopColorMode.DARK
            Files.delete(destination)
            action("Экспорт .log").performClick()
            onNodeWithText("Файл сохранён").assertIsDisplayed()
            action("Копировать").performClick()
            runOnIdle {
                assertTrue(copied.contains("Сбой"))
                assertFalse(copied.contains("never-display-this"))
                assertFalse(copied.contains("Другая запись"))
                assertFalse(copied.contains("Запуск"))
                assertEquals("$copied\n", Files.readString(destination))
            }
            action("Очистить").performClick()
            action("Отмена").performClick()
            assertEquals(3, DesktopLogStore(file).readRecent().size)
            action("Очистить").performClick()
            action("Очистить журнал").performClick()
            onNodeWithText("0 / 0").assertIsDisplayed()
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
            val stopped = DesktopWarpConnection.Snapshot(
                state = DesktopWarpConnection.State.STOPPED, operationPending = false, errorMessage = null,
                activeProfileName = null, peerHandshakeConfirmed = false, receivedBytes = null, sentBytes = null,
            )
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f, 1.35f)) {
                    OzeroDesktopTheme(DesktopColorMode.LIGHT) {
                        Box(Modifier.size(460.dp, 740.dp)) {
                            DesktopTrafficStatsScreen(
                                sessions = sessions, liveWarpSnapshot = stopped, error = error,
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
            list.performScrollToNode(hasText("История сессий", substring = true))
            onNodeWithText("История сессий", substring = true).performClick()
            val remove = "desktop-traffic-session-delete-$interrupted"
            list.performScrollToNode(hasTestTag(remove))
            onNodeWithText("Сеанс завершился с ошибкой или приложение было закрыто.").assertExists()
            onNodeWithTag(remove).performClick()
            waitForIdle()
            assertEquals(first, DesktopTrafficStatsStore(file).load().single().id)

            fun clear() {
                list.performScrollToNode(hasText("Очистить"))
                onNodeWithText("Очистить").performClick()
                onAllNodesWithText("Очистить")[1].performClick()
                waitForIdle()
            }
            val old = Files.move(file, file.resolveSibling("old.json"))
            Files.createDirectory(file)
            clear()
            list.performScrollToNode(hasText("История не сохранена"))
            onNodeWithText("История не сохранена").assertIsDisplayed()
            assertEquals(first, store.load().single().id)
            Files.delete(file)
            Files.move(old, file)
            clear()
            assertTrue(DesktopTrafficStatsStore(file).load().isEmpty())
            list.performScrollToNode(hasText("Нет сохранённых сессий за выбранный период."))
            onNodeWithText("Нет сохранённых сессий за выбранный период.").assertIsDisplayed()
        }
}
