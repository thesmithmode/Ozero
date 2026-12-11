package ru.ozero.enginewarp

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class RemoteAwgRuntimeBehaviorTest {
    private val serviceComponent = ComponentName("ru.ozero.test", "ru.ozero.test.WarpService")

    @Test
    fun `disconnect clears binder and next call binds again`() {
        val context = mockk<Context>(relaxed = true)
        val connections = mutableListOf<ServiceConnection>()
        val process = FakeEngineProcess()
        every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } answers {
            secondArg<ServiceConnection>().also { connection ->
                connections += connection
                connection.onServiceConnected(serviceComponent, process)
            }
            true
        }
        val diedCallbacks = mutableListOf<Unit>()
        val runtime = RemoteAwgRuntime(context, serviceComponent) { diedCallbacks += Unit }

        assertEquals("fake-warp", runtime.version())
        assertEquals(1, connections.size)
        connections.single().onServiceDisconnected(serviceComponent)

        assertEquals("fake-warp", runtime.version())
        assertEquals(2, connections.size)
        assertEquals(1, diedCallbacks.size)
        verify(exactly = 1) { context.unbindService(connections.first()) }

        runtime.close()
        verify(exactly = 2) { context.unbindService(any()) }
        verify(exactly = 1) {
            context.stopService(match<Intent> { it.action == WarpEngineServiceActions.STOP_SESSION })
        }
    }

    @Test
    fun `forceTerminate reaches the active process and releases the service connection`() {
        val context = mockk<Context>(relaxed = true)
        lateinit var connection: ServiceConnection
        val process = FakeEngineProcess()
        every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } answers {
            connection = secondArg<ServiceConnection>()
            connection.onServiceConnected(serviceComponent, process)
            true
        }
        val runtime = RemoteAwgRuntime(context, serviceComponent)

        assertEquals("fake-warp", runtime.version())
        runtime.forceTerminate()

        assertEquals(1, process.forceTerminateCalls)
        verify(exactly = 1) { context.unbindService(connection) }
        verify(exactly = 1) {
            context.stopService(match<Intent> { it.action == WarpEngineServiceActions.STOP_SESSION })
        }
    }

    private class FakeEngineProcess : IWarpEngineProcess.Stub() {
        var forceTerminateCalls = 0

        override fun turnOn(
            tunFd: ParcelFileDescriptor?,
            name: String?,
            iniConfig: String?,
            uapiPath: String?,
        ): Int = 1

        override fun turnOff(handle: Int) = Unit
        override fun socketV4Fd(handle: Int): ParcelFileDescriptor? = null
        override fun socketV6Fd(handle: Int): ParcelFileDescriptor? = null
        override fun version(): String = "fake-warp"

        override fun turnOnAndGetSockets(
            tunFd: ParcelFileDescriptor?,
            name: String?,
            iniConfig: String?,
            uapiPath: String?,
        ): WarpTurnOnResult = WarpTurnOnResult(1, null, null)

        override fun startProxy(name: String?, iniConfig: String?, uapiPath: String?, port: Int): Int = 1
        override fun stopProxy() = Unit
        override fun resetProxyGlobals() = Unit
        override fun forceTerminate() {
            forceTerminateCalls++
        }
    }
}
