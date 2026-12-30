package ru.ozero.app.di

import android.app.Application
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.ozero.commonvpn.OzeroVpnService
import ru.ozero.commonvpn.TunnelController
import ru.ozero.commonvpn.TunnelState
import ru.ozero.enginescore.EngineId
import ru.ozero.engineurnetwork.UrnetworkSdkBridge
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UrnetworkContractStopIntentTest {
    @Test
    fun insufficientBalanceRequestsForegroundVpnStopWithReason() {
        val application = RuntimeEnvironment.getApplication()
        val started = CountDownLatch(1)
        val captured = AtomicReference<Intent>()
        val context = object : ContextWrapper(application) {
            override fun startForegroundService(service: Intent): ComponentName? {
                captured.set(service)
                started.countDown()
                return service.component
            }
        }
        val bridge = mockk<UrnetworkSdkBridge>()
        val tunnel = mockk<TunnelController>()
        every { bridge.contractStatus() } returns MutableStateFlow(
            UrnetworkSdkBridge.ContractStatusSnapshot(true, false, false),
        )
        every { tunnel.state } returns MutableStateFlow<TunnelState>(
            TunnelState.Connected(EngineId.URNETWORK, socksPort = 0),
        )
        val observer = UrnetworkModule.provideUrnetworkContractStatusObserver(context, bridge, tunnel)
        try {
            observer.start()
            assertTrue(started.await(5, TimeUnit.SECONDS), "Foreground VPN stop was not requested")
            val intent = assertNotNull(captured.get())
            assertEquals(ComponentName(application, OzeroVpnService::class.java), intent.component)
            assertEquals(OzeroVpnService.ACTION_STOP, intent.action)
            assertEquals("urnetwork-insufficient-balance", intent.getStringExtra("stop_reason"))
        } finally {
            observer.stop()
        }
    }
}
