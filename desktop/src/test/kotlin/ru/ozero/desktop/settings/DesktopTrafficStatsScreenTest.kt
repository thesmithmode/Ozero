package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.warp.DesktopWarpConnection

@OptIn(ExperimentalTestApi::class)
class DesktopTrafficStatsScreenTest {
    private val now = System.currentTimeMillis()
    private val hour = 3_600_000L
    private val day = 24 * hour

    private fun session(
        id: String,
        engine: String,
        ageMs: Long,
        rx: Long?,
        tx: Long?,
        durationMs: Long,
        status: DesktopSessionStatus = DesktopSessionStatus.DISCONNECTED,
    ) = DesktopTrafficSession(
        id = id,
        engineId = engine,
        startedAt = now - ageMs - durationMs,
        endedAt = now - ageMs,
        rxBytes = rx,
        txBytes = tx,
        durationMs = durationMs,
        status = status,
    )

    private fun ComposeUiTest.scrollTo(text: String) {
        onNode(hasScrollToIndexAction()).performScrollToNode(hasText(text, substring = true))
    }

    private val stopped = DesktopWarpConnection.Snapshot(
        state = DesktopWarpConnection.State.STOPPED,
        operationPending = false,
        errorMessage = null,
        activeProfileName = null,
        peerHandshakeConfirmed = false,
        receivedBytes = null,
        sentBytes = null,
    )

    private val sessions = listOf(
        session("w1", "WARP", 2 * hour, 3L * 1024 * 1024, 512L * 1024, 2 * hour + 61_000),
        session("b1", "BYEDPI", 2 * day, 900L, 2048L, 75_000),
        session("s1", "SINGBOX", 3 * day, 5L * 1024 * 1024 * 1024, 7L * 1024 * 1024 * 1024 * 1024, 30_000),
        session("x1", "CUSTOMENGINE", 4 * day, null, null, 10_000, DesktopSessionStatus.FAILED),
    )

    @Test
    fun `statistics screen renders summaries, filters, sorting, and session actions`() = runComposeUiTest {
        val deleted = mutableListOf<String>()
        var cleared = 0
        setContent {
            Box(Modifier.size(900.dp, 4000.dp)) {
                OzeroDesktopTheme {
                    DesktopTrafficStatsScreen(
                        sessions = sessions,
                        liveWarpSnapshot = stopped,
                        liveEngineId = "byedpi",
                        error = "Не удалось сохранить историю",
                        onDeleteSession = { deleted += it },
                        onClearSessions = { cleared++ },
                    )
                }
            }
        }

        onNodeWithText("Сеанс BYEDPI активен", substring = true).assertExists()
        onNodeWithText("Не удалось сохранить историю").assertExists()
        onNodeWithText("4 сессий").assertExists()
        onNodeWithText("Счётчики трафика доступны для 3 из 4 сессий", substring = true).assertExists()

        onNode(hasText("BYEDPI") and hasClickAction()).performClick()
        onNodeWithText("1 сессий").assertExists()
        onNode(hasText("SINGBOX") and hasClickAction()).performClick()
        onNodeWithText("2 сессий").assertExists()
        onNode(hasText("BYEDPI") and hasClickAction()).performClick()
        onNodeWithText("Сбросить фильтры").performClick()
        onNodeWithText("4 сессий").assertExists()

        scrollTo("История сессий")
        onNodeWithText("История сессий", substring = true).performClick()
        scrollTo("Сеанс завершился с ошибкой")
        onNodeWithText("Сеанс завершился с ошибкой или приложение было закрыто.").assertExists()
        onNodeWithText("Счётчики трафика для этой сессии недоступны").assertExists()
        scrollTo("История сессий")

        for (label in listOf("Сначала старые", "По объёму трафика", "По длительности", "Сначала новые")) {
            onNodeWithText("↕ Сортировка").performClick()
            onNodeWithText(label, substring = true).performClick()
            waitForIdle()
        }

        onAllNodesWithText("×")[0].performClick()
        assertEquals(1, deleted.size)
        assertTrue(deleted.single() in sessions.map { it.id })

        onNodeWithText("Очистить").performClick()
        onNodeWithText("Очистить историю сессий?").assertExists()
        onNodeWithText("Отмена").performClick()
        assertEquals(0, cleared)
        onNodeWithText("Очистить").performClick()
        onAllNodesWithText("Очистить")[1].performClick()
        assertEquals(1, cleared)

        scrollTo("История сессий")
        onNodeWithText("История сессий", substring = true).performClick()
        scrollTo("Неделя")
        for (label in listOf("День", "Месяц", "Год", "Всё время", "Неделя")) {
            onNodeWithText(label).performClick()
            waitForIdle()
        }
    }

