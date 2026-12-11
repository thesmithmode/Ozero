package ru.ozero.app.relay

import android.app.Application
import android.net.wifi.WifiManager
import android.os.PowerManager
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertFailsWith

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RelayLockManagerTest {
    private val power = mockk<PowerManager>()
    private val wifi = mockk<WifiManager>()
    private val wakeLock = mockk<PowerManager.WakeLock>(relaxed = true)
    private val wifiLock = mockk<WifiManager.WifiLock>(relaxed = true)
    private val manager = RelayLockManager(power, wifi)

    init {
        every { power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, any()) } returns wakeLock
        every { wifi.createWifiLock(any<Int>(), any()) } returns wifiLock
        every { wakeLock.isHeld } returns true
        every { wifiLock.isHeld } returns true
    }

    @Test
    fun repeatedAcquireAndReleaseAreIdempotentUntilNextSession() {
        manager.acquire()
        manager.acquire()
        manager.release()
        manager.release()

        verify(exactly = 1) { wakeLock.acquire() }
        verify(exactly = 1) { wifiLock.acquire() }
        verify(exactly = 1) { wakeLock.release() }
        verify(exactly = 1) { wifiLock.release() }
        verify(exactly = 1) { wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, any()) }

        manager.acquire()
        verify(exactly = 2) { wakeLock.acquire() }
        verify(exactly = 2) { wifiLock.acquire() }
        manager.release()
    }

    @Test
    @Config(sdk = [33])
    @Suppress("DEPRECATION")
    fun olderDevicesUseHighPerformanceLockAndSkipReleaseForExpiredLocks() {
        every { wakeLock.isHeld } returns false
        every { wifiLock.isHeld } returns false

        manager.acquire()
        manager.release()
        manager.acquire()

        verify(exactly = 2) { wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, any()) }
        verify(exactly = 2) { wakeLock.acquire() }
        verify(exactly = 0) { wakeLock.release() }
        verify(exactly = 0) { wifiLock.release() }
        manager.release()
    }

    @Test
    fun partialAcquisitionCanBeReleasedAfterWifiPermissionFailure() {
        every { wifiLock.acquire() } throws SecurityException("permission denied")

        assertFailsWith<SecurityException> { manager.acquire() }
        manager.release()
        manager.release()

        verify(exactly = 1) { wakeLock.release() }
        verify(exactly = 0) { wifiLock.release() }
    }
}
