package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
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

    private fun ComposeUiTest.scrollToEnd(listState: LazyListState) {
        mainClock.advanceTimeByFrame()
        listState.dispatchRawDelta(100_000f)
        mainClock.advanceTimeByFrame()
    }

    private fun ComposeUiTest.scrollToStart(listState: LazyListState) {
        listState.dispatchRawDelta(-100_000f)
        mainClock.advanceTimeByFrame()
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
    fun `large text stacks received and sent totals`() = runComposeUiTest {
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, fontScale = 1.5f)) {
                OzeroDesktopTheme {
                    Box(Modifier.size(480.dp, 900.dp)) {
                        DesktopTrafficStatsScreen(
                            sessions = listOf(sessions.first()),
                            liveWarpSnapshot = stopped,
                            error = null,
                        )
                    }
                }
            }
        }

        val received = onNodeWithText("↓ 3.0 MiB").fetchSemanticsNode().boundsInRoot
        val sent = onNodeWithText("↑ 512.0 KiB").fetchSemanticsNode().boundsInRoot
        assertTrue(received.bottom <= sent.top)
        assertEquals(received.left, sent.left)
    }

    @Test
    fun `statistics screen renders summaries, filters, sorting, and session actions`() = runComposeUiTest {
        val deleted = mutableListOf<String>()
        var cleared = 0
        val listState = LazyListState()
        setContent {
            Box(Modifier.size(900.dp, 4000.dp)) {
                OzeroDesktopTheme {
                    DesktopTrafficStatsScreen(
                        listState = listState,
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

        onNodeWithText(
            "Сеанс BYEDPI активен. После завершения в истории появятся длительность и доступные счётчики трафика.",
        ).assertExists()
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

        scrollToEnd(listState)
        onNodeWithText("История сессий", substring = true).performClick()
        onNodeWithText("⌃ История сессий", substring = true).assertExists()
        scrollToEnd(listState)
        onNodeWithText("Сеанс завершился с ошибкой или приложение было закрыто.").assertExists()
        onNodeWithText("Счётчики трафика для этой сессии недоступны").assertExists()
        scrollToStart(listState)

        for (label in listOf("Сначала старые", "По объёму трафика", "По длительности", "Сначала новые")) {
            onNodeWithText("↕ Сортировка").performSemanticsAction(SemanticsActions.OnClick)
            onNodeWithText(label, substring = true).performSemanticsAction(SemanticsActions.OnClick)
            waitForIdle()
        }

        scrollToEnd(listState)
        onNodeWithTag(DESKTOP_TRAFFIC_STATS_LIST_TEST_TAG)
            .performScrollToNode(hasTestTag("desktop-traffic-session-delete-s1"))
        onNodeWithTag("desktop-traffic-session-delete-s1").performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(1, deleted.size)
        assertTrue(deleted.single() in sessions.map { it.id })

        onNodeWithText("Очистить").performClick()
        onNodeWithText("Очистить историю сессий?").assertExists()
        onNodeWithText("Отмена").performClick()
        assertEquals(0, cleared)
        onNodeWithText("Очистить").performClick()
        onAllNodesWithText("Очистить")[1].performClick()
        assertEquals(1, cleared)

        scrollToStart(listState)
        onNodeWithText("История сессий", substring = true).performClick()
        scrollToStart(listState)
        for (label in listOf("1д", "30д", "1г", "Всё", "7д")) {
            onNodeWithText(label).performClick()
            waitForIdle()
        }
    }

    @Test
    fun `statistics screen explains empty, unmeasured, and live WARP states`() = runComposeUiTest {
        var content by mutableStateOf(
            Triple(emptyList<DesktopTrafficSession>(), stopped, null as String?),
        )
        val listState = LazyListState()
        setContent {
            Box(Modifier.size(900.dp, 3000.dp)) {
                OzeroDesktopTheme {
                    DesktopTrafficStatsScreen(
                        listState = listState,
                        sessions = content.first,
                        liveWarpSnapshot = content.second,
                        liveEngineId = content.third,
                    )
                }
            }
        }

        onNodeWithText("Нет сохранённых завершённых сессий", substring = true).assertExists()
        scrollToEnd(listState)
        onNodeWithText("История сессий", substring = true).performClick()
        scrollToEnd(listState)
        onNodeWithText("Нет сохранённых сессий за выбранный период.").assertExists()

        val activeWithoutCounters = stopped.copy(state = DesktopWarpConnection.State.ACTIVE_UNVERIFIED)
        content = Triple(
            listOf(session("u1", "MASQUE", hour, null, null, 5_000)),
            activeWithoutCounters,
            "WARP",
        )
        waitForIdle()
        scrollToStart(listState)
        onNodeWithText("Текущий WARP-сеанс подключён", substring = true).assertExists()
        scrollToStart(listState)
        onNodeWithText("runtime не предоставил счётчики трафика", substring = true).assertExists()

        content = Triple(
            content.first,
            activeWithoutCounters.copy(receivedBytes = 1500L, sentBytes = 20L),
            null,
        )
        waitForIdle()
        scrollToStart(listState)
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
    fun `unknown counters never look like measured zero traffic`() = runComposeUiTest {
        var history by mutableStateOf(listOf(session("unknown", "FPTN", hour, null, null, 30_000)))
        setContent {
            Box(Modifier.size(560.dp, 800.dp)) {
                OzeroDesktopTheme {
                    DesktopTrafficStatsScreen(sessions = history, liveWarpSnapshot = stopped)
                }
            }
        }
        onNodeWithText("↓ —").assertExists()
        onNodeWithText("↑ —").assertExists()
        onNodeWithText("↓ 0 B").assertDoesNotExist()
        onNodeWithText("Объём данных не подменяется нулями.", substring = true).assertExists()
        history = listOf(session("zero", "FPTN", hour, 0L, 0L, 30_000))
        waitForIdle()
        onNodeWithText("↓ 0 B").assertExists()
        onNodeWithText("↑ 0 B").assertExists()
        onNodeWithText("↓ —").assertDoesNotExist()
    }

    @Test
    fun `deleting the last filtered session reveals the remaining history`() = runComposeUiTest {
        var remaining by mutableStateOf(sessions.take(2))
        val listState = LazyListState()
        setContent {
            Box(Modifier.size(900.dp, 1800.dp)) {
                OzeroDesktopTheme {
                    DesktopTrafficStatsScreen(
                        listState = listState,
                        sessions = remaining,
                        liveWarpSnapshot = stopped,
                        onDeleteSession = { id -> remaining = remaining.filterNot { it.id == id } },
                    )
                }
            }
        }
        onNode(hasText("BYEDPI") and hasClickAction()).performClick()
        scrollToEnd(listState)
        onNodeWithText("История сессий", substring = true).performClick()
        onNodeWithTag(DESKTOP_TRAFFIC_STATS_LIST_TEST_TAG)
            .performScrollToNode(hasTestTag("desktop-traffic-session-delete-b1"))
        onNodeWithTag("desktop-traffic-session-delete-b1").performSemanticsAction(SemanticsActions.OnClick)
        waitForIdle()
        scrollToStart(listState)
        onNodeWithText("1 сессий").assertExists()
        onNodeWithText("↓ 3.0 MiB").assertExists()
        onNodeWithText("Сбросить фильтры").assertDoesNotExist()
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
        onNodeWithText("30д").performClick()

        onNodeWithText("2 сессий").assertExists()
        onNodeWithText("Сбросить фильтры").assertDoesNotExist()
    }

    @Test
    fun `screen matrix recovers from load failure and updates partial stats across timeframes`() = runComposeUiTest {
        var content by mutableStateOf<Triple<List<DesktopTrafficSession>, String?, DesktopWarpConnection.Snapshot>>(
            Triple(emptyList<DesktopTrafficSession>(), "Не удалось загрузить историю", stopped),
        )
        setContent {
            Box(Modifier.size(900.dp, 1800.dp)) {
                OzeroDesktopTheme {
                    DesktopTrafficStatsScreen(
                        sessions = content.first,
                        error = content.second,
                        liveWarpSnapshot = content.third,
                    )
                }
            }
        }

        onNodeWithText("Не удалось загрузить историю").assertExists()
        onNodeWithText("Нет сохранённых завершённых сессий", substring = true).assertExists()

        content = Triple(
            listOf(
                session("recent-measured", "BYEDPI", hour, 1024, 512, 60_000),
                session("older-unmeasured", "MASQUE", 10 * day, null, null, 30_000),
            ),
            null,
            stopped.copy(
                state = DesktopWarpConnection.State.VERIFIED,
                receivedBytes = 2048,
                sentBytes = 512,
            ),
        )
        waitForIdle()

        onNodeWithText("Не удалось загрузить историю").assertDoesNotExist()
        onNodeWithText("Текущий WARP-сеанс").assertExists()
        onNodeWithText("1 сессий").assertExists()

        onNodeWithText("Всё").performClick()
        onNodeWithText("2 сессий").assertExists()
        onNodeWithText("Счётчики трафика доступны для 1 из 2 сессий", substring = true).assertExists()

        onNode(hasText("MASQUE") and hasClickAction()).performClick()
        onNodeWithText("История содержит 1 сессий, но runtime не предоставил счётчики трафика", substring = true)
            .assertExists()

        onNodeWithText("1д").performClick()
        onNodeWithText("1 сессий").assertExists()
        onNodeWithText("Сбросить фильтры").assertDoesNotExist()
        onNodeWithText("Счётчики трафика доступны для 1 из 2 сессий", substring = true).assertDoesNotExist()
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
        val listState = LazyListState()
        setContent {
            Box(Modifier.size(900.dp, 3000.dp)) {
                OzeroDesktopTheme {
                    DesktopTrafficStatsScreen(
                        listState = listState,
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

        scrollToEnd(listState)
        onNodeWithText("История сессий", substring = true).performClick()
        waitForIdle()

        fun assertOrder(first: String, second: String, third: String) {
            val indexForKey = onNode(hasScrollToIndexAction())
                .fetchSemanticsNode().config[SemanticsProperties.IndexForKey]
            val indices = listOf(first, second, third).map { id ->
                indexForKey(id).also { assertTrue(it >= 0, "Session row is missing: $id") }
            }
            assertEquals(listOf(indices[0], indices[0] + 1, indices[0] + 2), indices)
        }

        fun sortBy(label: String) {
            scrollToStart(listState)
            onNodeWithText("↕ Сортировка").performSemanticsAction(SemanticsActions.OnClick)
            onNodeWithText(label, substring = true).performSemanticsAction(SemanticsActions.OnClick)
            waitForIdle()
        }

        assertOrder("new-warp", "long-singbox", "old-byedpi")
        sortBy("По объёму трафика")
        assertOrder("old-byedpi", "long-singbox", "new-warp")

        sortBy("По длительности")
        assertOrder("long-singbox", "new-warp", "old-byedpi")

        sortBy("Сначала старые")
        assertOrder("old-byedpi", "long-singbox", "new-warp")
    }

    @Test
    fun `live counters recover from missing upload and clear stale values on disconnect`() = runComposeUiTest {
        var snapshot by mutableStateOf(
            stopped.copy(
                state = DesktopWarpConnection.State.ACTIVE_UNVERIFIED,
                receivedBytes = 1L shl 60,
                sentBytes = null,
            )
        )
        setContent {
            OzeroDesktopTheme {
                DesktopTrafficStatsScreen(sessions = emptyList(), liveWarpSnapshot = snapshot, liveEngineId = "wArP")
            }
        }
        val missing = "не предоставляет доступные счётчики"
        onNodeWithText(missing, substring = true).assertExists()
        onNodeWithText("Текущий WARP-сеанс").assertDoesNotExist()
        snapshot = snapshot.copy(sentBytes = 37L)
        waitForIdle()
        onNodeWithText(missing, substring = true).assertDoesNotExist()
        onNodeWithText("↓ 1024.0 PiB").assertExists()
        onNodeWithText("↑ 37 B").assertExists()
        snapshot = stopped
        waitForIdle()
        onNodeWithText("Текущий WARP-сеанс", substring = true).assertDoesNotExist()
        onNodeWithText("↓ 1024.0 PiB").assertDoesNotExist()
    }

    @Test
    fun `partial counters follow WARP verification and never show a one-sided total`() = runComposeUiTest {
        var snapshot by mutableStateOf(stopped)
        var status by mutableStateOf<String?>("Проверено")
        setContent {
            CompositionLocalProvider(ru.ozero.desktop.LocalDesktopSessionStatus provides status) {
                OzeroDesktopTheme {
                    Box(Modifier.size(345.dp, 800.dp)) {
                        DesktopTrafficStatsScreen(sessions = emptyList(), liveWarpSnapshot = snapshot)
                    }
                }
            }
        }
        val verifying = "Проверка подключения WARP… Счётчики трафика недоступны."
        val verified = "WARP · Проверено. Счётчики трафика недоступны."
        val states = mapOf(
            DesktopWarpConnection.State.ACTIVE_UNVERIFIED to verifying,
            DesktopWarpConnection.State.VERIFIED to verified,
        )
        states.forEach { (state, expected) ->
            listOf(null to 19L, 23L to null, null to null).forEach { (received, sent) ->
                snapshot = stopped.copy(state = state, receivedBytes = received, sentBytes = sent)
                waitForIdle()
                onNodeWithText(expected).assertExists()
                onNodeWithText("↓ 23 B").assertDoesNotExist()
                onNodeWithText("↑ 19 B").assertDoesNotExist()
            }
        }
        status = null
        waitForIdle()
        onNodeWithText(verified).assertDoesNotExist()
        onNodeWithText("не предоставляет доступные счётчики", substring = true).assertExists()
        snapshot = snapshot.copy(receivedBytes = 23L, sentBytes = 19L)
        waitForIdle()
        val received = onNodeWithText("↓ 23 B").fetchSemanticsNode().boundsInRoot
        val sent = onNodeWithText("↑ 19 B").fetchSemanticsNode().boundsInRoot
        assertTrue(received.bottom <= sent.top)
    }
}
