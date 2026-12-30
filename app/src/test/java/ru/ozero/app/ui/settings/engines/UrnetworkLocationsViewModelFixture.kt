package ru.ozero.app.ui.settings.engines

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.TestScope
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import kotlin.test.assertIs

@OptIn(ExperimentalCoroutinesApi::class)
internal abstract class UrnetworkLocationsViewModelFixture {
    private val dispatcher = StandardTestDispatcher()

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    protected fun vm(
        bridge: FakeUrnetworkBridge = FakeUrnetworkBridge(),
        store: ru.ozero.engineurnetwork.UrnetworkConfigStore = fakeUrnetworkConfigStore(),
        tunnel: ru.ozero.commonvpn.TunnelController = idleTunnel(),
    ) = UrnetworkLocationsViewModel(bridge, FakeSettingsRepo(), store, tunnel)

    protected suspend fun TestScope.awaitReadyState(v: UrnetworkLocationsViewModel): UrnetworkSettingsUiState.Ready {
        repeat(10) {
            val state = v.uiState.value
            if (state is UrnetworkSettingsUiState.Ready) return state
            runCurrent()
            advanceUntilIdle()
            dispatcher.scheduler.advanceUntilIdle()
        }
        return assertIs<UrnetworkSettingsUiState.Ready>(v.uiState.value)
    }
}
