package ru.ozero.enginewarp

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.EngineStats
import ru.ozero.enginescore.ProbeResult
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.TunAttachResult
import ru.ozero.enginescore.probe.Socks5HandshakeProbe
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class WarpEngineFailureRecoveryTest {
    private val config = WarpConfig(
        privateKey = "test",
        peerPublicKey = "peer",
        peerEndpoint = "192.0.2.1:2408",
        interfaceAddressV4 = "192.0.2.2/32",
        interfaceAddressV6 = "2001:db8::1/128",
    )
    private val store = mockk<WarpConfigSlotStore>()
    private val bridge = mockk<WarpSdkBridge>(relaxed = true)
    private val auto = object : WarpAutoConfig {
        override suspend fun register(onProgress: ((String) -> Unit)?) =
            Result.success(RegisteredWarpConfig(config, ""))
    }
    private val closed = mutableListOf<Int>()

    init {
        every { store.activeSlot() } returns flowOf(WarpConfigSlot(name = "test", config = config))
        coEvery { bridge.attachTun(any(), any(), any(), any(), any()) } returns WarpSdkBridge.AttachResult.Success
        coEvery { bridge.startProxy(any(), any(), any(), any(), any()) } returns WarpSdkBridge.ProxyResult.Success
    }

    private fun engine(scope: CoroutineScope, context: Context? = null) = EngineWarp(
        autoConfig = auto,
        configStore = store,
        sdkBridge = bridge,
        uapiPathProvider = { "test" },
        context = context,
        handshakeChecker = { _, _ -> true },
        uapiStateReader = { _, _ -> WarpUapiState(null, 0, 0, 1) },
        warpReadyTimeoutMs = 100L,
        warpReadyPollMs = 10L,
        runtimeControl = WarpRuntimeControl(pluginScope = scope, rawFdCloser = { closed.add(it) }),
    )

    @Test
    fun successfulRecoveryReplacesNetworkCallbackAndOnlyStopReleasesOwnedDescriptor() = runTest {
        val manager = mockk<ConnectivityManager>(relaxed = true)
        val context = mockk<Context>()
        every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns manager
        val callbacks = mutableListOf<ConnectivityManager.NetworkCallback>()
        justRun { manager.registerDefaultNetworkCallback(capture(callbacks)) }
        val engine = engine(backgroundScope, context)

        assertIs<StartResult.Success>(engine.start(EngineConfig.Warp))
        assertEquals(TunAttachResult.Success, engine.attachTun(42))
        val first = callbacks.single()
        first.onAvailable(mockk<Network>())
        assertIs<EnginePlugin.RecoverResult.Failed>(engine.recover())
        assertEquals(EnginePlugin.RecoverResult.Success, engine.recover())

        assertEquals(2, callbacks.size)
        assertNotSame(first, callbacks.last())
        verify(exactly = 1) { manager.unregisterNetworkCallback(first) }
        assertTrue(closed.isEmpty())
        callbacks.last().onAvailable(mockk<Network>())
        verify(exactly = 2) { bridge.reprotectSockets() }
        coVerify(exactly = 2) { bridge.attachTun(any(), 42, any(), any(), any()) }

        engine.stop()
        verify(exactly = 1) { manager.unregisterNetworkCallback(callbacks.last()) }
        assertEquals(listOf(42), closed)
        assertEquals(EngineStats(), engine.stats().first())
    }

    @Test
    fun disappearingConnectivityServiceDoesNotPreventRecoveryOrShutdown() = runTest {
        val manager = mockk<ConnectivityManager>(relaxed = true)
        val context = mockk<Context>()
        every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returnsMany
            listOf(manager, null, manager, null)
        val engine = engine(backgroundScope, context)
        assertIs<StartResult.Success>(engine.start(EngineConfig.Warp))
        assertEquals(TunAttachResult.Success, engine.attachTun(43))
        assertIs<EnginePlugin.RecoverResult.Failed>(engine.recover())
        assertEquals(EnginePlugin.RecoverResult.Success, engine.recover())
        engine.stop()
        verify(exactly = 2) { manager.registerDefaultNetworkCallback(any()) }
        verify(exactly = 0) { manager.unregisterNetworkCallback(any<ConnectivityManager.NetworkCallback>()) }
        assertEquals(listOf(43), closed)
        coVerify(exactly = 2) { bridge.detachTun() }
    }

    @Test
    fun proxyRetriesHandshakeThenReportsLaterProbeFailureWithItsCause() = runTest {
        val engine = engine(backgroundScope)
        assertIs<StartResult.Success>(engine.start(EngineConfig.WarpProxy(2080)))
        val failure = IOException("refused")
        mockkObject(Socks5HandshakeProbe) {
            coEvery { Socks5HandshakeProbe.probe("127.0.0.1", 2080, any()) } throws failure andThen 8L
            assertEquals(EnginePlugin.ReadyResult.Ready, engine.awaitReady())
            coVerify(exactly = 2) { Socks5HandshakeProbe.probe("127.0.0.1", 2080, any()) }
            val stats = engine.stats().first()
            assertEquals(1, stats.activeConnections)
            assertTrue(stats.connectedSince > 0L)
            coEvery { Socks5HandshakeProbe.probe(any(), any(), any()) } throws failure
            val result = assertIs<ProbeResult.Failure>(engine.probe())
            assertSame(failure, result.cause)
            assertEquals("WARP proxy probe failed: refused", result.reason)
        }
        engine.stop()
        assertEquals(EngineStats(), engine.stats().first())
    }

    @Test
    fun failedPersistenceOrActivationStillUsesFreshConfiguration() = runTest {
        every { store.activeSlot() } returns flowOf(null)
        coEvery { store.addSlot(any(), any(), any(), any()) } throws IOException("storage unavailable") andThenThrows
            WarpConfigDuplicateException("existing", "duplicate")
        coEvery { store.setActive("existing") } throws IOException("activation failed")
        repeat(2) {
            val engine = engine(backgroundScope)
            assertIs<StartResult.Success>(engine.start(EngineConfig.Warp))
            assertEquals("192.0.2.2", engine.tunSpec()?.ipv4Address)
            engine.stop()
        }
        coVerify(exactly = 2) { store.addSlot(any(), config, "", emptyList()) }
        coVerify(exactly = 1) { store.setActive("existing") }
    }

    @Test
    fun failedForcedTerminationLeavesCleanupPendingUntilActualCompletion() = runTest {
        coEvery { bridge.stopProxy() } coAnswers { awaitCancellation() }
        every { bridge.forceTerminate() } throws IOException("binder unavailable")
        val cleanup = WarpRuntimeCleanupCoordinator(
            bridge,
            backgroundScope,
            WarpRuntimeControl(stopCleanupTimeoutMs = 20, forceTerminationJoinTimeoutMs = 5, startCleanupWaitMs = 10),
        )
        cleanup.stopRuntime()
        assertFalse(cleanup.awaitPreviousCleanup())
        verify(exactly = 2) { bridge.forceTerminate() }
        coVerify(exactly = 1) { bridge.stopProxy() }
        coVerify(exactly = 0) { bridge.detachTun() }
    }

    @Test
    fun detachFailureDoesNotLeaveACompletedCleanupBlockingNextStart() = runTest {
        coEvery { bridge.detachTun() } throws IOException("already detached")
        val cleanup = WarpRuntimeCleanupCoordinator(bridge, backgroundScope, WarpRuntimeControl())
        cleanup.stopRuntime()
        assertTrue(cleanup.awaitPreviousCleanup())
        cleanup.stopRuntime()
        coVerify(exactly = 2) { bridge.detachTun() }
        verify(exactly = 0) { bridge.forceTerminate() }
    }

    @Test
    fun unknownIniSectionsTriggerRestartButCommentsAndKnownFieldWhitespaceDoNot() {
        val raw = """
            [Interface]
            PrivateKey = test
            Address = 192.0.2.2/32
            [Peer]
            PublicKey = peer
            Endpoint = 192.0.2.1:2408
            AllowedIPs = 0.0.0.0/0
        """.trimIndent()
        val slot = WarpConfigSlot(name = "test", config = config)
        fun fingerprint(extra: String) = slot.copy(rawIniOverride = "$raw\n$extra").runtimeFingerprint()
        assertEquals(fingerprint(""), fingerprint("# comment"))
        assertFalse(fingerprint("").equals("test"))
        assertFalse(fingerprint("[Custom]\nMode = a") == fingerprint("[Custom]\nMode = b"))
        assertFalse(fingerprint("[ ]\nflag") == fingerprint("[ ]\nother"))
        assertFalse(fingerprint("PresharedKey = a") == fingerprint("PresharedKey = b"))
        assertFalse(fingerprint("[broken") == fingerprint("[Custom]"))
    }

    @Test
    fun disabledIpv6KeepsOnlyNonEmptyIpv4ItemsInTunnelIni() = runTest {
        val raw = """
            [Interface]
            PrivateKey = test
            Address = 192.0.2.2/32, ,2001:db8::1/128
            DNS = , 192.0.2.53, 2001:db8::53
            [Peer]
            PublicKey = peer
            Endpoint = 192.0.2.1:2408
            AllowedIPs = ,0.0.0.0/0, ::/0,
        """.trimIndent()
        val selected = WarpConfigSlot(name = "test", config = config, rawIniOverride = raw)
        every { store.activeSlot() } returns flowOf(selected)
        val engine = engine(backgroundScope)
        assertIs<StartResult.Success>(engine.start(EngineConfig.Warp))
        assertEquals(TunAttachResult.Success, engine.attachTun(44))
        coVerify(exactly = 1) {
            bridge.attachTun(
                any(),
                44,
                match {
                    "Address = 192.0.2.2/32" in it.lines() &&
                        "DNS = 192.0.2.53" in it.lines() &&
                        "AllowedIPs = 0.0.0.0/0" in it.lines() &&
                        "2001:db8" !in it
                },
                any(),
                any(),
            )
        }
        engine.stop()
        assertEquals(listOf(44), closed)
    }

    @Test
    fun fallbackToFirstEndpointWhenAllCandidatesFailPreservesPort() = runTest {
        val candidates = listOf("192.0.2.4:443", "192.0.2.5:8080")
        every { store.activeSlot() } returns flowOf(
            WarpConfigSlot(name = "test", config = config, endpointList = candidates),
        )
        val prober = mockk<WarpEndpointProber>()
        coEvery { prober.probe(candidates) } returns candidates.map {
            WarpEndpointProber.ProbeResult(it, Long.MAX_VALUE)
        }
        val engine = EngineWarp(
            auto, store, bridge, { "test" }, endpointProber = prober,
            runtimeControl = WarpRuntimeControl(pluginScope = backgroundScope, rawFdCloser = { closed.add(it) }),
        )
        assertIs<StartResult.Success>(engine.start(EngineConfig.Warp))
        assertEquals(TunAttachResult.Success, engine.attachTun(45))
        coVerify(exactly = 1) { bridge.attachTun(any(), 45, match { candidates.first() in it }, any(), any()) }
        engine.stop()
        assertEquals(listOf(45), closed)
    }

    @Test
    fun addressClassificationTreatsBareAndBracketedIpv6AsLiterals() {
        assertFalse(EngineWarp.isLikelyIpAddress(""))
        assertTrue(EngineWarp.isLikelyIpAddress("2001:db8::1"))
        assertTrue(EngineWarp.isLikelyIpAddress("[2001:db8::1]"))
        assertFalse(EngineWarp.isLikelyIpAddress("192.0.2.1.example"))
        assertEquals("1.1.1.1" to 443, WarpPreflight().resolveTarget())
    }

    @Test
    fun recoveryAfterFailedReattachRestartsPollingAndPreservesConnectionTime() = runTest {
        var state = WarpUapiState(null, 0, 0, 1)
        val engine = EngineWarp(
            auto, store, bridge, { "test" },
            uapiStateReader = { _, _ -> state },
            handshakeChecker = { _, _ -> true },
            statsPollIntervalMs = 10,
            runtimeControl = WarpRuntimeControl(pluginScope = backgroundScope, rawFdCloser = { closed.add(it) }),
        )
        coEvery { bridge.attachTun(any(), 46, any(), any(), any()) } returnsMany listOf(
            WarpSdkBridge.AttachResult.Success,
            WarpSdkBridge.AttachResult.Failed("temporary"),
            WarpSdkBridge.AttachResult.Success,
        )
        assertIs<StartResult.Success>(engine.start(EngineConfig.Warp))
        assertEquals(TunAttachResult.Success, engine.attachTun(46))
        assertIs<EnginePlugin.RecoverResult.Failed>(engine.recover())
        assertEquals(EnginePlugin.RecoverResult.Failed("reattach failed: temporary"), engine.recover())
        assertTrue(closed.isEmpty())
        assertEquals(EnginePlugin.RecoverResult.Success, engine.recover())
        state = WarpUapiState(2, 20, 40, 1)
        kotlinx.coroutines.delay(20)
        val fresh = engine.stats().first()
        assertEquals(1, fresh.activeConnections)
        state = state.copy(rxBytes = 60)
        kotlinx.coroutines.delay(20)
        val updated = engine.stats().first()
        assertEquals(60L, updated.bytesIn)
        assertEquals(fresh.connectedSince, updated.connectedSince)
        assertTrue(updated.connectedSince > 0L)
        engine.stop()
        assertEquals(listOf(46), closed)
    }

    @Test
    fun proxyOnlyRecoveryCannotReuseMissingTunAndLeavesProxyHealthy() = runTest {
        val engine = engine(backgroundScope)
        assertIs<StartResult.Success>(engine.start(EngineConfig.WarpProxy(2080)))
        assertIs<EnginePlugin.RecoverResult.Failed>(engine.recover())
        val failed = assertIs<EnginePlugin.RecoverResult.Failed>(engine.recover())
        assertTrue(failed.reason.contains("reattach unavailable"))
        assertIs<ru.ozero.enginescore.ExitNodeStrategy.ViaSocks>(engine.exitNodeStrategy(0))
        coVerify(exactly = 0) { bridge.attachTun(any(), any(), any(), any(), any()) }
        engine.stop()
        assertTrue(closed.isEmpty())
    }

    @Test
    fun delayedRegistrationAndDuplicateSelectionResumeWithOriginalConfig() = runTest {
        every { store.activeSlot() } returns flowOf(null)
        val delayed = object : WarpAutoConfig {
            override suspend fun register(onProgress: ((String) -> Unit)?): Result<RegisteredWarpConfig> {
                kotlinx.coroutines.delay(10)
                return Result.success(RegisteredWarpConfig(config, "[Interface]\n# incomplete"))
            }
        }
        coEvery { store.addSlot(any(), any(), any(), any()) } coAnswers {
            kotlinx.coroutines.delay(10)
            throw WarpConfigDuplicateException("persisted", "saved")
        }
        coEvery { store.setActive("persisted") } coAnswers { kotlinx.coroutines.delay(10) }
        val engine = EngineWarp(
            delayed, store, bridge, { "test" },
            runtimeControl = WarpRuntimeControl(pluginScope = backgroundScope),
        )
        assertIs<StartResult.Success>(engine.start(EngineConfig.Warp))
        assertEquals("192.0.2.2", engine.tunSpec()?.ipv4Address)
        coVerify(exactly = 1) { store.setActive("persisted") }
        engine.stop()
    }

    @Test
    fun failingDiagnosticReaderDoesNotMaskHandshakeTimeout() = runTest {
        val engine = EngineWarp(
            auto, store, bridge, { "test" },
            handshakeChecker = { _, _ -> false },
            uapiStateReader = { _, _ -> throw IOException("unavailable") },
            warpReadyTimeoutMs = 100L,
            warpReadyPollMs = 10L,
            runtimeControl = WarpRuntimeControl(pluginScope = backgroundScope),
        )
        val timeout = assertIs<EnginePlugin.ReadyResult.Timeout>(engine.awaitReady())
        assertTrue(timeout.reason.contains("uapi unreachable"))
        assertTrue(timeout.reason.contains("100ms"))
        engine.stop()
    }

    @Test
    fun lostDiagnosticsDuringReattachLeaveDescriptorOwnedUntilStop() = runTest {
        var checking = false
        var readFailures = 0
        val engine = EngineWarp(
            auto, store, bridge, { "test" },
            handshakeChecker = { _, _ ->
                checking = true
                false
            },
            uapiStateReader = { _, _ ->
                if (checking) {
                    readFailures++
                    throw IOException("socket disappeared")
                }
                WarpUapiState(null, 0, 0, 1)
            },
            warpReadyPollMs = 100L,
            runtimeControl = WarpRuntimeControl(pluginScope = backgroundScope, rawFdCloser = { closed.add(it) }),
        )
        assertIs<StartResult.Success>(engine.start(EngineConfig.Warp))
        assertEquals(TunAttachResult.Success, engine.attachTun(47))
        assertIs<EnginePlugin.RecoverResult.Failed>(engine.recover())
        val result = assertIs<EnginePlugin.RecoverResult.Failed>(engine.recover())
        assertEquals("reattach handshake pending", result.reason)
        assertTrue(readFailures > 0)
        assertTrue(closed.isEmpty())
        engine.stop()
        assertEquals(listOf(47), closed)
    }

    @Test
    fun zeroMirrorConcurrencyLeavesProgressAndCooldownUntouched() = runTest {
        val client = mockk<HttpClient>()
        val registration = ProxyWarpAutoConfig(client, listOf("https://mirror.invalid"), concurrency = 0)
        val progress = mutableListOf<String>()
        val result = registration.register { progress.add(it) }
        val error = assertIs<IOException>(result.exceptionOrNull())
        assertEquals("WARP register: все зеркала отказали", error.message)
        assertTrue(progress.isEmpty())
        assertEquals(0L, registration.remainingCooldownMs())
        coVerify(exactly = 0) { client.postJson(any(), any(), any()) }
    }

    @Test
    fun blankPeerDoesNotAdvertiseAConnectedProvider() = runTest {
        every { store.activeSlot() } returns flowOf(
            WarpConfigSlot(name = "empty", config = config.copy(peerEndpoint = "")),
        )
        val engine = engine(backgroundScope)
        assertIs<StartResult.Success>(engine.start(EngineConfig.Warp))
        assertIs<ru.ozero.enginescore.ExitNodeStrategy.Unavailable>(engine.exitNodeStrategy(0))
        engine.stop()
    }
}
