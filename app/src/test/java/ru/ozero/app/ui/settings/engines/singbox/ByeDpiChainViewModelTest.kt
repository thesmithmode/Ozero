package ru.ozero.app.ui.settings.engines.singbox

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.commonvpn.TunnelController
import ru.ozero.commonvpn.TunnelState
import ru.ozero.enginescore.EngineCapabilities
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class ByeDpiChainViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val settingsFlow = MutableStateFlow(SettingsModel.DEFAULT)
    private val tunnelFlow = MutableStateFlow<TunnelState>(TunnelState.Idle)
    private val settings = mockk<SettingsRepository>()
    private val tunnel = mockk<TunnelController>()

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        every { settings.settings } returns settingsFlow
        every { tunnel.state } returns tunnelFlow
        coEvery { settings.setSingboxUseByeDpiUpstream(any()) } coAnswers {
            settingsFlow.value = settingsFlow.value.copy(singboxUseByeDpiUpstream = firstArg())
        }
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `availability requires matching engines with both chain capabilities`() = runTest(dispatcher) {
        val bye = plugin(EngineId.BYEDPI, local = true)
        val sing = plugin(EngineId.SINGBOX, upstream = true)
        val cases = listOf(
            emptySet<EnginePlugin>() to false,
            setOf(bye) to false,
            setOf(sing) to false,
            setOf(plugin(EngineId.BYEDPI), sing) to false,
            setOf(bye, plugin(EngineId.SINGBOX)) to false,
            setOf(plugin(EngineId.WARP, local = true), sing) to false,
            setOf(bye, plugin(EngineId.WARP, upstream = true)) to false,
            setOf(bye, sing) to true,
        )
        cases.forEach { (engines, available) ->
            val vm = ByeDpiChainViewModel(settings, tunnel, engines)
            val collection = backgroundScope.launch { vm.state.collect {} }
            runCurrent()
            assertEquals(ByeDpiChainState(available = available, idle = true), vm.state.value)
            collection.cancel()
        }
    }

    @Test
    fun `state follows saved setting and tunnel transitions`() = runTest(dispatcher) {
        settingsFlow.value = SettingsModel.DEFAULT.copy(singboxUseByeDpiUpstream = true)
        val vm = ByeDpiChainViewModel(settings, tunnel, compatibleEngines())
        assertEquals(initialByeDpiChainState(), vm.state.value)
        backgroundScope.launch { vm.state.collect {} }
        runCurrent()
        assertEquals(ByeDpiChainState(enabled = true, available = true, idle = true), vm.state.value)

        tunnelFlow.value = TunnelState.Connecting(EngineId.SINGBOX)
        settingsFlow.value = settingsFlow.value.copy(singboxUseByeDpiUpstream = false)
        runCurrent()
        assertEquals(ByeDpiChainState(enabled = false, available = true, idle = false), vm.state.value)
        tunnelFlow.value = TunnelState.Idle
        runCurrent()
        assertEquals(ByeDpiChainState(enabled = false, available = true, idle = true), vm.state.value)
    }

    @Test
    fun `actions persist only while idle and recheck a queued action`() = runTest(dispatcher) {
        val vm = ByeDpiChainViewModel(settings, tunnel, compatibleEngines())
        vm.setEnabled(true)
        runCurrent()
        coVerify(exactly = 1) { settings.setSingboxUseByeDpiUpstream(true) }
        assertEquals(true, settingsFlow.value.singboxUseByeDpiUpstream)

        vm.setEnabled(false)
        tunnelFlow.value = TunnelState.Connecting(EngineId.SINGBOX)
        runCurrent()
        vm.setEnabled(false)
        vm.setEnabled(true)
        runCurrent()
        coVerify(exactly = 0) { settings.setSingboxUseByeDpiUpstream(false) }
        coVerify(exactly = 1) { settings.setSingboxUseByeDpiUpstream(true) }
        assertEquals(true, settingsFlow.value.singboxUseByeDpiUpstream)

        tunnelFlow.value = TunnelState.Idle
        val unavailable = ByeDpiChainViewModel(settings, tunnel, emptySet())
        unavailable.setEnabled(true)
        unavailable.setEnabled(false)
        runCurrent()
        coVerify(exactly = 1) { settings.setSingboxUseByeDpiUpstream(true) }
        coVerify(exactly = 1) { settings.setSingboxUseByeDpiUpstream(false) }
        assertEquals(false, settingsFlow.value.singboxUseByeDpiUpstream)
    }

    private fun compatibleEngines() = setOf(
        plugin(EngineId.BYEDPI, local = true),
        plugin(EngineId.SINGBOX, upstream = true),
    )

    private fun plugin(id: EngineId, local: Boolean = false, upstream: Boolean = false): EnginePlugin {
        val engine = mockk<EnginePlugin>()
        every { engine.id } returns id
        every { engine.capabilities } returns EngineCapabilities(
            supportsTcp = true,
            supportsUdp = true,
            supportsDoH = false,
            localOnly = false,
            requiresServer = false,
            supportsUpstreamSocks = upstream,
            providesLocalSocksWithoutUpstream = local,
        )
        return engine
    }
}
