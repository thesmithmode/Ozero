package ru.ozero.commonvpn

import android.net.VpnService
import android.os.ParcelFileDescriptor
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.TunAttachResult
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StartSequenceLockdownExtraTest : StartSequenceExtraFixture() {

    @Test
    fun `tun killswitch startup establishes lockdown fd before engine selection`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            socksPort = 2134,
            capabilities = tunnelCapabilities(),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.BYEDPI,
                killswitchEnabled = true,
                ipv6Enabled = true,
                customDnsServers = listOf("1.1.1.1"),
            ),
        )
        val lockdownFd = mockk<ParcelFileDescriptor>(relaxed = true)
        val tunFd = mockk<ParcelFileDescriptor>(relaxed = true) {
            every { fd } returns 52
        }
        val lockdownBuilder = mockk<VpnService.Builder> {
            every { establish() } returns lockdownFd
        }
        val regularBuilder = mockk<VpnService.Builder> {
            every { establish() } returns tunFd
        }
        every {
            fixture.tunBuilderHelper.buildTunBuilder(any(), true, listOf("1.1.1.1"), false)
        } returnsMany listOf(lockdownBuilder, regularBuilder)
        every { fixture.tunnelGateway.start(any()) } returns 0

        fixture.coordinator.run()

        assertEquals(listOf(true), fixture.killswitchValues)
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
    }

    @Test
    fun `tun killswitch startup aborts when lockdown establish throws`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            socksPort = 2135,
            capabilities = tunnelCapabilities(),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.BYEDPI,
                killswitchEnabled = true,
            ),
        )
        val regularFd = fixture.establishedTunFd()
        val lockdownBuilder = mockk<VpnService.Builder> {
            every { establish() } throws IllegalStateException("lockdown busy")
        }
        val regularBuilder = mockk<VpnService.Builder> {
            every { establish() } returns regularFd
        }
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), false, emptyList(), false) } returns lockdownBuilder
        every { fixture.tunnelGateway.start(any()) } returns 0

        fixture.coordinator.run()

        assertEquals(0, engine.startedConfigs.size)
        assertTrue(fixture.stopRequested.get())
        assertEquals(null, fixture.state.tunFdRef.get())
        verify(exactly = 0) { regularBuilder.establish() }
    }

    @Test
    fun `tun killswitch startup aborts when lockdown returns null`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            socksPort = 2136,
            capabilities = tunnelCapabilities(),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.BYEDPI,
                killswitchEnabled = true,
                ipv6Enabled = false,
            ),
        )
        val finalFd = mockk<ParcelFileDescriptor>(relaxed = true) {
            every { fd } returns 53
        }
        val lockdownBuilder = mockk<VpnService.Builder> {
            every { establish() } returns null
        }
        val finalBuilder = mockk<VpnService.Builder> {
            every { establish() } returns finalFd
        }
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), false, emptyList(), false) } returns lockdownBuilder
        every { fixture.tunnelGateway.start(any()) } returns 0

        fixture.coordinator.run()

        assertEquals(listOf(true), fixture.killswitchValues)
        assertEquals(null, fixture.state.lockdownStartupFdRef.get())
        assertEquals(null, fixture.state.tunFdRef.get())
        assertEquals(0, engine.startedConfigs.size)
        assertTrue(fixture.stopRequested.get())
        verify(exactly = 0) { finalBuilder.establish() }
    }

    @Test
    fun `startup retains an existing lockdown without establishing another`() = runTest {
        val fixture = startFixture(
            settings = SettingsModel(trafficMode = TrafficMode.TUN, killswitchEnabled = true),
        )
        val held = mockk<ParcelFileDescriptor>(relaxed = true)
        fixture.state.lockdownStartupFdRef.set(held)

        fixture.coordinator.run()

        assertEquals(held, fixture.state.lockdownStartupFdRef.get())
        verify(exactly = 0) { fixture.tunBuilderHelper.buildTunBuilder(any(), any(), any(), false) }
        verify(exactly = 0) { held.close() }
    }

    @Test
    fun `startup closes newly established lockdown if stopping raced establish`() = runTest {
        val fixture = startFixture(
            settings = SettingsModel(trafficMode = TrafficMode.TUN, killswitchEnabled = true),
        )
        val fd = mockk<ParcelFileDescriptor>(relaxed = true)
        val builder = mockk<VpnService.Builder> {
            every { establish() } answers {
                fixture.state.stopping.set(true)
                fd
            }
        }
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), any(), any(), false) } returns builder

        fixture.coordinator.run()

        assertEquals(null, fixture.state.lockdownStartupFdRef.get())
        verify(exactly = 1) { fd.close() }
        assertFalse(fixture.stopRequested.get())
    }

    @Test
    fun `concurrent lockdown owner retains its fd and closes the losing fd`() = runTest {
        val fixture = startFixture(settings = SettingsModel(trafficMode = TrafficMode.TUN, killswitchEnabled = true))
        val owner = mockk<ParcelFileDescriptor>(relaxed = true)
        val losing = mockk<ParcelFileDescriptor>(relaxed = true)
        val builder = mockk<VpnService.Builder> {
            every { establish() } answers {
                fixture.state.lockdownStartupFdRef.set(owner)
                losing
            }
        }
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), any(), any(), false) } returns builder

        fixture.coordinator.run()

        assertEquals(owner, fixture.state.lockdownStartupFdRef.get())
        verify(exactly = 1) { losing.close() }
        verify(exactly = 0) { owner.close() }
        assertTrue(fixture.stopRequested.get())
    }

    @Test
    fun `startup propagates cancellation during lockdown establishment`() = runTest {
        val fixture = startFixture(
            settings = SettingsModel(trafficMode = TrafficMode.TUN, killswitchEnabled = true),
        )
        val builder = mockk<VpnService.Builder> {
            every { establish() } throws CancellationException("cancel startup")
        }
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), any(), any(), false) } returns builder

        assertFailsWith<CancellationException> { fixture.coordinator.run() }

        assertEquals(null, fixture.state.lockdownStartupFdRef.get())
        assertFalse(fixture.stopRequested.get())
    }

    @Test
    fun `custom tun success closes startup lockdown fd before attach`() = runTest {
        val engine = FakeTunEnginePlugin(
            id = EngineId.WARP,
            attachResult = TunAttachResult.Success,
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.WARP,
            ),
        )
        val lockdownFd = mockk<ParcelFileDescriptor>(relaxed = true)
        val tun = mockTunFd(rawFd = 49, dupFd = 50)
        fixture.state.lockdownStartupFdRef.set(lockdownFd)
        every { fixture.tunBuilderHelper.applyEngineTunSpec(any(), any()) } returns mockTunBuilder(fd = tun)

        fixture.coordinator.run()

        verify(exactly = 1) { lockdownFd.close() }
        assertEquals(listOf(50), engine.attachedFds)
        assertEquals(null, fixture.state.lockdownStartupFdRef.get())
    }

    @Test
    fun `killswitch lockdown builder exception requests stop`() = runTest {
        val fixture = startFixture(
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = null,
                engineAutoPriority = emptyList(),
                killswitchEnabled = true,
            ),
        )
        val lockdownBuilder = mockk<VpnService.Builder> {
            every { establish() } throws IllegalStateException("lockdown throw")
        }
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), false, emptyList(), false) } returns lockdownBuilder

        fixture.coordinator.run()

        assertEquals(listOf(true), fixture.killswitchValues)
        assertTrue(fixture.stopRequested.get())
        assertEquals(null, fixture.state.lockdownStartupFdRef.get())
    }

    @Test
    fun `auto TUN killswitch keeps failed candidate tunnel until replacement is established`() = runTest {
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
                killswitchEnabled = true,
                ipv6Enabled = false,
            ),
        )
        val startupLockdownFd = mockk<ParcelFileDescriptor>(relaxed = true)
        val firstFd = mockTunFd(rawFd = 157, dupFd = 1570)
        val secondFd = mockTunFd(rawFd = 158, dupFd = 1580)
        every {
            fixture.tunBuilderHelper.buildTunBuilder(any(), false, emptyList(), false)
        } returns mockTunBuilder(startupLockdownFd)
        val secondBuilder = mockk<VpnService.Builder>(relaxed = true) {
            every { establish() } answers {
                verify(exactly = 0) { firstFd.close() }
                secondFd
            }
        }
        every { fixture.tunBuilderHelper.applyEngineTunSpec(any(), false) } returnsMany listOf(
            mockTunBuilder(firstFd),
            secondBuilder,
        )

        fixture.coordinator.run()

        assertEquals(listOf(true), fixture.killswitchValues)
        assertEquals(listOf(1570), first.attachedFds)
        assertEquals(listOf(1580), second.attachedFds)
        verify(exactly = 1) { firstFd.close() }
        assertEquals(secondFd, fixture.state.tunFdRef.get())
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
    }

    @Test
    fun `killswitch startup uses empty custom dns when settings dns is null equivalent`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            socksPort = 2163,
            capabilities = tunnelCapabilities(),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.BYEDPI,
                killswitchEnabled = true,
                customDnsServers = emptyList(),
            ),
        )
        val lockdownFd = mockk<ParcelFileDescriptor>(relaxed = true)
        val finalFd = mockk<ParcelFileDescriptor>(relaxed = true) {
            every { fd } returns 65
        }
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), false, emptyList(), false) } returns
            mockTunBuilder(lockdownFd)
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), false, emptyList()) } returns
            mockTunBuilder(finalFd)
        every { fixture.tunnelGateway.start(any()) } returns 0

        fixture.coordinator.run()

        assertEquals(listOf(true), fixture.killswitchValues)
        assertEquals(finalFd, fixture.state.tunFdRef.get())
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
    }
}
