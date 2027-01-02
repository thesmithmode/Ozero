package ru.ozero.app.ui

import androidx.lifecycle.viewModelScope
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.settings.engines.FakeSettingsRepo
import ru.ozero.app.ui.settings.engines.FakeUrnetworkBridge
import ru.ozero.commonnet.IpInfoProvider
import ru.ozero.commonvpn.HealthMonitor
import ru.ozero.commonvpn.TunnelController
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.ExitNodeStrategy
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.test.assertEquals
import kotlin.test.assertIs

@OptIn(ExperimentalCoroutinesApi::class)
class MainIpLookupPollingTest {
    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun pollingWaitsForActiveLookupAndResumesAfterItFinishes() = runTest {
        val tunnel = TunnelController()
        val plugin = mockk<EnginePlugin>()
        val calls = mutableListOf<Int>()
        lateinit var pending: Continuation<ExitNodeStrategy>
        every { plugin.id } returns EngineId.URNETWORK
        every { plugin.stats() } returns emptyFlow()
        coEvery { plugin.exitNodeStrategy(any()) } coAnswers {
            val port = firstArg<Int>()
            calls += port
            if (port == 0) {
                ExitNodeStrategy.ProviderLabel("polled")
            } else {
                suspendCoroutine { pending = it }
            }
        }
        val model = MainViewModel(
            tunnel, HealthMonitor(), FakeSettingsRepo(), FakeUrnetworkBridge(), mockk<IpInfoProvider>(), setOf(plugin),
        )
        try {
            tunnel.onProbing(EngineId.URNETWORK)
            tunnel.onConnecting(EngineId.URNETWORK)
            tunnel.onEngineStarted(EngineId.URNETWORK, 1080)
            backgroundScope.launch { model.ipInfo.collect() }
            runCurrent()
            advanceTimeBy(8_000)
            runCurrent()
            assertEquals(listOf(1080), calls)
            assertEquals(IpInfoState.Loading, model.ipInfo.value)

            pending.resume(ExitNodeStrategy.ProviderLabel("initial"))
            runCurrent()
            assertEquals("initial", assertIs<IpInfoState.Loaded>(model.ipInfo.value).info.country)
            advanceTimeBy(4_000)
            runCurrent()
            assertEquals(listOf(1080, 0), calls)
            assertEquals("polled", assertIs<IpInfoState.Loaded>(model.ipInfo.value).info.country)
        } finally {
            model.viewModelScope.cancel()
        }
    }
}
