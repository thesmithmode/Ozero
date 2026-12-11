package ru.ozero.app.relay

import android.app.Application
import android.net.wifi.WifiManager
import android.os.PowerManager
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    application = Application::class,
    shadows = [
        RelayLockManagerTest.TestPowerManager::class,
        RelayLockManagerTest.TestWifiManager::class,
        RelayLockManagerTest.TestWakeLock::class,
        RelayLockManagerTest.TestWifiLock::class,
    ],
)
class RelayLockManagerTest {
    private val power = Shadow.newInstanceOf(PowerManager::class.java)
    private val wifi = Shadow.newInstanceOf(WifiManager::class.java)
    private val wakeLock = Shadow.extract<TestPowerManager>(power).lock
    private val wifiManager = Shadow.extract<TestWifiManager>(wifi)
    private val wifiLock = wifiManager.lock
    private val manager = RelayLockManager(power, wifi)

    @Test
    fun repeatedAcquireAndReleaseAreIdempotentUntilNextSession() {
        manager.acquire()
        manager.acquire()
        manager.release()
        manager.release()

        assertEquals(1, wakeLock.acquires)
        assertEquals(1, wifiLock.acquires)
        assertEquals(1, wakeLock.releases)
        assertEquals(1, wifiLock.releases)
        assertEquals(listOf(WifiManager.WIFI_MODE_FULL_LOW_LATENCY), wifiManager.modes)

        manager.acquire()
        assertEquals(2, wakeLock.acquires)
        assertEquals(2, wifiLock.acquires)
        manager.release()
    }

    @Test
    @Config(sdk = [33])
    @Suppress("DEPRECATION")
    fun olderDevicesUseHighPerformanceLockAndSkipReleaseForExpiredLocks() {
        manager.acquire()
        wakeLock.held = false
        wifiLock.held = false
        manager.release()
        manager.acquire()

        assertEquals(List(2) { WifiManager.WIFI_MODE_FULL_HIGH_PERF }, wifiManager.modes)
        assertEquals(2, wakeLock.acquires)
        assertEquals(0, wakeLock.releases)
        assertEquals(0, wifiLock.releases)
        manager.release()
    }

    @Test
    fun partialAcquisitionCanBeReleasedAfterWifiPermissionFailure() {
        wifiLock.denied = true

        assertFailsWith<SecurityException> { manager.acquire() }
        manager.release()
        manager.release()

        assertEquals(1, wakeLock.releases)
        assertEquals(0, wifiLock.releases)
    }

    @Implements(PowerManager::class)
    class TestPowerManager {
        private val instance = Shadow.newInstanceOf(PowerManager.WakeLock::class.java)
        val lock = Shadow.extract<TestWakeLock>(instance)

        @Implementation
        fun newWakeLock(flags: Int, tag: String): PowerManager.WakeLock {
            assertEquals(PowerManager.PARTIAL_WAKE_LOCK, flags)
            assertEquals("ozero::relay-provide", tag)
            return instance
        }
    }

    @Implements(WifiManager::class)
    class TestWifiManager {
        private val instance = Shadow.newInstanceOf(WifiManager.WifiLock::class.java)
        val lock = Shadow.extract<TestWifiLock>(instance)
        val modes = mutableListOf<Int>()

        @Implementation
        fun createWifiLock(mode: Int, tag: String): WifiManager.WifiLock {
            assertEquals("ozero::relay-provide", tag)
            modes += mode
            return instance
        }
    }

    @Implements(PowerManager.WakeLock::class)
    class TestWakeLock {
        var acquires = 0
        var releases = 0
        var held = false

        @Implementation
        fun acquire() {
            acquires++
            held = true
        }

        @Implementation
        fun release() {
            releases++
            held = false
        }

        @Implementation
        fun isHeld() = held
    }

    @Implements(WifiManager.WifiLock::class)
    class TestWifiLock {
        var acquires = 0
        var releases = 0
        var held = false
        var denied = false

        @Implementation
        fun acquire() {
            if (denied) throw SecurityException("permission denied")
            acquires++
            held = true
        }

        @Implementation
        fun release() {
            releases++
            held = false
        }

        @Implementation
        fun isHeld() = held
    }
}
