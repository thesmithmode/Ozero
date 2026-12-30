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
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme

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
                            error = null,
                        )
                    }
                }
            }
        }

        val received = onNodeWithText("↓ 3.0 MB").fetchSemanticsNode().boundsInRoot
        val sent = onNodeWithText("↑ 512.0 KB").fetchSemanticsNode().boundsInRoot
        assertTrue(received.bottom <= sent.top)
        assertEquals(received.left, sent.left)
    }

    @Test
    fun `statistics screen renders summaries, filters, sorting, and session actions`() = runComposeUiTest {
        mainClock.autoAdvance = false
        val deleted = mutableListOf<String>()
        var cleared = 0
        val listState = LazyListState()
        setContent {
            Box(Modifier.size(900.dp, 4000.dp)) {
                OzeroDesktopTheme {
                    DesktopTrafficStatsScreen(
                        listState = listState,
                        sessions = sessions,
                        error = "Не удалось сохранить историю",
                        onDeleteSession = { deleted += it },
                        onClearSessions = { cleared++ },
                    )
                }
            }
        }

        onNodeWithText(
            "Сеанс BYEDPI активен. После завершения в истории появятся длительность и доступные счётчики трафика.",
        ).assertDoesNotExist()
        mainClock.advanceTimeBy(300)
        onNodeWithText("Не удалось сохранить историю").assertExists()
        mainClock.autoAdvance = true
        onNodeWithText("4 сессий").assertExists()
        val stats = DesktopTrafficStatsModel.build(sessions, DesktopTrafficTimeframe.WEEK, nowMs = now)
        assertEquals(3, stats.measuredSessionCount)
        onNodeWithText("Счётчики трафика доступны для 3 из 4 сессий", substring = true).assertDoesNotExist()

        onNode(hasText("BYEDPI") and hasClickAction()).performClick()
        onNodeWithText("1 сессий").assertExists()
        onNode(hasText("SINGBOX") and hasClickAction()).performClick()
        onNodeWithText("2 сессий").assertExists()
        onNode(hasText("BYEDPI") and hasClickAction()).performClick()
        onNodeWithText("Сбросить фильтры").performClick()
        onNodeWithText("4 сессий").assertExists()

        scrollToEnd(listState)
        onNodeWithTag("sessions_toggle").performClick()
        onNodeWithTag("sessions_toggle").assertExists()
        scrollToEnd(listState)
        onNodeWithText("Сеанс завершился с ошибкой или приложение было закрыто.").assertExists()
        onNodeWithText("Счётчики трафика для этой сессии недоступны").assertExists()
        onNodeWithTag(DESKTOP_TRAFFIC_STATS_LIST_TEST_TAG).performScrollToNode(hasTestTag("sort_menu"))

        for (label in listOf("Сначала старые", "По объёму трафика", "По длительности", "Сначала новые")) {
            onNodeWithTag("sort_menu").performSemanticsAction(SemanticsActions.OnClick)
            onNodeWithText(label, substring = true).performSemanticsAction(SemanticsActions.OnClick)
            waitForIdle()
        }

        scrollToEnd(listState)
        onNodeWithTag(DESKTOP_TRAFFIC_STATS_LIST_TEST_TAG)
            .performScrollToNode(hasTestTag("desktop-traffic-session-delete-s1"))
        onNodeWithTag("desktop-traffic-session-delete-s1").performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(1, deleted.size)
        assertTrue(deleted.single() in sessions.map { it.id })

        onNodeWithTag(DESKTOP_TRAFFIC_STATS_LIST_TEST_TAG).performScrollToNode(hasTestTag("clear_sessions"))
        onNodeWithTag("clear_sessions").performClick()
        onNodeWithText("Очистить историю сессий?").assertExists()
        onNodeWithText("Отмена").performClick()
        assertEquals(0, cleared)
        onNodeWithTag("clear_sessions").performClick()
        onNodeWithText("Очистить").performClick()
        assertEquals(1, cleared)

        onNodeWithTag(DESKTOP_TRAFFIC_STATS_LIST_TEST_TAG).performScrollToNode(hasTestTag("sessions_toggle"))
        onNodeWithTag("sessions_toggle").performClick()
        scrollToStart(listState)
        for (label in listOf("1д", "30д", "1г", "Всё", "7д")) {
            onNodeWithText(label).performClick()
            waitForIdle()
        }
    }

    @Test
    fun `empty history has the Android summary and no extra cards or clear action`() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme { DesktopTrafficStatsScreen(sessions = emptyList()) }
        }
        onNodeWithText("0 сессий").assertExists()
        onNodeWithText("↓ 0 B").assertExists()
        onNodeWithText("↑ 0 B").assertExists()
        onNodeWithText("Нет сохранённых завершённых сессий", substring = true).assertDoesNotExist()
        onNodeWithTag("sessions_toggle").performClick()
        onNodeWithTag("sort_menu").assertExists()
        onNodeWithTag("clear_sessions").assertDoesNotExist()
        onNodeWithText("Нет сохранённых сессий за выбранный период.").assertDoesNotExist()
    }

    @Test
    fun `history displays one hour without a leading zero`() = runComposeUiTest {
        val row = session("one-hour", "WARP", hour, 0, 0, hour)
        val date = SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()).format(Date(row.startedAt))
        setContent {
            Box(Modifier.size(900.dp, 1800.dp)) {
                OzeroDesktopTheme { DesktopTrafficStatsScreen(sessions = listOf(row)) }
            }
        }
        onNodeWithTag("sessions_toggle").performClick()
        onNodeWithTag(DESKTOP_TRAFFIC_STATS_LIST_TEST_TAG)
            .performScrollToNode(hasTestTag("desktop-traffic-session-delete-one-hour"))
        onNodeWithText("$date · WARP · 1:00:00").assertExists()
    }

    @Test
    fun `traffic totals count only completed sessions with both counters`() = runComposeUiTest {
        val history = listOf(
            session("measured", "WARP", hour, 1536, 20, 30_000),
            session("partial", "WARP", hour, 320, null, 30_000),
            session("running", "WARP", hour, 420, 230, 30_000, DesktopSessionStatus.RUNNING).copy(endedAt = null),
        )
        setContent {
            OzeroDesktopTheme { DesktopTrafficStatsScreen(sessions = history) }
        }
        onNodeWithText("2 сессий").assertExists()
        onNodeWithText("↓ 1.5 KB").assertExists()
        onNodeWithText("↑ 20 B").assertExists()
        onNodeWithText("Текущий WARP-сеанс").assertDoesNotExist()
    }

    @Test
    fun `unknown counters never look like measured zero traffic`() = runComposeUiTest {
        var history by mutableStateOf(listOf(session("unknown", "FPTN", hour, null, null, 30_000)))
        setContent {
            Box(Modifier.size(560.dp, 800.dp)) {
                OzeroDesktopTheme {
                    DesktopTrafficStatsScreen(sessions = history)
                }
            }
        }
        onNodeWithText("↓ —").assertExists()
        onNodeWithText("↑ —").assertExists()
        onNodeWithText("↓ 0 B").assertDoesNotExist()
        onNodeWithText("Объём данных не подменяется нулями.", substring = true).assertDoesNotExist()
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
                        onDeleteSession = { id -> remaining = remaining.filterNot { it.id == id } },
                    )
                }
            }
        }
        onNode(hasText("BYEDPI") and hasClickAction()).performClick()
        scrollToEnd(listState)
        onNodeWithTag("sessions_toggle").performClick()
        onNodeWithTag(DESKTOP_TRAFFIC_STATS_LIST_TEST_TAG)
            .performScrollToNode(hasTestTag("desktop-traffic-session-delete-b1"))
        onNodeWithTag("desktop-traffic-session-delete-b1").performSemanticsAction(SemanticsActions.OnClick)
        waitForIdle()
        scrollToStart(listState)
        onNodeWithText("1 сессий").assertExists()
        onNodeWithText("↓ 3.0 MB").assertExists()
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
        mainClock.autoAdvance = false
        var content by mutableStateOf<Pair<List<DesktopTrafficSession>, String?>>(
            emptyList<DesktopTrafficSession>() to "Не удалось загрузить историю",
        )
        setContent {
            Box(Modifier.size(900.dp, 1800.dp)) {
                OzeroDesktopTheme {
                    DesktopTrafficStatsScreen(
                        sessions = content.first,
                        error = content.second,
                    )
                }
            }
        }

        mainClock.advanceTimeBy(300)
        onNodeWithText("Не удалось загрузить историю").assertExists()
        mainClock.autoAdvance = true
        onNodeWithText("0 сессий").assertExists()

        content = Pair(
            listOf(
                session("recent-measured", "BYEDPI", hour, 1024, 512, 60_000),
                session("older-unmeasured", "MASQUE", 10 * day, null, null, 30_000),
            ),
            null,
        )
        waitForIdle()

        onNodeWithText("Не удалось загрузить историю").assertDoesNotExist()
        onNodeWithText("↓ 1.0 KB").assertExists()
        onNodeWithText("1 сессий").assertExists()

        onNodeWithText("Всё").performClick()
        onNodeWithText("2 сессий").assertExists()
        onNodeWithText("↓ 1.0 KB").assertExists()
        onNodeWithText("↑ 512 B").assertExists()

        onNode(hasText("MASQUE") and hasClickAction()).performClick()
        onNodeWithText("↓ —").assertExists()
        onNodeWithText("↑ —").assertExists()

        onNodeWithText("1д").performClick()
        onNodeWithText("1 сессий").assertExists()
        onNodeWithText("Сбросить фильтры").assertDoesNotExist()
        onNodeWithText("Счётчики трафика доступны для 1 из 2 сессий", substring = true).assertDoesNotExist()
    }

    @Test
    fun `WARP counters enter history only when the session finishes`() = runComposeUiTest {
        val finished = session("warp", "WARP", hour, 4096, 2048, 30_000)
        var row by mutableStateOf(finished.copy(status = DesktopSessionStatus.RUNNING, endedAt = null))
        setContent {
            OzeroDesktopTheme { DesktopTrafficStatsScreen(sessions = listOf(row)) }
        }
        onNodeWithText("0 сессий").assertExists()
        onNodeWithText("↓ 4.0 KB").assertDoesNotExist()
        onNodeWithText("↑ 2.0 KB").assertDoesNotExist()
        row = finished
        waitForIdle()
        onNodeWithText("1 сессий").assertExists()
        onNodeWithText("↓ 4.0 KB").assertExists()
        onNodeWithText("↑ 2.0 KB").assertExists()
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
        onNodeWithTag("sessions_toggle").performClick()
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
            onNodeWithTag(DESKTOP_TRAFFIC_STATS_LIST_TEST_TAG).performScrollToNode(hasTestTag("sort_menu"))
            onNodeWithTag("sort_menu").performSemanticsAction(SemanticsActions.OnClick)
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
    fun `counters recover from missing upload and clear stale values after deletion`() = runComposeUiTest {
        val row = session("warp", "WARP", hour, Long.MAX_VALUE, null, 30_000)
        var history by mutableStateOf(listOf(row))
        setContent {
            OzeroDesktopTheme { DesktopTrafficStatsScreen(sessions = history) }
        }
        onNodeWithText("↓ —").assertExists()
        onNodeWithText("↑ —").assertExists()
        history = listOf(row.copy(txBytes = 37))
        waitForIdle()
        onNodeWithText("↓ 8388608.0 TB").assertExists()
        onNodeWithText("↑ 37 B").assertExists()
        history = emptyList()
        waitForIdle()
        onNodeWithText("0 сессий").assertExists()
        onNodeWithText("↓ 8388608.0 TB").assertDoesNotExist()
        onNodeWithText("↑ 37 B").assertDoesNotExist()
    }

    @Test
    fun `partial counters never show a one-sided total`() = runComposeUiTest {
        var row by mutableStateOf(session("warp", "WARP", hour, 23, 19, 30_000))
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(345.dp, 800.dp)) {
                    DesktopTrafficStatsScreen(sessions = listOf(row))
                }
            }
        }
        listOf(null to 19L, 23L to null, null to null).forEach { (received, sent) ->
            row = row.copy(rxBytes = received, txBytes = sent)
            waitForIdle()
            onNodeWithText("↓ —").assertExists()
            onNodeWithText("↑ —").assertExists()
            onNodeWithText("↓ 23 B").assertDoesNotExist()
            onNodeWithText("↑ 19 B").assertDoesNotExist()
        }
        row = row.copy(rxBytes = 23L, txBytes = 19L)
        waitForIdle()
        val received = onNodeWithText("↓ 23 B").fetchSemanticsNode().boundsInRoot
        val sent = onNodeWithText("↑ 19 B").fetchSemanticsNode().boundsInRoot
        assertTrue(received.right <= sent.left)
    }
}