    @Test
    fun `statistics screen explains empty, unmeasured, and live WARP states`() = runComposeUiTest {
        var content by mutableStateOf(
            Triple(emptyList<DesktopTrafficSession>(), stopped, null as String?),
        )
        setContent {
            Box(Modifier.size(900.dp, 3000.dp)) {
                OzeroDesktopTheme {
                    DesktopTrafficStatsScreen(
                        sessions = content.first,
                        liveWarpSnapshot = content.second,
                        liveEngineId = content.third,
                    )
                }
            }
        }

        onNodeWithText("Нет сохранённых завершённых сессий", substring = true).assertExists()
        scrollTo("История сессий")
        onNodeWithText("История сессий", substring = true).performClick()
        scrollTo("Нет сохранённых сессий за выбранный период.")
        onNodeWithText("Нет сохранённых сессий за выбранный период.").assertExists()

        val activeWithoutCounters = stopped.copy(state = DesktopWarpConnection.State.ACTIVE_UNVERIFIED)
        content = Triple(
            listOf(session("u1", "MASQUE", hour, null, null, 5_000)),
            activeWithoutCounters,
            "WARP",
        )
        waitForIdle()
        scrollTo("Текущий WARP-сеанс подключён")
        onNodeWithText("Текущий WARP-сеанс подключён", substring = true).assertExists()
        scrollTo("runtime не предоставил счётчики трафика")
        onNodeWithText("runtime не предоставил счётчики трафика", substring = true).assertExists()

        content = Triple(
            content.first,
            activeWithoutCounters.copy(receivedBytes = 1500L, sentBytes = 20L),
            null,
        )
        waitForIdle()
        scrollTo("Текущий WARP-сеанс")
        onNodeWithText("Текущий WARP-сеанс").assertExists()
        onNodeWithText("↓ 1.5 KiB").assertExists()
        onNodeWithText("↑ 20 B").assertExists()
    }

    @Test
    fun `statistics screen states the exact measured traffic counter scope`() = runComposeUiTest {
        setContent {
            Box(Modifier.size(900.dp, 1200.dp)) {
                OzeroDesktopTheme {
                    DesktopTrafficStatsScreen(
                        sessions = emptyList(),
                        liveWarpSnapshot = stopped,
                    )
                }
            }
        }

        onNodeWithText(
            "Объёмы учитывают только сохранённые runtime-счётчики: WARP, суммарный " +
                "трафик Linux policy-TUN-сессии и отдельный ByeDPI. В policy-TUN-сессию " +
                "могут входить маршруты FPTN и URnetwork; разбивки по маршрутам нет.",
        ).assertExists()
    }

    @Test
    fun `changing timeframe clears the engine filter`() = runComposeUiTest {
        setContent {
            Box(Modifier.size(900.dp, 1200.dp)) {
                OzeroDesktopTheme {
                    DesktopTrafficStatsScreen(
                        sessions = listOf(
                            session("warp", "WARP", hour, 1024, 512, 10_000),
                            session("byedpi", "BYEDPI", 2 * hour, 2048, 1024, 20_000),
                        ),
                        liveWarpSnapshot = stopped,
                    )
                }
            }
        }

        onNode(hasText("BYEDPI") and hasClickAction()).performClick()
        onNodeWithText("1 сессий").assertExists()
        onNodeWithText("Месяц").performClick()

        onNodeWithText("2 сессий").assertExists()
        onNodeWithText("Сбросить фильтры").assertDoesNotExist()
    }

