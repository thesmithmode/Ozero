package ru.ozero.desktop

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.Files
import java.time.LocalDate
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.settings.engines.SharedTrafficDay
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopRuntimeSession
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopServices
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopSharedTraffic
import ru.ozero.desktop.settings.UrnetworkDesktopTrafficHistory

@OptIn(ExperimentalTestApi::class)
internal class UrnetworkLiveHistoryReceiptTest : MainDesktopActionFixture() {
    private val sample = AtomicReference<UrnetworkDesktopServices?>()
    private val reads = AtomicInteger()
    private val nextReadPause = AtomicReference<SnapshotReadPause?>()

    override fun createUrnetworkConnection() = UrnetworkDesktopConnection(
        UrnetworkDesktopHostAdapter(home.resolve("urnetwork"), "fixture"),
        startSession = {
            object : UrnetworkDesktopRuntimeSession {
                private val exit = CompletableFuture<Throwable>()
                override fun isReady() = true
                override fun exitSignal() = exit
                override fun close() = Unit
                override fun serviceSnapshot(query: String): UrnetworkDesktopServices? {
                    reads.incrementAndGet()
                    nextReadPause.getAndSet(null)?.awaitRelease()
                    return sample.get()
                }
            }
        },
    )

    @Test
    fun `only a fresh durable counter advances the displayed history and failed writes retry`() = runComposeUiTest {
        mainClock.autoAdvance = false
        val file = home.resolve("history.properties")
        val history = UrnetworkDesktopTrafficHistory(file)
        val connected = mutableStateOf(false)
        val services = mutableStateOf<UrnetworkDesktopServices?>(null)
        val daily = mutableStateOf<List<SharedTrafficDay>>(emptyList())
        val recorded = mutableStateOf<Pair<LocalDate, Long>?>(null)
        desktop.urNetworkConnection.connect()
        setContent { desktop.UrnetworkServicesEffect(connected.value, "", history, services, daily, recorded) }
        mainClock.advanceTimeBy(2_000)
        assertEquals(0, reads.get())

        val stale = snapshot(800, stale = true)
        sample.set(stale)
        runOnIdle { connected.value = true }
        until { services.value == stale }
        assertNull(recorded.value)
        assertFalse(Files.exists(file))

        sample.set(snapshot(400))
        until { recorded.value?.second == 400L }
        val firstReceipt = requireNotNull(recorded.value)
        assertEquals(0L, daily.value.sumOf { it.bytes })
        val saved = Files.move(file, home.resolve("saved.properties"))
        Files.createDirectory(file)
        val updated = snapshot(460)
        sample.set(updated)
        until { services.value == updated }
        val afterDelivery = reads.get()
        val retry = SnapshotReadPause()
        nextReadPause.set(retry)
        try {
            // The next poll cannot enter until the preceding history attempt has completed.
            until { retry.entered.count == 0L }
            assertTrue(reads.get() > afterDelivery)
            assertEquals(firstReceipt, recorded.value)
            assertEquals(0L, daily.value.sumOf { it.bytes })
            assertTrue(Files.isDirectory(file))

            // Keep the next snapshot paused throughout replacement of the test's blocking directory.
            Files.delete(file)
            Files.move(saved, file)
        } finally {
            retry.release()
        }
        until { recorded.value?.second == 460L }
        val latestDay = requireNotNull(recorded.value).first
        assertEquals(60L, daily.value.sumOf { it.bytes })
        assertEquals(daily.value, history.load(latestDay))
        runOnIdle { connected.value = false }
        until { services.value == null }
        val finalReads = reads.get()
        mainClock.advanceTimeBy(3_000)
        assertEquals(finalReads, reads.get())
        assertEquals(60L, history.load(latestDay).sumOf { it.bytes })
    }

    private class SnapshotReadPause {
        val entered = CountDownLatch(1)
        private val released = CountDownLatch(1)

        fun awaitRelease() {
            entered.countDown()
            check(released.await(10, TimeUnit.SECONDS)) { "Timed out waiting for the history fixture to recover" }
        }

        fun release() = released.countDown()
    }

    private fun snapshot(bytes: Long, stale: Boolean = false) = UrnetworkDesktopServices(
        selectedLocation = null, sharedTraffic = UrnetworkDesktopSharedTraffic(bytes, stale),
    )

    private fun ComposeUiTest.until(condition: () -> Boolean) {
        waitUntil(timeoutMillis = 5_000) {
            mainClock.advanceTimeBy(100)
            condition()
        }
    }
}
