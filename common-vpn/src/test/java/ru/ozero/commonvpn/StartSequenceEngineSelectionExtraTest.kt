package ru.ozero.commonvpn

import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePreflight
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StartSequenceEngineSelectionExtraTest : StartSequenceExtraFixture() {

    @Test
    fun `no registered plugins requests stop without probing`() = runTest {
        val fixture = startFixture(
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = null,
                engineAutoPriority = emptyList(),
            ),
        )

        fixture.coordinator.run()

        assertEquals(1, fixture.settingsRepository.reads)
        assertTrue(fixture.stopRequested.get())
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(any(), any()) }
        assertIs<TunnelState.Idle>(fixture.tunnelController.state.value)
    }

    @Test
    fun `auto candidate without preflight is still accepted`() = runTest {
        val first = FakeEnginePlugin(
            id = EngineId.WARP,
            preflightResult = null,
            socksPort = 2120,
            capabilities = standaloneProxyCapabilities(),
        )
        val fixture = startFixture(
            first,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = null,
                engineAutoPriority = listOf(EngineId.WARP),
            ),
        )

        fixture.coordinator.run()

        assertEquals(1, first.startedConfigs.size)
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
        assertFalse(fixture.stopRequested.get())
    }

    @Test
    fun `auto preflight skips failed candidate and starts accepted candidate`() = runTest {
        val rejected = FakeEnginePlugin(
            id = EngineId.WARP,
            preflightResult = EnginePreflight.Result.Fail("no route"),
            capabilities = standaloneProxyCapabilities(),
        )
        val accepted = FakeEnginePlugin(
            id = EngineId.FPTN,
            preflightResult = EnginePreflight.Result.Ok,
            socksPort = 2131,
            capabilities = standaloneProxyCapabilities(),
        )
        val fixture = startFixture(
            rejected,
            accepted,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = null,
                engineAutoPriority = listOf(EngineId.WARP, EngineId.FPTN),
            ),
        )

        fixture.coordinator.run()

        assertEquals(0, rejected.startedConfigs.size)
        assertEquals(1, accepted.startedConfigs.size)
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(EngineId.WARP, any()) }
        assertFalse(fixture.stopRequested.get())
    }

    @Test
    fun `auto preflight exception skips candidate and starts next accepted candidate`() = runTest {
        val rejected = FakeEnginePlugin(
            id = EngineId.WARP,
            preflightThrows = true,
            capabilities = standaloneProxyCapabilities(),
        )
        val accepted = FakeEnginePlugin(
            id = EngineId.FPTN,
            preflightResult = EnginePreflight.Result.Ok,
            socksPort = 2132,
            capabilities = standaloneProxyCapabilities(),
        )
        val fixture = startFixture(
            rejected,
            accepted,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = null,
                engineAutoPriority = listOf(EngineId.WARP, EngineId.FPTN),
            ),
        )

        fixture.coordinator.run()

        assertEquals(0, rejected.startedConfigs.size)
        assertEquals(1, accepted.startedConfigs.size)
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
        assertFalse(fixture.stopRequested.get())
    }

    @Test
    fun `auto preflight hard timeout skips candidate and starts next accepted candidate`() = runTest {
        val rejected = FakeEnginePlugin(
            id = EngineId.WARP,
            preflightResult = EnginePreflight.Result.Ok,
            preflightDelayMs = StartSequenceCoordinator.PREFLIGHT_HARD_TIMEOUT_MS + 1,
            capabilities = standaloneProxyCapabilities(),
        )
        val accepted = FakeEnginePlugin(
            id = EngineId.FPTN,
            preflightResult = EnginePreflight.Result.Ok,
            socksPort = 2133,
            capabilities = standaloneProxyCapabilities(),
        )
        val fixture = startFixture(
            rejected,
            accepted,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = null,
                engineAutoPriority = listOf(EngineId.WARP, EngineId.FPTN),
            ),
        )

        fixture.coordinator.run()

        assertEquals(0, rejected.startedConfigs.size)
        assertEquals(1, accepted.startedConfigs.size)
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
        assertFalse(fixture.stopRequested.get())
    }

    @Test
    fun `manual proxy without matching plugin requests stop`() = runTest {
        val fixture = startFixture(
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = EngineId.SINGBOX,
            ),
        )

        fixture.coordinator.run()

        assertEquals(true, fixture.stopRequested.get())
        val state = fixture.tunnelController.state.value
        assertTrue(
            state is TunnelState.Failed ||
                state is TunnelState.Idle,
        )
        verify(exactly = 1) { fixture.engineWatchdog.handleEngineFailure(any(), any()) }
    }

    @Test
    fun `manual tun without matching plugin requests stop`() = runTest {
        val fixture = startFixture(
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.SINGBOX,
            ),
        )

        fixture.coordinator.run()

        assertEquals(true, fixture.stopRequested.get())
        val state = fixture.tunnelController.state.value
        assertTrue(
            state is TunnelState.Failed ||
                state is TunnelState.Idle,
        )
        verify(exactly = 1) { fixture.engineWatchdog.handleEngineFailure(any(), any()) }
    }

    @Test
    fun `proxy auto mode with unsupported engine requests stop without start`() = runTest {
        val first = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            capabilities = standaloneProxyCapabilities(providesLocalSocksWithoutUpstream = false),
        )
        val fixture = startFixture(
            first,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = null,
                engineAutoPriority = listOf(EngineId.BYEDPI),
            ),
        )

        fixture.coordinator.run()

        assertEquals(0, first.startedConfigs.size)
        assertEquals(true, fixture.stopRequested.get())
        verify(exactly = 1) {
            fixture.engineWatchdog.handleEngineFailure(
                EngineId.BYEDPI,
                match {
                    it.contains("no engine reachable")
                },
            )
        }
    }

    @Test
    fun `manual proxy disallowed by engine capability reports unreachable engine`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            capabilities = standaloneProxyCapabilities(providesLocalSocksWithoutUpstream = false),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = EngineId.BYEDPI,
            ),
        )

        fixture.coordinator.run()

        assertEquals(0, engine.startedConfigs.size)
        assertTrue(fixture.stopRequested.get())
        verify(exactly = 1) {
            fixture.engineWatchdog.handleEngineFailure(
                EngineId.BYEDPI,
                match { it.contains("no engine reachable") },
            )
        }
    }

    @Test
    fun `stopping state returns before settings read and without side effects`() = runTest {
        val fixture = startFixture(
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = EngineId.WARP,
            ),
            stopping = true,
        )

        fixture.coordinator.run()

        assertEquals(0, fixture.settingsRepository.reads)
        assertEquals(false, fixture.stopRequested.get())
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(any(), any()) }
        assertIs<TunnelState.Idle>(fixture.tunnelController.state.value)
    }

    @Test
    fun `empty auto priority in tun mode requests stop after settings read`() = runTest {
        val fixture = startFixture(
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = null,
                engineAutoPriority = emptyList(),
            ),
        )

        fixture.coordinator.run()

        assertEquals(1, fixture.settingsRepository.reads)
        assertEquals(true, fixture.stopRequested.get())
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(any(), any()) }
    }

    @Test
    fun `private traffic predicates cover retry and capability boundaries`() {
        val proxyEngine = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            capabilities = standaloneProxyCapabilities(),
        )
        val fixture = startFixture(
            proxyEngine,
            settings = SettingsModel(trafficMode = TrafficMode.PROXY),
        )
        val preserve = StartSequenceCoordinator::class.java.getDeclaredMethod(
            "shouldPreserveTunOnAutoRetry",
            EngineId::class.java,
            Boolean::class.javaPrimitiveType!!,
            TrafficMode::class.java,
            Boolean::class.javaPrimitiveType!!,
        ).apply { isAccessible = true }
        val allowed = StartSequenceCoordinator::class.java.getDeclaredMethod(
            "engineAllowedForTrafficMode",
            EngineId::class.java,
            TrafficMode::class.java,
        ).apply { isAccessible = true }

        assertTrue(preserve.invoke(fixture.coordinator, null, false, TrafficMode.TUN, true) as Boolean)
        assertFalse(preserve.invoke(fixture.coordinator, EngineId.BYEDPI, false, TrafficMode.TUN, true) as Boolean)
        assertFalse(preserve.invoke(fixture.coordinator, null, true, TrafficMode.TUN, true) as Boolean)
        assertFalse(preserve.invoke(fixture.coordinator, null, false, TrafficMode.PROXY, true) as Boolean)
        assertFalse(preserve.invoke(fixture.coordinator, null, false, TrafficMode.TUN, false) as Boolean)
        assertTrue(allowed.invoke(fixture.coordinator, EngineId.WARP, TrafficMode.TUN) as Boolean)
        assertTrue(allowed.invoke(fixture.coordinator, EngineId.BYEDPI, TrafficMode.PROXY) as Boolean)
        assertFalse(allowed.invoke(fixture.coordinator, EngineId.WARP, TrafficMode.PROXY) as Boolean)
    }
}
