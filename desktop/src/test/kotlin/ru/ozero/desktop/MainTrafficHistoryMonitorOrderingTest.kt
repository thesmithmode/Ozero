package ru.ozero.desktop

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.session.DesktopByeDpiTrafficSource
import ru.ozero.desktop.session.DesktopConnectionMonitor
import ru.ozero.desktop.session.DesktopTrafficHistoryTracker
import ru.ozero.desktop.session.idleSnapshots
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopTrafficStatsStore

@OptIn(ExperimentalCoroutinesApi::class)
internal class MainTrafficHistoryMonitorOrderingTest : MainDesktopActionFixture() {
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `delayed monitor callback cannot republish a successfully removed session`(clear: Boolean) {
        with(desktop) {
            val source = LocalHistoryMonitor(desktopTrafficStatsStore)
            // The real monitor has already captured its completed-session update. Hold
            // that callback before UI publication, just like a suspended monitor tick.
            val delayed = runBlocking { source.finish() }
            val old = requireNotNull(delayed.sessions).single()
            SwingUtilities.invokeAndWait {
                desktopTrafficSessions = listOf(old)
                if (clear) clearDesktopTrafficSessions() else deleteDesktopTrafficSession(old.id)
            }
            awaitUi { desktopTrafficSessions.isEmpty() }
            assertTrue(reopenHistory().isEmpty())
            SwingUtilities.invokeAndWait { publishTrafficHistoryUpdate(delayed) }
            assertTrue(desktopTrafficSessions.isEmpty(), "Old monitor receipt restored a removed row")
            assertTrue(reopenHistory().isEmpty())

            val fresh = runBlocking { source.finish() }
            val new = requireNotNull(fresh.sessions).single()
            SwingUtilities.invokeAndWait { publishTrafficHistoryUpdate(fresh) }
            assertEquals(listOf(new), desktopTrafficSessions)
            assertEquals(listOf(new), reopenHistory())
        }
    }

    @Test
    fun `a delayed clear acknowledgement cannot hide a newer completed monitor session`() {
        with(desktop) {
            val source = LocalHistoryMonitor(desktopTrafficStatsStore)
            val initial = runBlocking { source.finish() }
            SwingUtilities.invokeAndWait { publishTrafficHistoryUpdate(initial) }
            val pending = LinkedBlockingQueue<Runnable>()
            val main = object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    pending.add(block)
                }
            }
            fun settle() {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (coroutineScope.coroutineContext.job.children.any()) {
                    check(System.nanoTime() < deadline) { "History publications did not finish" }
                    pending.poll(100, TimeUnit.MILLISECONDS)?.run()
                }
            }
            Dispatchers.setMain(main)
            try {
                clearDesktopTrafficSessions()
                val delayedClear = pending.poll(5, TimeUnit.SECONDS)
                assertNotNull(delayedClear, "Clear did not reach its UI acknowledgement")
                assertTrue(reopenHistory().isEmpty())
                val fresh = runBlocking { source.finish() }
                val row = requireNotNull(fresh.sessions).single()
                publishTrafficHistoryUpdate(fresh)
                assertEquals(listOf(row), desktopTrafficSessions)
                delayedClear?.run()
                settle()
                assertEquals(listOf(row), desktopTrafficSessions)
                assertEquals(listOf(row), reopenHistory())
            } finally {
                try {
                    coroutineScope.coroutineContext.cancelChildren()
                    settle()
                } finally {
                    Dispatchers.resetMain()
                }
            }
        }
    }

    private fun reopenHistory() = DesktopTrafficStatsStore(DesktopPaths.current.trafficHistory()).load()

    private class LocalHistoryMonitor(store: DesktopTrafficStatsStore) {
        private val idle = idleSnapshots()
        private var snapshot = idle
        private var now = 1_000L
        private val monitor = DesktopConnectionMonitor(
            read = { snapshot },
            traffic = DesktopTrafficHistoryTracker(
                store = store,
                recorder = store.sessionRecorder(),
                byeDpi = object : DesktopByeDpiTrafficSource {
                    override val selectedEngineId: String? = null
                    override val tunnelInterfaceName = "fixture"
                },
                linuxHost = false,
            ),
            io = Dispatchers.Unconfined,
            clock = { now.also { now += 1_000L } },
        )

        suspend fun finish(): ru.ozero.desktop.session.DesktopTrafficHistoryUpdate {
            snapshot = idle.copy(warp = idle.warp.copy(state = DesktopWarpConnection.State.VERIFIED))
            monitor.tick()
            snapshot = idle
            return monitor.tick().traffic
        }
    }
}
