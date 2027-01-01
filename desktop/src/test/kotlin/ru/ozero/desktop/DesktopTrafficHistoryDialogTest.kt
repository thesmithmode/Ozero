package ru.ozero.desktop

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import ru.ozero.desktop.session.DesktopTrafficHistoryUpdate
import ru.ozero.desktop.settings.DESKTOP_TRAFFIC_STATS_LIST_TEST_TAG
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopSessionStatus
import ru.ozero.desktop.settings.DesktopTrafficStatsStore

@OptIn(ExperimentalTestApi::class)
internal class DesktopTrafficHistoryDialogTest : MainAppContentFixture() {
    @ParameterizedTest
    @CsvSource("360, 480", "460, 800")
    fun newEngineSessionDoesNotDismissTheOpenClearConfirmation(width: Int, height: Int) {
        val now = System.currentTimeMillis()
        val seed = DesktopTrafficStatsStore()
        val original = completed(seed, "WARP", now - 600_000L)
        val older = completed(seed, "OPERA", now - 40 * DAY)
        content(SettingsDestination.TrafficStats, width = width.dp, surfaceSize = IntSize(width, height)) { state ->
            val store = state.desktopTrafficStatsStore
            scrollTo("sessions_toggle")
            click(onNodeWithTag("sessions_toggle"))
            openClearConfirmation()

            val arrived = completed(store, "SINGBOX", now - 300_000L)
            publish(state, store)
            onNodeWithText(CLEAR_MESSAGE).assertIsDisplayed()

            val running = store.startSession("BYEDPI", now - 60_000L)
            publish(state, store)
            click("Отмена")
            onNodeWithText(CLEAR_MESSAGE).assertDoesNotExist()
            assertEquals(setOf(original, older, arrived, running), store.load().map { it.id }.toSet())

            openClearConfirmation()
            completed(store, "WARP", now - 120_000L)
            publish(state, store)
            onNodeWithText(CLEAR_MESSAGE).assertIsDisplayed()
            click("Очистить")
            awaitState { state.desktopTrafficSessions.map { it.id } == listOf(running) }
            assertEquals(listOf(running), store.load().map { it.id })
            assertEquals(DesktopSessionStatus.RUNNING, store.load().single().status)
            val persisted = DesktopTrafficStatsStore(DesktopPaths.current.trafficHistory()).load()
            assertEquals(listOf(running), persisted.map { it.id })
        }
    }

    private fun ComposeUiTest.openClearConfirmation() {
        scrollTo("clear_sessions")
        click(onNodeWithTag("clear_sessions"))
        onNodeWithText(CLEAR_MESSAGE).assertIsDisplayed()
    }

    private fun ComposeUiTest.scrollTo(tag: String) {
        mainClock.autoAdvance = true
        try {
            onNodeWithTag(DESKTOP_TRAFFIC_STATS_LIST_TEST_TAG).performScrollToNode(hasTestTag(tag))
        } finally {
            mainClock.autoAdvance = false
        }
        settle()
    }

    private fun ComposeUiTest.publish(state: DesktopAppState, store: DesktopTrafficStatsStore) {
        val read = store.loadForPublication()
        runOnIdle { state.publishTrafficHistoryUpdate(DesktopTrafficHistoryUpdate(null, read)) }
        settle()
    }

    private fun completed(store: DesktopTrafficStatsStore, engine: String, at: Long): String =
        store.startSession(engine, at).also {
            store.updateTraffic(it, 2048L, 1024L)
            store.finishSession(it, at + 1000L)
        }

    private companion object {
        const val DAY = 86_400_000L
        const val CLEAR_MESSAGE = "Все завершённые сессии будут удалены из истории."
    }
}
