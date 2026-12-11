package ru.ozero.engineurnetwork

import android.app.Application
import com.bringyour.sdk.Api
import com.bringyour.sdk.AuthNetworkClientResult
import com.bringyour.sdk.NetworkCreateResult
import com.bringyour.sdk.NetworkCreateResultNetwork
import com.bringyour.sdk.NetworkSpace
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.EnginePreflight
import ru.ozero.enginescore.EngineStats
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.TunAttachResult
import ru.ozero.enginescore.Upstream
import ru.ozero.engineurnetwork.auth.RealUrnetworkAuthService
import ru.ozero.engineurnetwork.auth.UrnetworkDeviceIdentity
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class UrnetworkEngineSessionFallbackTest {
    private val app = mockk<Application> {
        every { filesDir } returns File(".")
        every { getSystemService(any<String>()) } returns null
    }

    @Test
    fun `guest fallback survives a failed client exchange and retries without recreating the network`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val store = InMemoryUrnetworkConfigStore()
        val bridge = RealUrnetworkSdkBridge(app)
        val identity = object : UrnetworkDeviceIdentity {
            override suspend fun pubkeyBase58() = "public"
            override suspend fun sign(message: ByteArray): ByteArray = error("signing unavailable")
        }
        val bootstrap = RealUrnetworkJwtBootstrapper(store, RealUrnetworkAuthService(app), identity)
        val engine = EngineUrnetwork(store, bridge, bootstrap, pluginScope = backgroundScope)
        try {
            val space: NetworkSpace = UrnetworkRuntime.ensure(app)
            val api = Api()
            space.api = api
            var creations = 0
            api.create = { args, callback ->
                creations++
                assertTrue(args.guestMode)
                callback.result(NetworkCreateResult(NetworkCreateResultNetwork("guest")), null)
            }
            api.client = { _, callback -> callback.result(null, Exception("temporarily unavailable")) }
            val config = EngineConfig.Urnetwork(jwtToken = "", region = null)

            assertIs<StartResult.Failure>(engine.start(config, Upstream.None))
            assertEquals("guest", store.snapshot.byJwt)
            assertNull(store.snapshot.byClientJwt)
            assertFalse(bridge.isDeviceAvailable())
            assertEquals(EngineStats(), engine.stats().first())

            api.client = { _, callback -> callback.result(AuthNetworkClientResult("client"), null) }
            assertEquals(StartResult.Success(0), engine.start(config, Upstream.None))
            assertEquals(1, creations)
            assertEquals("guest", api.byJwt)
            assertEquals("client", store.snapshot.byClientJwt)
            assertEquals("client", space.asyncLocalState.localState?.byClientJwt)
            assertTrue(bridge.isRunning())
            assertEquals(TunAttachResult.Success, engine.attachTun(12))
            assertEquals(EnginePlugin.ReadyResult.Ready, engine.awaitReady())
            engine.stop()
            assertEquals(1, assertNotNull(space.device).closeCount)
            assertEquals(EngineStats(), engine.stats().first())
        } finally {
            try {
                engine.stop()
            } finally {
                Dispatchers.resetMain()
            }
        }
    }

    @Test
    fun `location read failure preserves config region and partial tunnel state stays pending`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val source = InMemoryUrnetworkConfigStore(UrnetworkConfig(byClientJwt = "client"))
        var failNextRead = false
        val store = object : UrnetworkConfigStore by source {
            override fun config(): Flow<UrnetworkConfig> {
                if (failNextRead) {
                    failNextRead = false
                    error("location unavailable")
                }
                return source.config()
            }
        }
        val sdk = RealUrnetworkSdkBridge(app)
        var preferred: UrnetworkLocationSelection? = null
        val bridge = object : UrnetworkSdkBridge by sdk {
            override suspend fun start(walletAddress: String, apiUrl: String, connectUrl: String, byClientJwt: String) =
                sdk.start(walletAddress, apiUrl, connectUrl, byClientJwt).also { failNextRead = true }

            override fun setPreferredLocation(selection: UrnetworkLocationSelection?) {
                preferred = selection
            }
        }
        val engine = EngineUrnetwork(
            store,
            bridge,
            RealUrnetworkJwtBootstrapper(store, RealUrnetworkAuthService(app), null),
            pluginScope = backgroundScope,
            startupReadyTimeoutMs = 22,
            startupReadyPollMs = 1,
        )
        try {
            val space: NetworkSpace = UrnetworkRuntime.ensure(app)
            val config = EngineConfig.Urnetwork(jwtToken = "", region = " fr ")
            assertEquals(StartResult.Success(0), engine.start(config, Upstream.None))
            assertEquals(UrnetworkLocationSelection("FR", null, null), preferred)
            val device = assertNotNull(space.device)
            val controller = assertNotNull(device.controller)
            controller.failConnect = true
            assertEquals(TunAttachResult.Success, engine.attachTun(22))
            assertTrue(device.tunnelStarted)
            assertFalse(bridge.runtimeSnapshot().connectIssued)
            val before = testScheduler.currentTime
            assertIs<EnginePlugin.ReadyResult.Timeout>(engine.awaitReady())
            assertEquals(22L, testScheduler.currentTime - before)

            controller.connectionStatus = "connecting"
            assertIs<EnginePlugin.ReadyResult.Timeout>(engine.awaitReady())
            controller.failConnect = false
            assertEquals(EnginePlugin.RecoverResult.Success, engine.recover())
            assertEquals(EnginePlugin.ReadyResult.Ready, engine.awaitReady())
            assertEquals(2, controller.bestAttempts)
            assertIs<EnginePreflight.Result.Fail>(engine.preflight().probe { false })
        } finally {
            try {
                engine.stop()
            } finally {
                Dispatchers.resetMain()
            }
        }
    }
}
