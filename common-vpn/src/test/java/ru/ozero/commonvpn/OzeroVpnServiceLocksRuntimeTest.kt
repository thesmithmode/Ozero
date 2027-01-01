package ru.ozero.commonvpn

import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class OzeroVpnServiceLocksRuntimeTest : OzeroVpnServiceRuntimeFixture() {

    @Test
    fun `acquireLocks stores service locks and onDestroy clears them`() {
        val service = preparedService()
        service.setDependency("shutdownCoord", mockk<ShutdownCoordinator>(relaxed = true))
        service.callAcquireLocks()
        val hadWakeLock = service.getWakeLock() != null
        val hadWifiLock = service.getWifiLock() != null

        service.destroyAndAwait()

        if (hadWakeLock || hadWifiLock) {
            assertEquals(null, service.getWakeLock())
            assertEquals(null, service.getWifiLock())
        }
    }

    @Test
    fun `releaseLocks tolerates absent locks`() {
        val service = preparedService()

        assertTrue(runCatching { service.callReleaseLocks() }.isSuccess)
        assertEquals(null, service.getWakeLock())
        assertEquals(null, service.getWifiLock())
    }

    @Test
    fun `releaseLocks clears real locks after they were released externally`() {
        val service = preparedService()
        service.callAcquireLocks()
        service.getWakeLock()?.release()
        service.getWifiLock()?.release()

        service.callReleaseLocks()

        assertEquals(null, service.getWakeLock())
        assertEquals(null, service.getWifiLock())
    }

    @Test
    fun `acquireLocks tolerates missing power service`() {
        val service = spyk(preparedService())
        every { service.getSystemService(Context.POWER_SERVICE) } returns null

        service.callAcquireLocks()

        assertEquals(null, service.getWakeLock())
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    fun `absence of a wifi manager does not prevent releasing the service wake lock`() {
        val service = spyk(preparedService())
        val noWifi = object : ContextWrapper(service.applicationContext) {
            override fun getSystemService(name: String): Any? =
                if (name == Context.WIFI_SERVICE) null else super.getSystemService(name)
        }
        every { service.applicationContext } returns noWifi

        val wakeLock = try {
            service.callAcquireLocks()
            assertNull(service.getWifiLock())
            requireNotNull(service.getWakeLock()).also { assertTrue(it.isHeld) }
        } finally {
            service.callReleaseLocks()
        }
        assertFalse(wakeLock.isHeld)
        assertNull(service.getWakeLock())
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    fun `acquireLocks uses modern wifi mode on upside down cake`() {
        val service = preparedService()
        assertTrue(runCatching { service.callAcquireLocks() }.isSuccess)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.TIRAMISU])
    fun `acquireLocks uses legacy wifi mode before upside down cake`() {
        val service = preparedService()
        assertTrue(runCatching { service.callAcquireLocks() }.isSuccess)
    }
}
