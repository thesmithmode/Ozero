package ru.ozero.app.relay

import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.jupiter.api.Test
import ru.ozero.commonvpn.TunnelState
import ru.ozero.enginescore.EngineId
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class UrnetworkRelayBootstrapTest : UrnetworkRelayCoordinatorFixture() {
    @Test
    fun `relay запускает bootstrap но не bridge без JWT`() = relayTest {
        setByClientJwt(null)
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)

        assertEquals(0, bridge.startCalls)
        assertEquals(0, bridge.setProvidePausedCalls)
        assertEquals(0, bridge.connectBestAvailableCalls)
        assertEquals(1, bootstrapper.calls)
    }

    @Test
    fun `legacy opt out не блокирует bootstrap`() = relayTest {
        configStore.update { it.copy(provideEnabled = false) }
        setByClientJwt(null)
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)

        assertEquals(1, bootstrapper.calls)
    }

    @Test
    fun `bootstrap сохраняет JWT и запускает relay`() = relayTest {
        bootstrapper.onCallSetJwt("bootstrapped-jwt", configStore)
        setByClientJwt(null)
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)

        assertEquals(1, bootstrapper.calls)
        assertEquals(1, bridge.startCalls)
    }

    @Test
    fun `bootstrap выполняется один раз за tunnel session`() = relayTest {
        setByClientJwt(null)
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)
        tunnelStateFlow.value = TunnelState.Connected(EngineId.WARP, socksPort = 0)

        assertEquals(1, bootstrapper.calls)
    }

    @Test
    fun `bootstrap снова разрешен после disconnect`() = relayTest {
        setByClientJwt(null)
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)
        tunnelStateFlow.value = TunnelState.Idle
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)

        assertEquals(2, bootstrapper.calls)
    }

    @Test
    fun `bootstrap не дублирует запуск активного URnetwork`() = relayTest {
        setByClientJwt(null)
        tunnelStateFlow.value = TunnelState.Connected(EngineId.URNETWORK, socksPort = 0)

        assertEquals(0, bootstrapper.calls)
    }

    @Test
    fun `relay стартует когда JWT уже есть`() = relayTest {
        setByClientJwt("existing-jwt")
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)

        assertEquals(1, bridge.startCalls)
    }
}
