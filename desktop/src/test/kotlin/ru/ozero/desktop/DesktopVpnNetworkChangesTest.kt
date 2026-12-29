package ru.ozero.desktop

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopVpnNetworkChangesTest {
    @Test
    fun `expired evidence cannot establish continuity without a known interface snapshot`() = runBlocking {
        for (snapshot in listOf(null, emptyList<String>())) {
            val clock = listOf(0L, 600_000_000_000L).iterator()
            val events = DesktopVpnNetworkChanges.policyChanges(flowOf(false, false), clock::next) { snapshot }.toList()
            assertEquals(2, events.size)
            assertEquals(DesktopVpnNetworkChanges.PolicyEvent.NETWORK_CHANGED, events.last())
        }
    }

    @Test
    fun `polling rechecks on interface loss and recovery but not on unchanged snapshots`() = runBlocking {
        val snapshots = listOf(
            listOf("eth0:up"),
            listOf("eth0:up"),
            null,
            null,
            listOf("eth0:up"),
            listOf("wlan0:up"),
            listOf("wlan0:up"),
        ).iterator()
        val changes = flowOf(false, false, false, false, false, false, false)
        val events = DesktopVpnNetworkChanges.policyChanges(changes) {
            snapshots.next()
        }.toList()
        assertEquals(4, events.size)
    }

    @Test
    fun `native notifications always recheck even when interface addresses are unchanged`() = runBlocking {
        var snapshots = 0
        val events = DesktopVpnNetworkChanges.policyChanges(flowOf(false, true, true, false)) {
            snapshots++
            listOf("eth0:up")
        }.toList()
        assertEquals(3, events.size)
        assertEquals(4, snapshots)
    }

    @Test
    fun `the first poll after a native startup or handover does not repeat the same network change`() = runTest {
        val events = flowOf(true, false, true, false, true, false, false)
        val snapshots = listOf("eth0", "eth0", "wlan0", "wlan0", "wlan0", "eth0", "eth0")
        // Startup, handover, same-interface route change, and a real change first seen via polling.
        assertEquals(listOf(0, 2, 4, 5), notifiedAt(events, snapshots))
    }

    @Test
    fun `losing the native monitor invalidates evidence even before polling detects an interface change`() = runTest {
        val failingMonitor = flow {
            emit(Unit)
            throw UnsatisfiedLinkError("monitor unavailable")
        }
        val events = flow {
            emitAll(DesktopVpnNetworkChanges.withSafetyPolling(failingMonitor, emptyFlow()))
            repeat(4) { emit(false) }
        }
        val snapshots = listOf("eth0", "eth0", null, null, "wlan0", "wlan0")
        assertEquals(listOf(0, 1, 2, 4), notifiedAt(events, snapshots))
    }

    @Test
    fun `a poll cannot overwrite a pending native route change for a busy collector`() = runTest {
        val busy = CompletableDeferred<Unit>()
        val routeSent = CompletableDeferred<Unit>()
        val native = flow {
            emit(Unit)
            busy.await()
            emit(Unit)
            routeSent.complete(Unit)
        }
        val poll = flow {
            routeSent.await()
            emit(false)
        }
        val received = mutableListOf<Boolean>()
        DesktopVpnNetworkChanges.withSafetyPolling(native, poll).collect { event ->
            if (received.isEmpty()) {
                busy.complete(Unit)
                delay(1)
            }
            received += event
        }
        assertEquals(listOf(true, true, false), received)
    }

    @Test
    fun `polling continues after the last native network notification`() = runBlocking {
        val events = DesktopVpnNetworkChanges.withSafetyPolling(flowOf(Unit), flowOf(false)).toList()
        assertEquals(setOf(true, false), events.toSet())
        assertEquals(2, events.size)
        assertEquals(listOf(false), DesktopVpnNetworkChanges.withSafetyPolling(emptyFlow(), flowOf(false)).toList())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `native route events resume after the monitor fails even without an interface address change`() = runTest {
        val attempts = mutableListOf<Long>()
        val native = flow {
            attempts += testScheduler.currentTime
            if (attempts.size <= 7) throw IOException("temporarily unavailable")
            emit(Unit)
            emit(Unit)
        }
        val result = DesktopVpnNetworkChanges.withSafetyPolling(native, emptyFlow()) {
            testScheduler.currentTime * 1_000_000L
        }.toList()
        assertEquals(listOf(true, false, false, false, false, true, true, true, true), result)
        assertEquals(listOf(0L, 5_000L, 15_000L, 35_000L, 75_000L, 155_000L, 275_000L, 395_000L), attempts)
    }

    @Test
    fun `missing native library falls back without retrying the same library`() = runTest {
        var attempts = 0
        val missing = flow<Unit> {
            attempts++
            throw UnsatisfiedLinkError("unavailable on this host")
        }
        assertEquals(listOf(true), DesktopVpnNetworkChanges.withSafetyPolling(missing, emptyFlow()).toList())
        assertEquals(1, attempts)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `missing route observation periodically invalidates evidence despite an unchanged interface`() = runTest {
        val missing = flow<Unit> { throw UnsatisfiedLinkError("fixture monitor unavailable") }
        val polling = flow {
            repeat(9) {
                delay(30_000)
                emit(false)
            }
        }
        val changes = DesktopVpnNetworkChanges.withSafetyPolling(missing, polling) {
            testScheduler.currentTime * 1_000_000L
        }
        val invalidated = mutableListOf<Long>()
        DesktopVpnNetworkChanges.policyChanges(changes) { listOf("eth0:unchanged") }.collect {
            invalidated += testScheduler.currentTime
        }
        assertEquals(listOf(0L, 120_000L, 240_000L), invalidated)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `reattached observer stops the fallback heartbeat immediately`() = runTest {
        var attempts = 0
        val restored = flow {
            if (++attempts == 1) throw IOException("fixture interrupted")
            emit(Unit)
        }
        val polling = flow {
            repeat(5) {
                delay(30_000)
                emit(false)
            }
        }
        val changes = DesktopVpnNetworkChanges.withSafetyPolling(restored, polling) {
            testScheduler.currentTime * 1_000_000L
        }
        val invalidated = mutableListOf<Long>()
        DesktopVpnNetworkChanges.policyChanges(changes) { listOf("eth0:unchanged") }.collect {
            invalidated += testScheduler.currentTime
        }
        assertEquals(listOf(0L, 5_000L), invalidated)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `silent healthy route monitor eventually rechecks DNS without repeating every poll`() = runTest {
        var dns = "initial"
        val pulses = flow {
            emit(true)
            delay(30_000)
            dns = "changed without a route event"
            emit(false)
            repeat(19) {
                delay(30_000)
                emit(false)
            }
            // A real route event must still invalidate immediately and reset the age.
            delay(60_000)
            emit(true)
            repeat(20) {
                delay(30_000)
                emit(false)
            }
        }
        val observations = mutableListOf<Pair<Long, String>>()
        DesktopVpnNetworkChanges.policyChanges(pulses, { testScheduler.currentTime * 1_000_000L }) {
            listOf("eth0:unchanged")
        }.collect { observations += testScheduler.currentTime to dns }
        assertEquals(
            listOf(
                0L to "initial",
                600_000L to "changed without a route event",
                660_000L to "changed without a route event",
                1_260_000L to "changed without a route event",
            ),
            observations,
        )
    }

    @Test
    fun `linux monitor observes policy rules and address changes`() {
        assertEquals(
            listOf(DesktopVpnRoutes.linuxIpExecutable(), "monitor", "link", "address", "route", "rule"),
            DesktopVpnNetworkChanges.linuxMonitorCommand,
        )
    }

    @Test
    fun `unsupported platforms emit an initial polling event without starting a native monitor`() {
        runBlocking {
            repeat(2) {
                assertEquals(Unit, withTimeout(2_000) { DesktopVpnNetworkChanges.events("Unsupported").first() })
            }
        }
    }

    @Test
    fun `linux monitor launch failure falls back to polling`() {
        var launches = 0
        runBlocking {
            val event = withTimeout(3_000) {
                DesktopVpnNetworkChanges.events("Linux") {
                    launches++
                    throw IOException("ip is unavailable")
                }.first()
            }
            assertEquals(Unit, event)
        }
        assertEquals(1, launches)
    }

    @Test
    fun `linux monitor exit triggers a polling event and releases the process`() {
        val process = ControlledMonitor()
        var events = 0
        runBlocking {
            withTimeout(3_000) {
                DesktopVpnNetworkChanges.events("Linux") { process }
                    .onEach {
                        events++
                        if (events == 1) process.end()
                    }
                    .take(2)
                    .collect()
            }
        }
        assertEquals(2, events)
        assertTrue(process.destroyed.await(3, TimeUnit.SECONDS))
    }

    @Test
    fun `cancelling collection releases the linux monitor`() {
        val process = ControlledMonitor()
        runBlocking {
            withTimeout(3_000) { DesktopVpnNetworkChanges.events("Linux") { process }.first() }
        }
        assertTrue(process.destroyed.await(3, TimeUnit.SECONDS))
    }

    private suspend fun notifiedAt(events: Flow<Boolean>, snapshots: List<String?>): List<Int> {
        var index = -1
        val notified = mutableListOf<Int>()
        val indexed = events.onEach { index++ }
        DesktopVpnNetworkChanges.policyChanges(indexed) { snapshots[index]?.let { listOf(it) } }
            .collect { notified += index }
        assertEquals(snapshots.lastIndex, index)
        return notified
    }

    private class ControlledMonitor : Process() {
        private val ended = CountDownLatch(1)
        val destroyed = CountDownLatch(1)
        private val input = object : InputStream() {
            override fun read(): Int {
                try {
                    ended.await()
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("monitor interrupted", interrupted)
                }
                return -1
            }
        }

        fun end() = ended.countDown()
        override fun getInputStream() = input
        override fun getErrorStream() = ByteArrayInputStream(ByteArray(0))
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun waitFor(): Int {
            ended.await()
            return 0
        }
        override fun exitValue(): Int = if (ended.count == 0L) 0 else throw IllegalThreadStateException()
        override fun destroy() {
            end()
            destroyed.countDown()
        }
    }
}
