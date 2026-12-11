package ru.ozero.app.vpn

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.commonvpn.OzeroVpnService
import ru.ozero.commonvpn.TunnelController
import ru.ozero.commonvpn.TunnelState
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EngineRuntimeConfigProvider
import ru.ozero.enginescore.settings.AppMode
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.enginescore.settings.HostsMode
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.enginescore.settings.SplitTunnelMode
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RuntimeConfigRestartMatrixTest {

    @ParameterizedTest(name = "runtime restart scenario {0}")
    @MethodSource("runtimeConfigCases")
    fun `runtime config changes restart only an active matching VPN`(case: RuntimeConfigCase) = runTest {
        val actions = mutableListOf<String?>()
        val serviceComponents = mutableListOf<String?>()
        val changes = MutableStateFlow<Any?>("baseline")
        val controller = TunnelController()
        if (case.vpnActive) controller.setState(TunnelState.Connected(EngineId.WARP, 51820))
        val coordinator = RuntimeConfigRestartCoordinator(
            context = recordingContext(actions, serviceComponents) {
                controller.setState(TunnelState.Disconnecting)
                launch { controller.setState(TunnelState.Connected(EngineId.WARP, 51820)) }
            },
            observer = EngineRuntimeConfigRestartObserver(setOf(runtimeProvider(EngineId.WARP, changes))),
            tunnelController = controller,
            settingsRepository = fakeSettingsRepository(),
        )

        coordinator.start(backgroundScope)
        runCurrent()
        if (case.configChanged) changes.value = "changed"
        runCurrent()
        if (case.activateAfterChange) {
            controller.setState(TunnelState.Connected(EngineId.WARP, 51820))
            runCurrent()
        }

        val shouldRestart = case.configChanged && case.vpnActive
        val expectedActions: List<String?> = if (shouldRestart) {
            listOf(OzeroVpnService.ACTION_RESTART_RUNTIME_CONFIG)
        } else {
            emptyList<String?>()
        }
        assertEquals(expectedActions, actions)
        val expectedComponents = if (shouldRestart) {
            listOf(OzeroVpnService::class.java.name)
        } else {
            emptyList()
        }
        assertEquals(expectedComponents, serviceComponents)
        assertTrue(coordinator.restartQueue().isEmpty())
        assertFalse(coordinator.restartInProgress())
    }

    @Test
    fun `cancellation clears queued restarts and switching state`() = runTest {
        val actions = mutableListOf<String?>()
        val controller = TunnelController()
        controller.setState(TunnelState.Connected(EngineId.WARP, 51820))
        val coordinator = RuntimeConfigRestartCoordinator(
            context = recordingContext(actions) { controller.setState(TunnelState.Disconnecting) },
            observer = EngineRuntimeConfigRestartObserver(emptySet()),
            tunnelController = controller,
            settingsRepository = fakeSettingsRepository(),
        )
        val first = launch { coordinator.restartVpnIfRunning("first-request") }
        runCurrent()
        assertTrue(coordinator.restartInProgress())
        assertTrue(coordinator.restartVpnIfRunning("queued-request"))

        first.cancel()
        first.join()

        assertEquals(listOf<String?>(OzeroVpnService.ACTION_RESTART_RUNTIME_CONFIG), actions)
        assertTrue(coordinator.restartQueue().isEmpty())
        assertFalse(coordinator.restartInProgress())
        assertNull(controller.switching.value)
    }

    private fun recordingContext(
        actions: MutableList<String?>,
        serviceComponents: MutableList<String?>? = null,
        onStartService: () -> Unit = {},
    ): Context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun startService(intent: Intent): android.content.ComponentName? {
            actions += intent.action
            serviceComponents?.add(intent.component?.className)
            onStartService()
            return null
        }
    }

    private fun RuntimeConfigRestartCoordinator.restartQueue(): ArrayDeque<*> {
        val field = javaClass.getDeclaredField("restartQueue")
        field.isAccessible = true
        return field.get(this) as ArrayDeque<*>
    }

    private fun RuntimeConfigRestartCoordinator.restartInProgress(): Boolean {
        val field = javaClass.getDeclaredField("restartInProgress")
        field.isAccessible = true
        return field.getBoolean(this)
    }

    private fun TunnelController.setState(state: TunnelState) {
        val field = javaClass.getDeclaredField("_state")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val flow = field.get(this) as MutableStateFlow<TunnelState>
        flow.value = state
    }

    private fun runtimeProvider(
        engineId: EngineId,
        changes: MutableStateFlow<Any?>,
    ): EngineRuntimeConfigProvider = object : EngineRuntimeConfigProvider {
        override val engineId: EngineId = engineId
        override val changes = changes
        override val restartReason: String = "runtime changed"
    }

    private fun fakeSettingsRepository(): SettingsRepository = object : SettingsRepository {
        override val settings: Flow<SettingsModel> = MutableStateFlow(SettingsModel())
        override suspend fun setSplitMode(mode: SplitTunnelMode) = Unit
        override suspend fun setIpv6Enabled(enabled: Boolean) = Unit
        override suspend fun setAutoStart(enabled: Boolean) = Unit
        override suspend fun setTrafficMode(mode: TrafficMode) = Unit
        override suspend fun setManualEngine(engine: EngineId?) = Unit
        override suspend fun setEngineAutoPriority(priority: List<EngineId>) = Unit
        override suspend fun setUrnetworkEnabled(enabled: Boolean) = Unit
        override suspend fun setUrnetworkJwt(jwt: String?) = Unit
        override suspend fun setUrnetworkCountryCode(code: String?) = Unit
        override suspend fun setByedpiWinningArgs(args: String?) = Unit
        override suspend fun setByedpiDefaultAccepted(accepted: Boolean) = Unit
        override suspend fun setByedpiUseUiMode(enabled: Boolean) = Unit
        override suspend fun setByedpiUiSettings(settings: ByeDpiUiSettings) = Unit
        override suspend fun setCustomDnsServers(servers: List<String>) = Unit
        override suspend fun setHostsMode(mode: HostsMode) = Unit
        override suspend fun setHosts(hosts: List<String>) = Unit
        override suspend fun setUiLocaleTag(tag: String?) = Unit
        override suspend fun setAppMode(mode: AppMode) = Unit
        override suspend fun setKillswitchEnabled(enabled: Boolean) = Unit
        override suspend fun setAlwaysOnBannerDismissed(dismissed: Boolean) = Unit
    }

    data class RuntimeConfigCase(
        val configChanged: Boolean,
        val vpnActive: Boolean,
        val activateAfterChange: Boolean,
    )

    companion object {
        @JvmStatic
        fun runtimeConfigCases() = listOf(
            RuntimeConfigCase(configChanged = false, vpnActive = false, activateAfterChange = false),
            RuntimeConfigCase(configChanged = false, vpnActive = true, activateAfterChange = false),
            RuntimeConfigCase(configChanged = true, vpnActive = false, activateAfterChange = false),
            RuntimeConfigCase(configChanged = true, vpnActive = false, activateAfterChange = true),
            RuntimeConfigCase(configChanged = true, vpnActive = true, activateAfterChange = false),
        )
    }
}
