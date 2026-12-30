package ru.ozero.engineurnetwork

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.engineurnetwork.auth.ClientJwtResult
import ru.ozero.engineurnetwork.auth.GuestJwtResult
import ru.ozero.engineurnetwork.auth.UrnetworkAuthService
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.ExitNodeStrategy
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.Upstream
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EngineUrnetworkPerformanceProfileTest {

    private val baseConfig = EngineConfig.Urnetwork(jwtToken = "")

    @Test
    fun `start применяет windowType QUALITY из configStore к bridge`() = runTest {
        val store = InMemoryUrnetworkConfigStore(
            UrnetworkConfig(
                byJwt = "j",
                byClientJwt = "cj",
                windowType = UrnetworkWindowType.QUALITY,
                fixedIpSize = false,
            ),
        )
        val bridge = FakeProfileBridge()
        val engine = EngineUrnetwork(
            store,
            bridge,
            RealUrnetworkJwtBootstrapper(store, FakeProfileAuthService(), null),
        )
        engine.start(baseConfig, Upstream.None)
        assertEquals(UrnetworkWindowType.QUALITY, bridge.lastAppliedWindowType)
        assertEquals(false, bridge.lastAppliedFixedIp)
    }

    @Test
    fun `start применяет windowType SPEED с fixedIp true из configStore к bridge`() = runTest {
        val store = InMemoryUrnetworkConfigStore(
            UrnetworkConfig(
                byJwt = "j",
                byClientJwt = "cj",
                windowType = UrnetworkWindowType.SPEED,
                fixedIpSize = true,
            ),
        )
        val bridge = FakeProfileBridge()
        val engine = EngineUrnetwork(
            store,
            bridge,
            RealUrnetworkJwtBootstrapper(store, FakeProfileAuthService(), null),
        )
        engine.start(baseConfig, Upstream.None)
        assertEquals(UrnetworkWindowType.SPEED, bridge.lastAppliedWindowType)
        assertEquals(true, bridge.lastAppliedFixedIp)
    }

    @Test
    fun `start применяет AUTO windowType из configStore (AUTO не skipped на уровне engine)`() = runTest {
        val store = InMemoryUrnetworkConfigStore(
            UrnetworkConfig(
                byJwt = "j",
                byClientJwt = "cj",
                windowType = UrnetworkWindowType.AUTO,
                fixedIpSize = false,
            ),
        )
        val bridge = FakeProfileBridge()
        val engine = EngineUrnetwork(
            store,
            bridge,
            RealUrnetworkJwtBootstrapper(store, FakeProfileAuthService(), null),
        )
        engine.start(baseConfig, Upstream.None)
        assertEquals(UrnetworkWindowType.AUTO, bridge.lastAppliedWindowType)
    }

    @Test
    fun `start пробрасывает allowDirect=true в bridge — anonymization OFF по умолчанию`() = runTest {
        val store = InMemoryUrnetworkConfigStore(
            UrnetworkConfig(
                byJwt = "j",
                byClientJwt = "cj",
                windowType = UrnetworkWindowType.QUALITY,
                fixedIpSize = false,
                allowDirect = true,
            ),
        )
        val bridge = FakeProfileBridge()
        val engine = EngineUrnetwork(
            store,
            bridge,
            RealUrnetworkJwtBootstrapper(store, FakeProfileAuthService(), null),
        )
        engine.start(baseConfig, Upstream.None)
        assertEquals(true, bridge.lastAppliedAllowDirect)
    }

    @Test
    fun `start пробрасывает allowDirect=false в bridge при AUTO — anonymization ON применяется к AUTO профилю`() =
        runTest {
            val store = InMemoryUrnetworkConfigStore(
                UrnetworkConfig(
                    byJwt = "j",
                    byClientJwt = "cj",
                    windowType = UrnetworkWindowType.AUTO,
                    fixedIpSize = false,
                    allowDirect = false,
                ),
            )
            val bridge = FakeProfileBridge()
            val engine = EngineUrnetwork(
                store,
                bridge,
                RealUrnetworkJwtBootstrapper(store, FakeProfileAuthService(), null),
            )
            engine.start(baseConfig, Upstream.None)
            assertEquals(UrnetworkWindowType.AUTO, bridge.lastAppliedWindowType)
            assertEquals(false, bridge.lastAppliedAllowDirect)
        }

    @Test
    fun `start пробрасывает allowDirect=false с QUALITY windowType — комбинация anonymization+quality`() = runTest {
        val store = InMemoryUrnetworkConfigStore(
            UrnetworkConfig(
                byJwt = "j",
                byClientJwt = "cj",
                windowType = UrnetworkWindowType.QUALITY,
                fixedIpSize = true,
                allowDirect = false,
            ),
        )
        val bridge = FakeProfileBridge()
        val engine = EngineUrnetwork(
            store,
            bridge,
            RealUrnetworkJwtBootstrapper(store, FakeProfileAuthService(), null),
        )
        engine.start(baseConfig, Upstream.None)
        assertEquals(UrnetworkWindowType.QUALITY, bridge.lastAppliedWindowType)
        assertEquals(true, bridge.lastAppliedFixedIp)
        assertEquals(false, bridge.lastAppliedAllowDirect)
    }

    private class FakeProfileBridge : UrnetworkSdkBridge {
        var lastAppliedWindowType: UrnetworkWindowType? = null
        var lastAppliedFixedIp: Boolean? = null
        var lastAppliedAllowDirect: Boolean? = null
        override fun applyPerformanceProfile(
            windowType: UrnetworkWindowType,
            fixedIpSize: Boolean,
            allowDirect: Boolean,
        ) {
            lastAppliedWindowType = windowType
            lastAppliedFixedIp = fixedIpSize
            lastAppliedAllowDirect = allowDirect
        }
        override suspend fun start(walletAddress: String, apiUrl: String, connectUrl: String, byClientJwt: String) =
            UrnetworkSdkBridge.StartResult.Success
        override suspend fun stop() = Unit
        override fun isRunning() = false
        override suspend fun attachTun(tunFd: Int) = UrnetworkSdkBridge.AttachResult.Success
        override fun connectTo(location: UrnetworkSdkBridge.LocationToken) = Unit
        override fun connectBestAvailable() = Unit
        override fun selectedLocation(): UrnetworkSdkBridge.LocationToken? = null
        override fun openLocationsViewController(): com.bringyour.sdk.LocationsViewController? = null
        override fun setProvidePaused(paused: Boolean) = Unit
        override fun isProvidePaused() = false
        override fun peerCount() = 0
        override fun unpaidByteCount() = 0L
        override fun fetchTransferStats() = Unit
        override suspend fun fetchSubscriptionBalance(): UrnetworkSdkBridge.SubscriptionBalanceSnapshot? = null
    }

    private class FakeProfileAuthService : ru.ozero.engineurnetwork.auth.UrnetworkAuthService {
        override suspend fun acquireGuestJwt() = ru.ozero.engineurnetwork.auth.GuestJwtResult.Success("j")
        override suspend fun acquireClientJwt(byJwt: String) =
            ru.ozero.engineurnetwork.auth.ClientJwtResult.Success("cj")
    }
}
