package ru.ozero.commonvpn

import android.os.ParcelFileDescriptor
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StartChainRuntimeRoutingTest : StartSequenceFixture() {
    @Test
    fun `routing selects requested plugin by id and falls back only for non acceptors or absent ids`() = runTest {
        val first = CustomTunEngine(EngineId.WARP, 1000)
        val second = CustomTunEngine(EngineId.SINGBOX, 1001)
        val proxy = FakeEnginePlugin(EngineId.BYEDPI, 1002, capabilities = tunnelCapabilities())
        val fixture = startFixture(first, second, proxy, settings = SettingsModel(trafficMode = TrafficMode.TUN))
        val deps = mockk<StartSequenceCollaborators>()
        every { deps.enginePlugins } returns setOf(first, second, proxy)
        every { deps.tunnelGateway } returns fixture.tunnelGateway
        every { fixture.tunnelGateway.start(any()) } returns 0
        val state = mockk<StartSequenceState>()
        every { state.stopping } returns AtomicBoolean(false)
        val runtime = StartChainRuntime(deps, state, mockk(relaxed = true), {})
        val fd = mockk<ParcelFileDescriptor>()
        val duplicate = mockk<ParcelFileDescriptor>()
        every { fd.fd } returns 42
        every { fd.dup() } returns duplicate
        every { duplicate.detachFd() } returnsMany listOf(41, 42)

        assertTrue(runtime.routeTrafficForEngine(EngineId.WARP, fd, 9000))
        assertTrue(runtime.routeTrafficForEngine(EngineId.WARP, fd, 9000, routingEngineId = EngineId.SINGBOX))
        assertEquals(listOf(41), first.attachedFds)
        assertEquals(listOf(42), second.attachedFds)
        verify(exactly = 0) { fixture.tunnelGateway.start(any()) }

        assertTrue(runtime.routeTrafficForEngine(EngineId.WARP, fd, 9000, routingEngineId = EngineId.BYEDPI))
        assertTrue(runtime.routeTrafficForEngine(EngineId.WARP, fd, 9000, routingEngineId = EngineId.FPTN))
        assertEquals(listOf(41), first.attachedFds)
        assertEquals(listOf(42), second.attachedFds)
        verify(exactly = 2) { fixture.tunnelGateway.start(match { it.tunPfd === fd && it.socksPort == 9000 }) }
    }
}
