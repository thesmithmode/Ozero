package ru.ozero.desktop

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopVpnNetworkChangesTest {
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
        var polls = 0
        val events = DesktopVpnNetworkChanges.policyChanges(flowOf(false, true, true, false)) {
            polls++
            listOf("eth0:up")
        }.toList()
        assertEquals(3, events.size)
        assertEquals(2, polls)
    }

    @Test
    fun `polling continues after the last native network notification`() = runBlocking {
        val events = DesktopVpnNetworkChanges.withSafetyPolling(flowOf(Unit), flowOf(false)).toList()
        assertEquals(setOf(true, false), events.toSet())
        assertEquals(2, events.size)
        assertEquals(listOf(false), DesktopVpnNetworkChanges.withSafetyPolling(emptyFlow(), flowOf(false)).toList())
    }

    @Test
    fun `linux monitor observes policy rules and address changes`() {
        assertEquals(
            listOf("ip", "monitor", "link", "address", "route", "rule"),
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
