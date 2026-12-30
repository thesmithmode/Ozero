package ru.ozero.commonvpn

import android.net.VpnService
import android.os.ParcelFileDescriptor
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals

class StartSequenceRetryBoundaryTest : StartSequenceFixture() {

    @Test
    fun `auto does not repeat a duplicated engine after a startup failure`() = runTest {
        val first = FakeEnginePlugin(
            EngineId.BYEDPI,
            capabilities = tunnelCapabilities(),
            startResult = StartResult.Failure("failed"),
        )
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = tunnelCapabilities())
        val fixture = startFixture(
            first,
            second,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = null,
                engineAutoPriority = listOf(first.id, first.id, second.id),
            ),
        )
        fixture.establishedTunFd()
        every { fixture.tunnelGateway.start(any()) } returns 0

        fixture.coordinator.run()

        assertEquals(1, first.startedConfigs.size)
        assertEquals(1, second.startedConfigs.size)
    }

    @Test
    fun `auto stops retrying when the user changes to manual during a failed start`() = runTest {
        val initial = SettingsModel(
            trafficMode = TrafficMode.TUN,
            manualEngine = null,
            engineAutoPriority = listOf(EngineId.BYEDPI, EngineId.WARP),
        )
        val settings = MutableStateFlow(initial)
        val first = FakeEnginePlugin(
            EngineId.BYEDPI,
            capabilities = tunnelCapabilities(),
            startResult = StartResult.Failure("failed"),
            onStart = { settings.value = initial.copy(manualEngine = EngineId.WARP) },
        )
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = tunnelCapabilities())
        val fixture = startFixture(first, second, settings = initial, settingsFlow = settings)

        fixture.coordinator.run()

        assertEquals(1, first.startedConfigs.size)
        assertEquals(0, second.startedConfigs.size)
    }

    @Test
    fun `revocation during failed start prevents the next candidate`() = runTest {
        lateinit var fixture: StartFixture
        val first = FakeEnginePlugin(
            EngineId.BYEDPI,
            capabilities = tunnelCapabilities(),
            startResult = StartResult.Failure("failed"),
            onStart = { fixture.state.stopping.set(true) },
        )
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = tunnelCapabilities())
        fixture = startFixture(
            first,
            second,
            settings = SettingsModel(manualEngine = null, engineAutoPriority = listOf(first.id, second.id)),
        )
        fixture.coordinator.run()
        assertEquals(0, second.startedConfigs.size)
    }

    @Test
    fun `failed TUN establishment is terminal even when kill switch blocks traffic`() = runTest {
        val first = FakeEnginePlugin(EngineId.BYEDPI, capabilities = tunnelCapabilities())
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = tunnelCapabilities())
        val fixture = startFixture(
            first,
            second,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                killswitchEnabled = true,
                manualEngine = null,
                engineAutoPriority = listOf(first.id, second.id),
            ),
        )
        val lockdown = mockk<ParcelFileDescriptor>(relaxed = true)
        val lockdownBuilder = mockk<VpnService.Builder> { every { establish() } returns lockdown }
        val failedBuilder = mockk<VpnService.Builder> { every { establish() } returns null }
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), any(), any(), any()) } returnsMany
            listOf(lockdownBuilder, failedBuilder)
        every { fixture.engineWatchdog.handleEngineFailure(any(), any()) } returns true
        fixture.coordinator.run()
        assertEquals(0, second.startedConfigs.size)
        assertEquals(lockdown, fixture.state.lockdownStartupFdRef.get())
        verify(exactly = 0) { lockdown.close() }
    }

    @Test
    fun `failed TUN establishment does not retry after permission is revoked`() = runTest {
        val first = FakeEnginePlugin(EngineId.BYEDPI, capabilities = tunnelCapabilities())
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = tunnelCapabilities())
        val fixture = startFixture(
            first,
            second,
            settings = SettingsModel(manualEngine = null, engineAutoPriority = listOf(first.id, second.id)),
            vpnPermissionGranted = { false },
        )
        val failedBuilder = mockk<VpnService.Builder> { every { establish() } returns null }
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), any(), any()) } returns failedBuilder

        fixture.coordinator.run()

        assertEquals(1, first.startedConfigs.size)
        assertEquals(0, second.startedConfigs.size)
    }
}
