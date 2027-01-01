package ru.ozero.desktop.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runDesktopComposeUiTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.OzeroDesktopTheme
import java.nio.file.Path
import kotlinx.coroutines.delay

@OptIn(ExperimentalTestApi::class)
internal class DesktopTrafficWindowClockTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun expiredRowLosesItsDeleteActionWithoutEditingHistoryOrResettingSelection() =
        runDesktopComposeUiTest(width = 460, height = 1100) {
            mainClock.autoAdvance = false
            val opened = mainClock.currentTime
            var reads = 0
            val timer = WindowTimer {
                reads++
                NOW + mainClock.currentTime - opened
            }
            val store = DesktopTrafficStatsStore(directory.resolve("history.json"))
            val expiring = complete(store, "WARP", NOW - DAY + WAIT)
            val recent = complete(store, "WARP", NOW - 30_000)
            val other = complete(store, "OPERA", NOW - 60_000)
            val older = complete(store, "WARP", NOW - 2 * DAY)
            val future = complete(store, "OPERA", NOW + WAIT * 2)
            var sessions by mutableStateOf(store.loadForPublication().sessions)
            val deleted = mutableListOf<String>()
            setContent {
                OzeroDesktopTheme {
                    DesktopTrafficStatsScreen(
                        sessions = sessions,
                        clock = timer.clock,
                        onDeleteSession = { id ->
                            deleted += id
                            store.deleteSession(id)
                            sessions = store.loadForPublication().sessions
                        },
                    )
                }
            }
            advance()
            tap("tf_day")
            tap("engine_filter_WARP")
            tap("sessions_toggle")
            tap("sort_menu")
            onNodeWithText("Сначала старые", substring = true).performClick()
            advance()
            onNodeWithTag(deleteTag(expiring)).assertIsDisplayed()
            onNodeWithTag(deleteTag(recent)).assertIsDisplayed()
            onNodeWithText("2 сессий").assertIsDisplayed()

            movePast(opened, WAIT)
            // Real publisher stamps another revision even though the rows compare equal.
            runOnIdle { sessions = store.loadForPublication().sessions }
            advance()
            onNodeWithTag(deleteTag(expiring)).assertDoesNotExist()
            onNodeWithTag(deleteTag(recent)).assertIsDisplayed()
            onNodeWithText("1 сессий").assertIsDisplayed()
            onNodeWithTag("tf_day").assertIsSelected()
            onNodeWithTag("engine_filter_WARP").assertIsSelected()
            tap("sort_menu")
            onNodeWithText("✓ Сначала старые").assertIsDisplayed()
            onNodeWithText("✓ Сначала старые").performClick()
            advance()
            assertEquals(setOf(expiring, recent, other, older, future), readIds())
            assertEquals(emptyList<String>(), deleted)

            onNodeWithTag(deleteTag(recent)).assertIsDisplayed().performSemanticsAction(SemanticsActions.OnClick)
            advance()
            assertEquals(listOf(recent), deleted)
            assertEquals(setOf(expiring, other, older, future), readIds())

            onNodeWithTag("tf_all").assertIsDisplayed().performSemanticsAction(SemanticsActions.OnClick)
            advance()
            onNodeWithTag("tf_all").assertIsSelected()
            onNodeWithTag(deleteTag(expiring)).assertIsDisplayed()
            assertEquals(setOf(expiring, other, older, future), readIds())

            assertEquals(0, runOnIdle { timer.pending })
            val allReads = reads
            movePast(opened, WAIT * 2)
            assertEquals(allReads, reads)
            onNodeWithTag(deleteTag(expiring)).assertIsDisplayed()
        }

    @Test
    fun pendingClearStillMeansAllCompletedAndTheFiniteClockStopsOutsideTheScreen() =
        runDesktopComposeUiTest(width = 460, height = 1100) {
            mainClock.autoAdvance = false
            val opened = mainClock.currentTime
            val openedWall = NOW + HOUR - 12_000
            val store = DesktopTrafficStatsStore(directory.resolve("history.json"))
            val expiring = complete(store, "WARP", openedWall - DAY + WAIT)
            val future = complete(store, "OPERA", openedWall + WAIT)
            val running = store.startSession("WARP", openedWall - 60_000)
            var sessions by mutableStateOf(store.loadForPublication().sessions)
            var visible by mutableStateOf(true)
            var reads = 0
            val timer = WindowTimer {
                reads++
                openedWall + mainClock.currentTime - opened
            }
            setContent {
                OzeroDesktopTheme {
                    if (visible) {
                        DesktopTrafficStatsScreen(
                            sessions = sessions,
                            clock = timer.clock,
                            onClearSessions = {
                                store.clearCompleted()
                                sessions = store.loadForPublication().sessions
                            },
                        )
                    }
                }
            }
            advance()
            tap("tf_day")
            tap("sessions_toggle")
            onNodeWithTag(deleteTag(expiring)).assertIsDisplayed()
            onNodeWithTag(deleteTag(future)).assertDoesNotExist()
            tap("clear_sessions")
            onNodeWithText(CLEAR_MESSAGE).assertIsDisplayed()
            movePast(opened, WAIT)
            onNodeWithText(CLEAR_MESSAGE).assertIsDisplayed()
            onNodeWithText("Отмена").performClick()
            advance()
            onNodeWithTag(deleteTag(expiring)).assertDoesNotExist()
            onNodeWithTag(deleteTag(future)).assertIsDisplayed()
            assertEquals(setOf(expiring, future, running), store.load().map { it.id }.toSet())

            tap("clear_sessions")
            onNodeWithText("Очистить").performClick()
            advance()
            assertEquals(listOf(running), store.load().map { it.id })
            assertEquals(DesktopSessionStatus.RUNNING, store.load().single().status)

            assertEquals(1, runOnIdle { timer.pending })
            runOnIdle { visible = false }
            advance()
            assertEquals(0, runOnIdle { timer.pending })
            val closedReads = reads
            mainClock.advanceTimeBy(opened + 13_000 - mainClock.currentTime)
            waitForIdle()
            assertEquals(closedReads, reads)
        }

    private class WindowTimer(nowMs: () -> Long) {
        var pending = 0
            private set
        val clock = DesktopTrafficWindowClock(nowMs) { duration ->
            pending++
            try {
                delay(duration)
            } finally {
                pending--
            }
        }
    }

    private fun ComposeUiTest.tap(tag: String) {
        onNodeWithTag(tag).performClick()
        advance()
    }

    private fun ComposeUiTest.advance() {
        mainClock.advanceTimeBy(200)
        waitForIdle()
    }

    private fun ComposeUiTest.movePast(
        opened: Long,
        delay: Long,
    ) {
        mainClock.advanceTimeBy(opened + delay + 50 - mainClock.currentTime)
        advance()
    }

    private fun readIds(): Set<String> = DesktopTrafficStatsStore(directory.resolve("history.json")).load().map {
        it.id
    }.toSet()

    private fun complete(
        store: DesktopTrafficStatsStore,
        engine: String,
        at: Long,
    ): String =
        store.startSession(engine, at).also {
            store.updateTraffic(it, 512L, 128L)
            store.finishSession(it, at + 500L)
        }

    private fun deleteTag(id: String) = "desktop-traffic-session-delete-$id"

    private companion object {
        const val NOW = 1_800_000_000_000L
        const val DAY = 86_400_000L
        const val HOUR = 3_600_000L
        const val WAIT = 6000L
        const val CLEAR_MESSAGE = "Все завершённые сессии будут удалены из истории."
    }
}
