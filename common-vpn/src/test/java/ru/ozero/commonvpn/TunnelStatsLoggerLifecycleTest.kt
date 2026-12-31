package ru.ozero.commonvpn

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TunnelStatsLoggerLifecycleTest {
    @Test
    fun `an idle start cannot leave sampling waiting for an unrelated future session`() = runTest {
        val controller = TunnelController()
        val ref = AtomicReference<Job?>()
        val notification = mockk<OzeroNotificationFactory>(relaxed = true)
        val logger = TunnelStatsLogger(
            backgroundScope, controller, notification, AtomicReference("tun9"), AtomicBoolean(false), ref, { "" },
        )
        mockkObject(TunInterfaceStats)
        try {
            every { TunInterfaceStats.readTunStats("tun9") } returns TunInterfaceStats.Snapshot(100, 200)
            logger.start()
            assertNull(ref.get())
            connect(controller)
            advanceTimeBy(2 * TunnelStatsLogger.STATS_SAMPLE_INTERVAL_MS)
            runCurrent()
            assertNull(controller.stats.value)
            verify(exactly = 0) { TunInterfaceStats.readTunStats("tun9") }
            verify(exactly = 0) { notification.notifyStats(any()) }
        } finally {
            logger.cancel()
            runCurrent()
            unmockkObject(TunInterfaceStats)
        }
    }

    @Test
    fun `reconnection during idle sampling interval retires the old logger before its next read`() = runTest {
        val controller = TunnelController().also(::connect)
        val ref = AtomicReference<Job?>()
        val notification = mockk<OzeroNotificationFactory>(relaxed = true)
        val logger = TunnelStatsLogger(
            backgroundScope, controller, notification, AtomicReference("tun9"), AtomicBoolean(false), ref, { "" },
        )
        mockkObject(TunInterfaceStats)
        try {
            every { TunInterfaceStats.readTunStats("tun9") } returns TunInterfaceStats.Snapshot(100, 200)
            logger.start()
            runCurrent()
            assertTrue(ref.get()?.isActive == true)

            advanceTimeBy(TunnelStatsLogger.STATS_SAMPLE_INTERVAL_MS / 2)
            controller.reset()
            connect(controller)
            advanceTimeBy(TunnelStatsLogger.STATS_SAMPLE_INTERVAL_MS)
            runCurrent()

            assertFalse(ref.get()?.isActive == true)
            assertNull(controller.stats.value)
            verify(exactly = 0) { TunInterfaceStats.readTunStats("tun9") }
            verify(exactly = 0) { notification.notifyStats(any()) }

            logger.start()
            advanceTimeBy(TunnelStatsLogger.STATS_SAMPLE_INTERVAL_MS)
            runCurrent()
            verify(exactly = 1) { TunInterfaceStats.readTunStats("tun9") }
            verify(exactly = 1) { notification.notifyStats(any()) }
        } finally {
            logger.cancel()
            runCurrent()
            unmockkObject(TunInterfaceStats)
        }
    }

    private fun connect(controller: TunnelController) {
        controller.onProbing(EngineId.BYEDPI)
        controller.onConnecting(EngineId.BYEDPI)
        controller.onEngineStarted(EngineId.BYEDPI, 1080)
    }
}
