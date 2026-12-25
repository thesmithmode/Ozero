package ru.ozero.desktop

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.job
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class MainTrafficHistoryActionOrderingTest : MainDesktopActionFixture() {
    @Test
    fun `delayed deletion snapshot cannot restore history after a later clear`() {
        with(desktop) {
            val first = desktopTrafficStatsStore.startSession("FIXTURE", 1_000L)
            desktopTrafficStatsStore.finishSession(first, 2_000L)
            val second = desktopTrafficStatsStore.startSession("FIXTURE", 3_000L)
            desktopTrafficStatsStore.finishSession(second, 4_000L)
            desktopTrafficSessions = desktopTrafficStatsStore.load()
            val pending = LinkedBlockingQueue<Runnable>()
            val main = object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    pending.add(block)
                }
            }
            fun settlePublications() {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (coroutineScope.coroutineContext.job.children.any()) {
                    check(System.nanoTime() < deadline) { "History publications did not finish" }
                    pending.poll(100, TimeUnit.MILLISECONDS)?.run()
                }
            }
            Dispatchers.setMain(main)
            try {
                deleteDesktopTrafficSession(first)
                val delayedDelete = pending.poll(5, TimeUnit.SECONDS)
                assertNotNull(delayedDelete, "Deletion did not reach its UI publication")
                assertEquals(listOf(second), desktopTrafficStatsStore.load().map { it.id })
                clearDesktopTrafficSessions()
                // Simulate the older IO operation delayed just before its UI dispatch. A later
                // operation must not acquire mutation/publication ownership before it finishes.
                pending.poll(2, TimeUnit.SECONDS)?.run()
                delayedDelete?.run()
                settlePublications()
                assertEquals(emptyList<String>(), desktopTrafficStatsStore.load().map { it.id })
                assertEquals(emptyList<String>(), desktopTrafficSessions.map { it.id })
            } finally {
                try {
                    coroutineScope.coroutineContext.cancelChildren()
                    settlePublications()
                } finally {
                    Dispatchers.resetMain()
                }
            }
        }
    }
}
