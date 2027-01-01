package ru.ozero.app

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.IpInfoState
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.ExitNodeStrategy
import kotlin.test.assertEquals
import kotlin.test.assertIs

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelSessionPollTest : MainViewModelFixture() {
    @Test
    fun lateLocationPollFromPreviousSessionCannotReplaceReconnectedLocation() = runTest {
        val oldPoll = CompletableDeferred<ExitNodeStrategy>()
        var calls = 0
        val plugin = object : EnginePlugin by urnetworkPlugin {
            override suspend fun exitNodeStrategy(socksPort: Int): ExitNodeStrategy = when (++calls) {
                1 -> ExitNodeStrategy.LocationOnly("Germany", "DE")
                2 -> withContext(NonCancellable) { oldPoll.await() }
                else -> ExitNodeStrategy.LocationOnly("Netherlands", "NL")
            }
        }
        val vm = newViewModel(plugins = setOf(plugin))
        try {
            backgroundScope.launch { vm.ipInfo.collect {} }
            tunnelController.onProbing(EngineId.URNETWORK)
            tunnelController.onConnecting(EngineId.URNETWORK)
            tunnelController.onEngineStarted(EngineId.URNETWORK, 0)
            advanceTimeBy(4_500)
            runCurrent()
            assertEquals(2, calls)
            assertEquals("DE", assertIs<IpInfoState.Loaded>(vm.ipInfo.value).info.countryCode)

            tunnelController.onDisconnecting()
            runCurrent()
            tunnelController.reset()
            tunnelController.onProbing(EngineId.URNETWORK)
            tunnelController.onConnecting(EngineId.URNETWORK)
            tunnelController.onEngineStarted(EngineId.URNETWORK, 0)
            advanceTimeBy(500)
            runCurrent()
            assertEquals(3, calls)
            assertEquals("NL", assertIs<IpInfoState.Loaded>(vm.ipInfo.value).info.countryCode)

            oldPoll.complete(ExitNodeStrategy.LocationOnly("Belgium", "BE"))
            runCurrent()
            assertEquals("NL", assertIs<IpInfoState.Loaded>(vm.ipInfo.value).info.countryCode)
        } finally {
            oldPoll.complete(ExitNodeStrategy.LocationOnly("Belgium", "BE"))
            vm.viewModelScope.cancel()
        }
    }
}
