package ru.ozero.commonvpn

import android.os.ParcelFileDescriptor
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.TunAttachResult
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertFalse

class StartSequenceRetryStateExtraTest : StartSequenceExtraFixture() {

    @Test
    fun `auto tun first candidate chain failure resets probing state before next candidate`() = runTest {
        val first = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            startResult = StartResult.Failure("first down"),
            capabilities = tunnelCapabilities(),
        )
        val second = FakeEnginePlugin(
            id = EngineId.FPTN,
            socksPort = 2155,
            capabilities = tunnelCapabilities(),
        )
        val fixture = startFixture(
            first,
            second,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = null,
                engineAutoPriority = listOf(EngineId.BYEDPI, EngineId.FPTN),
            ),
        )
        fixture.establishedTunFd()
        every { fixture.tunnelGateway.start(any()) } returns 0

        fixture.coordinator.run()

        assertEquals(1, first.startedConfigs.size)
        assertEquals(1, second.startedConfigs.size)
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
        assertFalse(fixture.stopRequested.get())
    }

    @Test
    fun `auto tun first candidate chain exception resets probing state before next candidate`() = runTest {
        val first = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            startThrows = true,
            capabilities = tunnelCapabilities(),
        )
        val second = FakeEnginePlugin(
            id = EngineId.FPTN,
            socksPort = 2158,
            capabilities = tunnelCapabilities(),
        )
        val fixture = startFixture(
            first,
            second,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = null,
                engineAutoPriority = listOf(EngineId.BYEDPI, EngineId.FPTN),
            ),
        )
        fixture.establishedTunFd()
        every { fixture.tunnelGateway.start(any()) } returns 0

        fixture.coordinator.run()

        assertEquals(1, first.startedConfigs.size)
        assertEquals(1, second.startedConfigs.size)
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
        assertFalse(fixture.stopRequested.get())
    }

    @Test
    fun `auto tun first candidate establish null resets after probing failure`() = runTest {
        val first = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            socksPort = 2156,
            capabilities = tunnelCapabilities(),
        )
        val second = FakeEnginePlugin(
            id = EngineId.FPTN,
            socksPort = 2157,
            capabilities = tunnelCapabilities(),
        )
        val fixture = startFixture(
            first,
            second,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = null,
                engineAutoPriority = listOf(EngineId.BYEDPI, EngineId.FPTN),
            ),
        )
        val nullBuilder = mockTunBuilder(null)
        val fd = mockk<ParcelFileDescriptor>(relaxed = true) {
            every { fd } returns 56
        }
        val successBuilder = mockTunBuilder(fd)
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), false, emptyList()) } returnsMany
            listOf(nullBuilder, successBuilder)
        every { fixture.tunnelGateway.start(any()) } returns 0

        fixture.coordinator.run()

        assertEquals(1, first.startedConfigs.size)
        assertEquals(1, second.startedConfigs.size)
        assertEquals(fd, fixture.state.tunFdRef.get())
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
    }

    @Test
    fun `custom tun first candidate attach failure resets before next custom candidate`() = runTest {
        val first = FakeTunEnginePlugin(
            id = EngineId.WARP,
            attachResult = TunAttachResult.Failure("attach refused"),
        )
        val second = FakeTunEnginePlugin(
            id = EngineId.FPTN,
            attachResult = TunAttachResult.Success,
        )
        val fixture = startFixture(
            first,
            second,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = null,
                engineAutoPriority = listOf(EngineId.WARP, EngineId.FPTN),
            ),
        )
        val firstFd = mockTunFd(rawFd = 57, dupFd = 570)
        val secondFd = mockTunFd(rawFd = 58, dupFd = 580)
        val firstBuilder = mockTunBuilder(firstFd)
        val secondBuilder = mockTunBuilder(secondFd)
        every { fixture.tunBuilderHelper.applyEngineTunSpec(any(), any()) } returnsMany
            listOf(firstBuilder, secondBuilder)

        fixture.coordinator.run()

        assertEquals(1, first.startedConfigs.size)
        assertEquals(1, first.attachCalls)
        assertEquals(1, second.startedConfigs.size)
        assertEquals(1, second.attachCalls)
        assertEquals(secondFd, fixture.state.tunFdRef.get())
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
    }

    @Test
    fun `auto tun first candidate await ready timeout resets before next candidate`() = runTest {
        val first = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            socksPort = 2158,
            capabilities = tunnelCapabilities(),
            readyResult = EnginePlugin.ReadyResult.Timeout("slow tun"),
        )
        val second = FakeEnginePlugin(
            id = EngineId.FPTN,
            socksPort = 2159,
            capabilities = tunnelCapabilities(),
        )
        val fixture = startFixture(
            first,
            second,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = null,
                engineAutoPriority = listOf(EngineId.BYEDPI, EngineId.FPTN),
            ),
        )
        val firstFd = mockk<ParcelFileDescriptor>(relaxed = true) {
            every { fd } returns 61
        }
        val secondFd = mockk<ParcelFileDescriptor>(relaxed = true) {
            every { fd } returns 62
        }
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), false, emptyList()) } returnsMany
            listOf(mockTunBuilder(firstFd), mockTunBuilder(secondFd))
        every { fixture.tunnelGateway.start(any()) } returns 0

        fixture.coordinator.run()

        assertEquals(1, first.startedConfigs.size)
        assertEquals(1, first.stopCalls)
        assertEquals(1, second.startedConfigs.size)
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(EngineId.BYEDPI, any()) }
    }

    @Test
    fun `auto tun first candidate native exception resets state before second candidate`() = runTest {
        val first = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            socksPort = 2165,
            capabilities = tunnelCapabilities(),
        )
        val second = FakeEnginePlugin(
            id = EngineId.FPTN,
            socksPort = 2166,
            capabilities = tunnelCapabilities(),
        )
        val fixture = startFixture(
            first,
            second,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = null,
                engineAutoPriority = listOf(EngineId.BYEDPI, EngineId.FPTN),
            ),
        )
        val firstFd = mockk<ParcelFileDescriptor>(relaxed = true) {
            every { fd } returns 66
        }
        val secondFd = mockk<ParcelFileDescriptor>(relaxed = true) {
            every { fd } returns 67
        }
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), false, emptyList()) } returnsMany
            listOf(mockTunBuilder(firstFd), mockTunBuilder(secondFd))
        var startCalls = 0
        every { fixture.tunnelGateway.start(any()) } answers {
            startCalls++
            if (startCalls == 1) {
                throw IllegalStateException("native down")
            }
            0
        }

        fixture.coordinator.run()

        assertEquals(1, first.startedConfigs.size)
        assertEquals(1, second.startedConfigs.size)
        val state = fixture.tunnelController.state.value
        assertIs<TunnelState.Connected>(state)
        assertEquals(EngineId.FPTN, state.engineId)
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(EngineId.BYEDPI, any()) }
    }

    @Test
    fun `auto custom tun attach failure resets before non custom candidate starts`() = runTest {
        val first = FakeTunEnginePlugin(
            id = EngineId.WARP,
            attachResult = TunAttachResult.Failure("bad fd"),
        )
        val second = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            socksPort = 2172,
            capabilities = tunnelCapabilities(),
        )
        val fixture = startFixture(
            first,
            second,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = null,
                engineAutoPriority = listOf(EngineId.WARP, EngineId.BYEDPI),
            ),
        )
        val customFd = mockTunFd(rawFd = 72, dupFd = 172)
        val regularFd = mockk<ParcelFileDescriptor>(relaxed = true) {
            every { fd } returns 73
        }
        every { fixture.tunBuilderHelper.applyEngineTunSpec(any(), false) } returns mockTunBuilder(customFd)
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), false, emptyList()) } returns mockTunBuilder(regularFd)
        every { fixture.tunnelGateway.start(any()) } returns 0

        fixture.coordinator.run()

        assertEquals(1, first.attachCalls)
        assertEquals(1, second.startedConfigs.size)
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(EngineId.WARP, any()) }
    }
}