    @Test
    fun `verified live WARP counters appear without saved sessions`() = runComposeUiTest {
        setContent {
            Box(Modifier.size(900.dp, 1200.dp)) {
                OzeroDesktopTheme {
                    DesktopTrafficStatsScreen(
                        sessions = emptyList(),
                        liveWarpSnapshot = stopped.copy(
                            state = DesktopWarpConnection.State.VERIFIED,
                            receivedBytes = 4096,
                            sentBytes = 2048,
                        ),
                    )
                }
            }
        }

        onNodeWithText("Текущий WARP-сеанс").assertExists()
        onNodeWithText("↓ 4.0 KiB").assertExists()
        onNodeWithText("↑ 2.0 KiB").assertExists()
    }

    @Test
    fun `engine filters combine and session sorts reorder recent rows`() = runComposeUiTest {
        val sessions = listOf(
            session("new-warp", "WARP", hour, 100, 10, 10 * 60_000L),
            session("long-singbox", "SINGBOX", hour + 10 * 60_000L, 200, 20, 20 * 60_000L),
            session("old-byedpi", "BYEDPI", 2 * hour, 300, 30, 60_000L),
        )
        setContent {
            Box(Modifier.size(900.dp, 3000.dp)) {
                OzeroDesktopTheme {
                    DesktopTrafficStatsScreen(
                        sessions = sessions,
                        liveWarpSnapshot = stopped,
                    )
                }
            }
        }

        onNode(hasText("BYEDPI") and hasClickAction()).performClick()
        onNode(hasText("WARP") and hasClickAction()).performClick()
        onNodeWithText("2 сессий").assertExists()
        onNode(hasText("SINGBOX") and hasClickAction()).performClick()
        onNodeWithText("3 сессий").assertExists()
        onNode(hasText("BYEDPI") and hasClickAction()).performClick()
        onNodeWithText("2 сессий").assertExists()
        onNodeWithText("Сбросить фильтры").performClick()
        onNodeWithText("3 сессий").assertExists()

        scrollTo("История сессий")
        onNodeWithText("История сессий", substring = true).performClick()
        waitForIdle()

        fun rowTop(receivedBytesLabel: String): Float {
            val historyHeaderTop = onNodeWithText("История сессий", substring = true)
                .fetchSemanticsNode().boundsInRoot.top
            return onAllNodesWithText(receivedBytesLabel, substring = true)
                .fetchSemanticsNodes()
                .map { it.boundsInRoot.top }
                .filter { it > historyHeaderTop }
                .minOrNull() ?: error("No session row found for $receivedBytesLabel")
        }

        fun assertOrder(first: String, second: String, third: String) {
            assertTrue(rowTop(first) < rowTop(second), "$first should appear before $second")
            assertTrue(rowTop(second) < rowTop(third), "$second should appear before $third")
        }

        assertOrder("↓ 100 B", "↓ 200 B", "↓ 300 B")
        onNodeWithText("↕ Сортировка").performClick()
        onNodeWithText("По объёму трафика").performClick()
        waitForIdle()
        assertOrder("↓ 300 B", "↓ 200 B", "↓ 100 B")

        onNodeWithText("↕ Сортировка").performClick()
        onNodeWithText("По длительности").performClick()
        waitForIdle()
        assertOrder("↓ 200 B", "↓ 100 B", "↓ 300 B")

        onNodeWithText("↕ Сортировка").performClick()
        onNodeWithText("Сначала старые").performClick()
        waitForIdle()
        assertOrder("↓ 300 B", "↓ 200 B", "↓ 100 B")
    }
}
