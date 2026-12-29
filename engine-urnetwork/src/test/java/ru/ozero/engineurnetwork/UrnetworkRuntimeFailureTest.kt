package ru.ozero.engineurnetwork

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import com.bringyour.sdk.DeviceLocal
import com.bringyour.sdk.IoLoop
import com.bringyour.sdk.IoLoopDoneCallback
import com.bringyour.sdk.LocalState
import com.bringyour.sdk.NetworkSpace
import com.bringyour.sdk.NetworkSpaceManager
import com.bringyour.sdk.Sdk
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.slot
import io.mockk.verify
import java.io.File
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.PersistentLogger
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.Upstream

@OptIn(ExperimentalCoroutinesApi::class)
class UrnetworkRuntimeFailureTest {
    private val app = mockk<Application>(relaxed = true) {
        every { filesDir } returns File(".")
    }
    private val bridge = RealUrnetworkSdkBridge(app, onIoLoopDied = {})
    private val failure = IllegalStateException("storage unavailable")

    private fun session(block: suspend () -> Unit) = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try {
            block()
        } finally {
            try {
                bridge.stop()
            } finally {
                Dispatchers.resetMain()
            }
        }
    }

    private suspend fun start() = bridge.start("", "", "", "session")

    @Test
    fun `a failed storage lookup leaves browse and startup retryable`() = session {
        every { app.filesDir } throws failure
        assertFalse(bridge.initDeviceForLocations("session", ""))
        assertEquals(UrnetworkSdkBridge.StartResult.Failed("runtime ensure failed"), start())
        assertFalse(bridge.isDeviceAvailable())
        assertNull(UrnetworkRuntime.manager())
        every { app.filesDir } returns File(".")
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        assertTrue(bridge.isDeviceAvailable())
    }

    @Test
    fun `startup failures retain their category without exposing SDK exception data`() = session {
        val messages = mutableListOf<String>()
        val errors = mutableListOf<Throwable>()
        val previous = PersistentLoggers.instance
        PersistentLoggers.instance = object : PersistentLogger {
            override fun trace(tag: String, msg: String) = Unit
            override fun debug(tag: String, msg: String) = Unit
            override fun info(tag: String, msg: String) = Unit
            override fun warn(tag: String, msg: String, t: Throwable?) {
                messages.add(msg)
                if (t != null) errors.add(t)
            }
            override fun error(tag: String, msg: String, t: Throwable?) {
                messages.add(msg)
                if (t != null) errors.add(t)
            }
        }
        try {
            val bootstrapper = mockk<UrnetworkJwtBootstrapper>()
            coEvery { bootstrapper.ensureClientJwt() } returns UrnetworkJwtBootstrapper.Result.AlreadyPresent
            val store = InMemoryUrnetworkConfigStore(UrnetworkConfig(byClientJwt = "fixture"))
            val engine = EngineUrnetwork(store, bridge, bootstrapper)
            every { app.filesDir } throws IllegalStateException("private-startup-secret")
            val config = EngineConfig.Urnetwork(jwtToken = "")
            assertEquals(StartResult.Failure("runtime ensure failed"), engine.start(config, Upstream.None))
            every { app.filesDir } returns File(".")
            val space = UrnetworkRuntime.ensure(app)
            space.deviceFactory = { throw IllegalStateException("private-startup-secret") }
            assertEquals(StartResult.Failure("DeviceLocal init failed"), engine.start(config, Upstream.None))
            assertTrue(messages.any { it.contains("runtime ensure failed") })
            assertTrue(messages.any { it.contains("DeviceLocal init failed") })
            assertTrue(messages.none { it.contains("private-startup-secret") })
            assertTrue(errors.isEmpty())
        } finally {
            PersistentLoggers.instance = previous
        }
    }

    @Test
    fun `controller exception releases device and lets a new one take ownership`() = session {
        val space = UrnetworkRuntime.ensure(app)
        val faulty = spyk(DeviceLocal(networkSpace = space))
        every { faulty.openConnectViewController() } throws failure
        space.deviceFactory = { faulty }
        assertEquals(UrnetworkSdkBridge.StartResult.Failed("ConnectViewController unavailable"), start())
        assertEquals(1, faulty.closeCount)
        assertNull(faulty.refreshListener)
        assertFalse(bridge.isDeviceAvailable())
        space.deviceFactory = { DeviceLocal(networkSpace = space) }
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        assertTrue(bridge.isRunning())
    }

    @Test
    fun `failed startup device close does not confirm stop for automatic retry`() = session {
        val space = UrnetworkRuntime.ensure(app)
        val faulty = spyk(DeviceLocal(networkSpace = space))
        every { faulty.openConnectViewController() } throws failure
        every { faulty.close() } throws failure
        space.deviceFactory = { faulty }
        assertIs<UrnetworkSdkBridge.StartResult.Failed>(start())
        bridge.stop()
        assertFalse(bridge.isStopConfirmed())
    }

    @Test
    fun `automatic retry waits for asynchronous io loop completion`() = session {
        val callback = slot<IoLoopDoneCallback>()
        val loop = mockk<IoLoop>(relaxed = true)
        mockkStatic(Sdk::class) {
            every { Sdk.newIoLoop(any(), any(), capture(callback)) } returns loop
            assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
            assertEquals(UrnetworkSdkBridge.AttachResult.Success, bridge.attachTun(42))
            bridge.stop()
            assertFalse(bridge.isStopConfirmed())
            callback.captured.ioLoopDone()
            assertTrue(bridge.isStopConfirmed())
        }
    }

    @Test
    fun `location device tolerates key persistence failure and loss of local state`() = session {
        val space = UrnetworkRuntime.ensure(app)
        val state = spyk(LocalState())
        every { state.instanceId } throws failure
        every { state.provideSecretKeys = any() } throws failure
        space.asyncLocalState.localState = state
        val active = spyk(DeviceLocal(networkSpace = space))
        space.deviceFactory = { active }
        assertTrue(bridge.initDeviceForLocations("session", ""))
        verify(exactly = 1) { state.provideSecretKeys = any() }
        assertNull(active.keysListener)
        space.asyncLocalState.localState = null
        every { active.providePaused = any() } throws failure
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        bridge.setProvideControlMode(UrnetworkProvideControlMode.ALWAYS)
        bridge.setProvideNetworkMode(UrnetworkProvideNetworkMode.ALL)
        assertEquals(UrnetworkProvideControlMode.ALWAYS.rawValue, active.provideControlMode)
        assertEquals(UrnetworkProvideNetworkMode.ALL.rawValue, active.provideNetworkMode)
        bridge.connectBestAvailable()
        assertTrue(bridge.runtimeSnapshot().connectIssued)
    }

    @Test
    fun `release timeouts and exceptions never retain a live device`() = session {
        for (timeout in listOf(false, true)) {
            val space = UrnetworkRuntime.ensure(app)
            assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
            val active = assertNotNull(space.device)
            mockkObject(UrnetworkRuntime) {
                coEvery { UrnetworkRuntime.release() } coAnswers {
                    if (timeout) awaitCancellation() else throw failure
                }
                bridge.stop()
                assertFalse(bridge.isStopConfirmed())
            }
            assertFalse(bridge.isRunning())
            assertFalse(bridge.isDeviceAvailable())
            assertEquals(1, active.closeCount)
            UrnetworkRuntime.release()
            assertNull(UrnetworkRuntime.space())
        }
    }

    @Test
    fun `SDK initialization can resume with cached active space after manager update fails`() = session {
        val manager = spyk(NetworkSpaceManager())
        val space = NetworkSpace()
        manager.activeNetworkSpace = space
        val memory = mockk<ActivityManager>()
        every { memory.memoryClass } returns 256
        every { app.getSystemService(Context.ACTIVITY_SERVICE) } returns memory
        mockkStatic(Sdk::class) {
            every { Sdk.newNetworkSpaceManager(any()) } returns manager
            every { Sdk.setMemoryLimit(any()) } throws failure
            every { Sdk.newLoginViewController(any()) } throws failure
            every { Sdk.freeMemory() } throws failure
            every { manager.updateNetworkSpace(any(), any()) } throws failure andThen space
            assertIs<UrnetworkSdkBridge.StartResult.Failed>(start())
            assertSame(manager, UrnetworkRuntime.manager())
            assertNull(UrnetworkRuntime.space())
            assertSame(space, UrnetworkRuntime.ensure(app))
            verify(exactly = 1) { Sdk.newNetworkSpaceManager(any()) }
            verify(exactly = 2) { Sdk.setMemoryLimit(64L * 1024 * 1024) }
            every { manager.activeNetworkSpace = null } throws failure
            assertFalse(UrnetworkRuntime.release())
            verify(exactly = 1) { Sdk.freeMemory() }
            assertNull(UrnetworkRuntime.space())
            assertNull(UrnetworkRuntime.manager())
        }
    }

    @Test
    fun `start and attach reject callers without a coroutine job`() {
        fun <T> withoutJob(block: suspend () -> T): T {
            var completed: Result<T>? = null
            block.startCoroutine(Continuation(EmptyCoroutineContext) { completed = it })
            return checkNotNull(completed).getOrThrow()
        }
        assertEquals(
            UrnetworkSdkBridge.StartResult.Failed("start called outside coroutine context"),
            withoutJob { start() },
        )
        assertEquals(
            UrnetworkSdkBridge.AttachResult.Failed("attachTun called outside coroutine context"),
            withoutJob { bridge.attachTun(42) },
        )
        assertFalse(bridge.isRunning())
    }
}
