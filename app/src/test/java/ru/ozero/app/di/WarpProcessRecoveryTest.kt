package ru.ozero.app.di

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.ozero.app.warp.WarpEngineService
import ru.ozero.commonvpn.RuntimeFailureRouter
import ru.ozero.commonvpn.TunnelController
import ru.ozero.enginescore.EngineId
import ru.ozero.enginewarp.IWarpEngineProcess
import ru.ozero.enginewarp.WarpConfig
import ru.ozero.enginewarp.WarpConfigSlot
import ru.ozero.enginewarp.WarpConfigSlotStore
import ru.ozero.enginewarp.WarpEngineServiceActions
import ru.ozero.enginewarp.WarpSdkBridge
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class WarpProcessRecoveryTest {
    @get:Rule val folder = TemporaryFolder()

    private val controller = TunnelController()
    private val failures = mutableListOf<Pair<EngineId, String>>()
    private val router = RuntimeFailureRouter().apply { bind { owner, reason -> failures.add(owner to reason) } }
    private val process = mockk<IWarpEngineProcess>(relaxed = true)
    private val binder = mockk<IBinder>()
    private val death = slot<IBinder.DeathRecipient>()
    private val component = ComponentName(RuntimeEnvironment.getApplication(), WarpEngineService::class.java)
    private val connections = mutableListOf<ServiceConnection>()
    private val released = mutableListOf<ServiceConnection>()
    private val actions = mutableListOf<String?>()
    private var allowBinding = true
    private val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun startForegroundService(service: Intent): ComponentName {
            actions += service.action
            return component
        }

        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
            assertEquals(component, service.component)
            assertEquals(Context.BIND_IMPORTANT or Context.BIND_AUTO_CREATE, flags)
            connections += conn
            if (allowBinding) conn.onServiceConnected(component, binder)
            return allowBinding
        }

        override fun unbindService(conn: ServiceConnection) {
            released += conn
        }

        override fun stopService(service: Intent): Boolean {
            actions += service.action
            return true
        }
    }
    private val bridge = WarpModule.provideWarpSdkBridge(context, router, controller)

    init {
        every { binder.queryLocalInterface(any()) } returns process
        justRun { binder.linkToDeath(capture(death), 0) }
        every { binder.unlinkToDeath(any(), 0) } returns true
        every { process.startProxy(any(), any(), any(), 2080) } returns 0
    }

    private suspend fun start() = bridge.startProxy("test", "[Interface]\n[Peer]", folder.root.path, 2080) { true }

    @Test
    fun lossDuringEachTelegramPhaseUsesCurrentOwnerAndReconnects() = runBlocking {
        val id = EngineId.TGWSS
        controller.onProbing(id)
        assertEquals(WarpSdkBridge.ProxyResult.Success, start())
        death.captured.binderDied()

        controller.onConnecting(id)
        assertEquals(WarpSdkBridge.ProxyResult.Success, start())
        connections.last().onServiceDisconnected(component)

        controller.onEngineStarted(id, 2080)
        assertEquals(WarpSdkBridge.ProxyResult.Success, start())
        connections.last().onBindingDied(component)

        controller.onEngineDied(id, "lost")
        assertEquals(WarpSdkBridge.ProxyResult.Success, start())
        death.captured.binderDied()
        bridge.stopProxy()

        assertEquals(List(4) { id to "remote-binder-died" }, failures)
        assertEquals(4, connections.distinct().size)
        assertEquals(connections, released)
        assertFalse(bridge.isRunning())
        verify(exactly = 0) { process.stopProxy() }
    }

    @Test
    fun ownerIsResolvedAtDeathEvenIfEngineChangedAfterBinding() = runBlocking {
        controller.onProbing(EngineId.TGWSS)
        assertEquals(WarpSdkBridge.ProxyResult.Success, start())
        controller.reset()
        controller.onProbing(EngineId.WARP)
        controller.onConnecting(EngineId.WARP)
        controller.onEngineStarted(EngineId.WARP, 2080)
        death.captured.binderDied()
        controller.reset()
        assertEquals(WarpSdkBridge.ProxyResult.Success, start())
        death.captured.binderDied()
        bridge.stopProxy()
        assertEquals(List(2) { EngineId.WARP to "remote-binder-died" }, failures)
        assertEquals(connections, released)
    }

    @Test
    fun rejectedBindingCanRetryAndNormalStopDoesNotReportCrash() = runBlocking {
        allowBinding = false
        assertTrue(start() is WarpSdkBridge.ProxyResult.Failed)
        assertFalse(bridge.isRunning())
        assertEquals(connections, released)

        allowBinding = true
        assertEquals(WarpSdkBridge.ProxyResult.Success, start())
        assertTrue(bridge.isRunning())
        bridge.stopProxy()
        assertFalse(bridge.isRunning())
        assertEquals(connections, released)
        assertEquals(
            List(2) { listOf(WarpEngineServiceActions.START_SESSION, WarpEngineServiceActions.STOP_SESSION) }.flatten(),
            actions.toList(),
        )
        verify(exactly = 1) { binder.unlinkToDeath(death.captured, 0) }
        verify(exactly = 1) { process.resetProxyGlobals() }
        verify(exactly = 1) { process.stopProxy() }
        assertTrue(failures.isEmpty())
    }

    @Test
    fun bothRuntimeObserversIgnoreRenamesAndDetectEndpointChangesAndRemoval() = runBlocking {
        val config = WarpConfig(
            "private",
            peerPublicKey = "peer",
            peerEndpoint = "192.0.2.1:443",
            interfaceAddressV4 = "192.0.2.2",
            interfaceAddressV6 = "2001:db8::1"
        )
        val slot = WarpConfigSlot(name = "original", config = config, isActive = true)
        val store = mockk<WarpConfigSlotStore>()
        every { store.activeSlot() } returns flowOf(
            slot,
            slot.copy(name = "renamed"),
            slot.copy(config = config.copy(peerEndpoint = "192.0.2.3:443")),
            null,
        )
        val providers = listOf(
            WarpModule.provideWarpRuntimeConfigProvider(store),
            WarpModule.provideTelegramWarpRuntimeConfigProvider(store),
        )
        assertEquals(listOf(EngineId.WARP, EngineId.TGWSS), providers.map { it.engineId })
        providers.forEach {
            assertFalse(it.includeStarting)
            assertFalse(it.replayAfterStarting)
            val changes = it.changes.toList()
            assertEquals(4, changes.size)
            assertEquals(changes[0], changes[1])
            assertNotEquals(changes[1], changes[2])
            assertNull(changes[3])
        }
    }
}
