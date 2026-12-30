package ru.ozero.commonvpn

import android.net.VpnService
import android.os.ParcelFileDescriptor
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.TunAttachResult
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class StartSequenceStartupCancellationTest : StartSequenceFixture() {

    @Test
    fun `cancellation while establishing TUN does not retry`() = runTest {
        val first = FakeEnginePlugin(EngineId.BYEDPI, capabilities = tunnelCapabilities())
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = tunnelCapabilities())
        val fixture = startFixture(
            first, second,
            settings = SettingsModel(manualEngine = null, engineAutoPriority = listOf(first.id, second.id)),
        )
        val builder = mockk<VpnService.Builder> {
            every { establish() } throws kotlinx.coroutines.CancellationException("cancelled")
        }
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), any(), any()) } returns builder

        assertFailsWith<kotlinx.coroutines.CancellationException> { fixture.coordinator.run() }
        assertEquals(0, second.startedConfigs.size)
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(any(), any()) }
    }

    @Test
    fun `cancellation while establishing custom TUN does not retry or report failure`() = runTest {
        val first = CustomTunEngine(EngineId.BYEDPI, 2102)
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = tunnelCapabilities())
        val fixture = startFixture(
            first, second,
            settings = SettingsModel(manualEngine = null, engineAutoPriority = listOf(first.id, second.id)),
        )
        val builder = mockk<VpnService.Builder>(relaxed = true) {
            every { establish() } throws kotlinx.coroutines.CancellationException("cancelled")
        }
        every { fixture.tunBuilderHelper.applyEngineTunSpec(any(), any()) } returns builder

        assertFailsWith<kotlinx.coroutines.CancellationException> { fixture.coordinator.run() }
        assertEquals(0, first.attachedFds.size)
        assertEquals(0, second.startedConfigs.size)
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(any(), any()) }
    }

    @Test
    fun `cancellation while attaching TUN does not retry`() = runTest {
        val first = CustomTunEngine(EngineId.BYEDPI, 2102, onAttach = {
            throw kotlinx.coroutines.CancellationException("cancelled")
        })
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = tunnelCapabilities())
        val fixture = startFixture(
            first, second,
            settings = SettingsModel(manualEngine = null, engineAutoPriority = listOf(first.id, second.id)),
        )
        val tun = mockk<ParcelFileDescriptor>(relaxed = true)
        val duplicate = mockk<ParcelFileDescriptor>(relaxed = true) { every { detachFd() } returns 2103 }
        every { tun.dup() } returns duplicate
        val builder = mockk<VpnService.Builder>(relaxed = true) { every { establish() } returns tun }
        every { fixture.tunBuilderHelper.applyEngineTunSpec(any(), any()) } returns builder
        fixture.establishedTunFd(tun)

        assertFailsWith<kotlinx.coroutines.CancellationException> { fixture.coordinator.run() }
        assertEquals(0, second.startedConfigs.size)
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(any(), any()) }
    }

    @Test
    fun `stopping state exits before settings or engine side effects`() = runTest {
        val engine = FakeEnginePlugin(id = EngineId.SINGBOX, capabilities = standaloneProxyCapabilities())
        val fixture = startFixture(
            engine,
            settings = SettingsModel(trafficMode = TrafficMode.PROXY, manualEngine = EngineId.SINGBOX),
            stopping = true,
        )

        fixture.coordinator.run()

        assertEquals(0, fixture.settingsRepository.reads)
        assertEquals(0, engine.startedConfigs.size)
        assertEquals(emptyList(), fixture.killswitchValues)
    }

    @Test
    fun `manual TUN stopping after establish closes TUN and stops chain`() = runTest {
        val engine = FakeEnginePlugin(id = EngineId.BYEDPI, socksPort = 2097, capabilities = tunnelCapabilities())
        val fixture = startFixture(
            engine,
            settings = SettingsModel(trafficMode = TrafficMode.TUN, manualEngine = EngineId.BYEDPI),
        )
        val tunFd = mockk<ParcelFileDescriptor>(relaxed = true) {
            every { fd } returns 2097
        }
        val builder = mockk<VpnService.Builder> {
            every { establish() } answers {
                fixture.state.stopping.set(true)
                tunFd
            }
        }
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), any(), any()) } returns builder
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), any(), any(), any()) } returns builder

        fixture.coordinator.run()

        assertEquals(1, engine.startedConfigs.size)
        assertEquals(1, engine.stopCalls)
        assertEquals(null, fixture.state.tunFdRef.get())
        verify(exactly = 1) { tunFd.close() }
        verify(exactly = 0) { fixture.tunnelGateway.start(any()) }
        verify(exactly = 0) { fixture.statsLogger.start() }
    }

    @Test
    fun `stop during successful attachment closes the original descriptor and prevents connected state`() = runTest {
        lateinit var fixture: StartFixture
        val engine = CustomTunEngine(EngineId.WARP, 0, onAttach = {
            fixture.state.stopping.set(true)
            TunAttachResult.Success
        })
        fixture = startFixture(
            engine,
            settings = SettingsModel(trafficMode = TrafficMode.TUN, manualEngine = engine.id),
        )
        val original = mockk<ParcelFileDescriptor>(relaxed = true)
        val duplicate = mockk<ParcelFileDescriptor>()
        every { original.dup() } returns duplicate
        every { duplicate.detachFd() } returns 3302
        val builder = customTunBuilder(original)
        every { fixture.tunBuilderHelper.applyEngineTunSpec(any(), any()) } returns builder

        fixture.coordinator.run()

        assertEquals(listOf(3302), engine.attachedFds)
        assertEquals(null, fixture.state.tunFdRef.get())
        verify(exactly = 1) { original.close() }
        verify(exactly = 0) { fixture.statsLogger.start() }
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(any(), any()) }
        assertFalse(fixture.tunnelController.state.value is TunnelState.Connected)
    }

    @Test
    fun `chain cancellation propagates without reporting a failed engine or opening TUN`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            capabilities = tunnelCapabilities(),
            onStart = { throw kotlinx.coroutines.CancellationException("session replaced") },
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(trafficMode = TrafficMode.TUN, manualEngine = engine.id),
        )

        val cancellation = kotlin.test.assertFailsWith<kotlinx.coroutines.CancellationException> {
            fixture.coordinator.run()
        }

        assertEquals("session replaced", cancellation.message)
        assertFalse(fixture.stopRequested.get())
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(any(), any()) }
        verify(exactly = 0) { fixture.tunnelGateway.start(any()) }
        verify(exactly = 0) { fixture.statsLogger.start() }
    }
}
