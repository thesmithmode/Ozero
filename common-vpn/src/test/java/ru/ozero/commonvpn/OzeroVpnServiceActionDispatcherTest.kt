package ru.ozero.commonvpn

import android.net.VpnService
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OzeroVpnServiceActionDispatcherTest {

    @Test
    fun `foreground failure stops self and returns not sticky`() {
        val calls = Calls(foreground = false)

        val result = calls.dispatcher().dispatch(OzeroVpnService.ACTION_START, 7)

        assertEquals(OzeroVpnServiceStartResult.NOT_STICKY, result)
        assertEquals(listOf(7), calls.latestStartIds)
        assertEquals(listOf(7), calls.stopSelfIds)
        assertEquals(1, calls.foregroundCalls)
        assertEquals(0, calls.startCalls)
    }

    @Test
    fun `missing injection stops self after foreground`() {
        val calls = Calls(injected = false)

        val result = calls.dispatcher().dispatch(OzeroVpnService.ACTION_START, 8)

        assertEquals(OzeroVpnServiceStartResult.NOT_STICKY, result)
        assertEquals(listOf(8), calls.latestStartIds)
        assertEquals(listOf(8), calls.stopSelfIds)
        assertEquals(1, calls.foregroundCalls)
        assertEquals(0, calls.startCalls)
    }

    @Test
    fun `start is sticky but null restart intent is terminal`() {
        val explicit = Calls()
        val explicitResult = explicit.dispatcher().dispatch(OzeroVpnService.ACTION_START, 1)

        assertEquals(OzeroVpnServiceStartResult.STICKY, explicitResult)
        assertEquals(listOf(1), explicit.latestStartIds)
        assertEquals(1, explicit.foregroundCalls)
        assertEquals(1, explicit.clearStoppingCalls)
        assertEquals(1, explicit.startCalls)
        assertEquals(listOf(true), explicit.explicitStarts)

        val nullAction = Calls()
        val nullResult = nullAction.dispatcher().dispatch(null, 2)

        assertEquals(OzeroVpnServiceStartResult.STICKY, nullResult)
        assertEquals(listOf(2), nullAction.latestStartIds)
        assertEquals(listOf(2), nullAction.stopSelfIds)
        assertEquals(0, nullAction.foregroundCalls)
        assertEquals(0, nullAction.clearStoppingCalls)
        assertEquals(0, nullAction.startCalls)
    }

    @Test
    fun `platform always-on starts an idle service once without clearing an explicit stop`() {
        var pending = false
        var stopping = false
        val calls = Calls(
            idle = true,
            startPending = { pending },
            stopPending = { stopping },
            startAction = { pending = true },
        )
        val dispatcher = calls.dispatcher()
        dispatcher.dispatch(VpnService.SERVICE_INTERFACE, 1)
        dispatcher.dispatch(VpnService.SERVICE_INTERFACE, 2)
        assertEquals(1, calls.startCalls)
        assertEquals(listOf(false), calls.explicitStarts)
        assertEquals(0, calls.clearStoppingCalls)

        dispatcher.dispatch(OzeroVpnService.ACTION_STOP, 3)
        stopping = true
        val foregroundBeforeStop = calls.foregroundCalls
        dispatcher.dispatch(VpnService.SERVICE_INTERFACE, 4)
        dispatcher.dispatch(null, 5)
        assertEquals(1, calls.startCalls)
        assertEquals(2, calls.stopCalls)
        assertEquals(listOf(5), calls.stopSelfIds)
        assertEquals(foregroundBeforeStop, calls.foregroundCalls)
        assertEquals(listOf(1, 2, 3, 4, 5), calls.latestStartIds)
    }

    @Test
    fun `platform always-on leaves established sessions alone and refuses missing injection`() {
        val active = Calls(idle = false)
        active.dispatcher().dispatch(VpnService.SERVICE_INTERFACE, 1)
        assertEquals(0, active.startCalls + active.stopCalls + active.restartCalls)
        assertTrue(active.stopSelfIds.isEmpty())
        val missing = Calls(injected = false, idle = true)
        val result = missing.dispatcher().dispatch(VpnService.SERVICE_INTERFACE, 2)
        assertEquals(OzeroVpnServiceStartResult.NOT_STICKY, result)
        assertEquals(listOf(2), missing.stopSelfIds)
        assertEquals(0, missing.startCalls)
    }

    @Test
    fun `failed foreground promotion leaves proxy mode selected for a platform request`() {
        val saved = SettingsModel(trafficMode = TrafficMode.PROXY)
        val calls = Calls(foreground = false)
        calls.platform.select(saved)

        val result = calls.dispatcher().dispatch(VpnService.SERVICE_INTERFACE, 19)

        assertEquals(OzeroVpnServiceStartResult.NOT_STICKY, result)
        assertEquals(listOf(19), calls.stopSelfIds)
        assertEquals(0, calls.restartCalls)
        assertEquals(TrafficMode.PROXY, calls.platform.select(saved).trafficMode)
    }

    @Test
    fun `platform replaces one active or pending proxy session and manual mode survives STOP`() {
        val saved = SettingsModel(trafficMode = TrafficMode.PROXY)
        for (pending in listOf(false, true)) {
            val calls = Calls(idle = pending, startPending = { pending })
            val dispatcher = calls.dispatcher()
            assertEquals(TrafficMode.PROXY, calls.platform.select(saved).trafficMode)
            dispatcher.dispatch(VpnService.SERVICE_INTERFACE, 1)
            dispatcher.dispatch(VpnService.SERVICE_INTERFACE, 2)
            assertEquals(1, calls.restartCalls)
            assertEquals(0, calls.startCalls)
            assertEquals(TrafficMode.TUN, calls.platform.select(saved).trafficMode)
            dispatcher.dispatch(OzeroVpnService.ACTION_STOP, 3)
            assertEquals(TrafficMode.PROXY, calls.platform.select(saved).trafficMode)
        }
    }

    @Test
    fun `start clears stopping before start`() {
        val order = mutableListOf<String>()
        val calls = Calls(clearStopping = { order += "clear" }, startAction = { order += "start" })

        val result = calls.dispatcher().dispatch(OzeroVpnService.ACTION_START, 12)

        assertEquals(OzeroVpnServiceStartResult.STICKY, result)
        assertEquals(listOf("clear", "start"), order)
    }

    @Test
    fun `stop action never promotes foreground and keeps shutdown contract`() {
        val calls = Calls()

        val result = calls.dispatcher().dispatch(OzeroVpnService.ACTION_STOP, 3)

        assertEquals(OzeroVpnServiceStartResult.STICKY, result)
        assertEquals(listOf(3), calls.latestStartIds)
        assertEquals(1, calls.stopCalls)
        assertEquals(0, calls.foregroundCalls)
        assertEquals(0, calls.clearStoppingCalls)
        assertEquals(0, calls.startCalls)
    }

    @Test
    fun `stop without injection stops service without foreground promotion`() {
        val calls = Calls(injected = false)

        val result = calls.dispatcher().dispatch(OzeroVpnService.ACTION_STOP, 18)

        assertEquals(OzeroVpnServiceStartResult.NOT_STICKY, result)
        assertEquals(listOf(18), calls.stopSelfIds)
        assertEquals(0, calls.foregroundCalls)
        assertEquals(0, calls.stopCalls)
    }

    @Test
    fun `restart action stops self when tunnel idle and restarts when active`() {
        val idle = Calls(idle = true)
        val idleResult = idle.dispatcher().dispatch(OzeroVpnService.ACTION_RESTART_RUNTIME_CONFIG, 4)

        assertEquals(OzeroVpnServiceStartResult.STICKY, idleResult)
        assertEquals(listOf(4), idle.stopSelfIds)
        assertEquals(0, idle.restartCalls)

        val active = Calls(idle = false)
        val activeResult = active.dispatcher().dispatch(OzeroVpnService.ACTION_RESTART_RUNTIME_CONFIG, 5)

        assertEquals(OzeroVpnServiceStartResult.STICKY, activeResult)
        assertTrue(active.stopSelfIds.isEmpty())
        assertEquals(1, active.restartCalls)
    }

    @Test
    fun `unknown action preserves legacy sticky behavior`() {
        val calls = Calls()

        val result = calls.dispatcher().dispatch("unknown", 6)

        assertEquals(OzeroVpnServiceStartResult.STICKY, result)
        assertEquals(listOf(6), calls.latestStartIds)
        assertTrue(calls.stopSelfIds.isEmpty())
        assertEquals(1, calls.foregroundCalls)
        assertEquals(0, calls.startCalls + calls.stopCalls + calls.restartCalls)
    }

    @Test
    fun `hash collisions for known actions remain unknown`() {
        val calls = Calls()
        val dispatcher = calls.dispatcher()
        val actions = listOf(
            OzeroVpnService.ACTION_START,
            OzeroVpnService.ACTION_STOP,
            OzeroVpnService.ACTION_RESTART_RUNTIME_CONFIG,
        )

        actions.forEachIndexed { index, action ->
            val chars = action.toCharArray()
            chars[chars.lastIndex - 1] = chars[chars.lastIndex - 1] + 1
            chars[chars.lastIndex] = chars[chars.lastIndex] - 31
            val collision = chars.concatToString()
            assertEquals(action.hashCode(), collision.hashCode())
            assertEquals(OzeroVpnServiceStartResult.STICKY, dispatcher.dispatch(collision, 20 + index))
        }

        assertEquals(listOf(20, 21, 22), calls.latestStartIds)
        assertTrue(calls.stopSelfIds.isEmpty())
        assertEquals(3, calls.foregroundCalls)
        assertEquals(0, calls.startCalls + calls.stopCalls + calls.restartCalls)
    }

    @Test
    fun `repeated actions keep callbacks isolated`() {
        val calls = Calls(idle = true)
        val dispatcher = calls.dispatcher()
        dispatcher.dispatch(OzeroVpnService.ACTION_START, 1)
        dispatcher.dispatch(OzeroVpnService.ACTION_RESTART_RUNTIME_CONFIG, 2)
        dispatcher.dispatch(OzeroVpnService.ACTION_STOP, 3)
        dispatcher.dispatch(OzeroVpnService.ACTION_RESTART_RUNTIME_CONFIG, 4)
        dispatcher.dispatch(null, 5)

        assertEquals(listOf(1, 2, 3, 4, 5), calls.latestStartIds)
        assertEquals(1, calls.startCalls)
        assertEquals(1, calls.stopCalls)
        assertEquals(0, calls.restartCalls)
        assertEquals(listOf(2, 4, 5), calls.stopSelfIds)
        assertEquals(1, calls.clearStoppingCalls)
        assertEquals(3, calls.foregroundCalls)
    }

    @Test
    fun `exception during action maps to not sticky and requests terminal stop`() {
        val calls = Calls(throwOnStart = true)

        val result = calls.dispatcher().dispatch(OzeroVpnService.ACTION_START, 9)

        assertEquals(OzeroVpnServiceStartResult.NOT_STICKY, result)
        assertEquals(1, calls.stopCalls)
        assertEquals(listOf(9), calls.stopSelfIds)
    }

    @Test
    fun `exception during stop action is caught and stop fallback is attempted`() {
        val calls = Calls(throwOnStop = true)

        val result = calls.dispatcher().dispatch(OzeroVpnService.ACTION_STOP, 10)

        assertEquals(OzeroVpnServiceStartResult.NOT_STICKY, result)
        assertEquals(2, calls.stopCalls)
        assertEquals(listOf(10), calls.stopSelfIds)
        assertEquals(0, calls.foregroundCalls)
    }

    @Test
    fun `exception during restart action is caught and stop fallback is attempted`() {
        val calls = Calls(throwOnRestart = true)

        val result = calls.dispatcher().dispatch(OzeroVpnService.ACTION_RESTART_RUNTIME_CONFIG, 11)

        assertEquals(OzeroVpnServiceStartResult.NOT_STICKY, result)
        assertEquals(1, calls.restartCalls)
        assertEquals(1, calls.stopCalls)
        assertEquals(listOf(11), calls.stopSelfIds)
    }

    @Test
    fun `exception fallback still returns not sticky when stop also throws`() {
        val calls = Calls(throwOnStart = true, throwOnStop = true)

        val result = calls.dispatcher().dispatch(OzeroVpnService.ACTION_START, 13)

        assertEquals(OzeroVpnServiceStartResult.NOT_STICKY, result)
        assertEquals(1, calls.startCalls)
        assertEquals(1, calls.stopCalls)
        assertEquals(listOf(13), calls.stopSelfIds)
    }

    @Test
    fun `exception before action dispatch is caught and service is stopped`() {
        val calls = Calls(throwOnLatestStartId = true)

        val result = calls.dispatcher().dispatch(OzeroVpnService.ACTION_START, 14)

        assertEquals(OzeroVpnServiceStartResult.NOT_STICKY, result)
        assertEquals(listOf(14), calls.latestStartIds)
        assertEquals(0, calls.startCalls)
        assertEquals(1, calls.stopCalls)
        assertEquals(listOf(14), calls.stopSelfIds)
        assertEquals(0, calls.foregroundCalls)
    }

    @Test
    fun `exception from readiness guard on stop never promotes foreground`() {
        val calls = Calls(throwOnReadyCheck = true)

        val result = calls.dispatcher().dispatch(OzeroVpnService.ACTION_STOP, 15)

        assertEquals(OzeroVpnServiceStartResult.NOT_STICKY, result)
        assertEquals(listOf(15), calls.latestStartIds)
        assertEquals(1, calls.stopCalls)
        assertEquals(listOf(15), calls.stopSelfIds)
        assertEquals(0, calls.foregroundCalls)
    }

    @Test
    fun `null action never touches start state`() {
        val calls = Calls(throwOnClearStopping = true)

        val result = calls.dispatcher().dispatch(null, 16)

        assertEquals(OzeroVpnServiceStartResult.STICKY, result)
        assertEquals(listOf(16), calls.latestStartIds)
        assertEquals(listOf(16), calls.stopSelfIds)
        assertEquals(0, calls.clearStoppingCalls)
        assertEquals(0, calls.startCalls)
        assertEquals(0, calls.stopCalls)
        assertEquals(0, calls.foregroundCalls)
    }

    @Test
    fun `restart idle stopSelf exception is caught and falls back to terminal stop`() {
        val calls = Calls(idle = true, throwOnStopSelf = true)

        val result = calls.dispatcher().dispatch(OzeroVpnService.ACTION_RESTART_RUNTIME_CONFIG, 17)

        assertEquals(OzeroVpnServiceStartResult.NOT_STICKY, result)
        assertEquals(listOf(17), calls.latestStartIds)
        assertEquals(listOf(17, 17), calls.stopSelfIds)
        assertEquals(0, calls.restartCalls)
        assertEquals(1, calls.stopCalls)
    }

    private class Calls(
        private val foreground: Boolean = true,
        private val injected: Boolean = true,
        private val idle: Boolean = false,
        private val startPending: () -> Boolean = { false },
        val platform: PlatformVpnRequest = PlatformVpnRequest(),
        private val stopPending: () -> Boolean = { false },
        private val throwOnStart: Boolean = false,
        private val throwOnStop: Boolean = false,
        private val throwOnRestart: Boolean = false,
        private val throwOnLatestStartId: Boolean = false,
        private val throwOnReadyCheck: Boolean = false,
        private val throwOnClearStopping: Boolean = false,
        private val throwOnStopSelf: Boolean = false,
        private val startAction: () -> Unit = {},
        private val clearStopping: () -> Unit = {},
    ) {
        val latestStartIds = mutableListOf<Int>()
        val stopSelfIds = mutableListOf<Int>()
        var foregroundCalls = 0
        var clearStoppingCalls = 0
        var startCalls = 0
        val explicitStarts = mutableListOf<Boolean>()
        var stopCalls = 0
        var restartCalls = 0

        fun dispatcher() = OzeroVpnServiceActionDispatcher(
            latestStartIdSetter = {
                latestStartIds += it
                if (throwOnLatestStartId) {
                    error("latest failed")
                }
            },
            isChainOrchestratorReady = {
                if (throwOnReadyCheck) {
                    error("ready failed")
                }
                injected
            },
            enterForeground = {
                foregroundCalls++
                foreground
            },
            isTunnelIdle = { idle },
            isStartPending = startPending,
            requirePlatformTunnel = platform::requireTunnel,
            clearPlatformRequest = platform::clear,
            isTerminalStopPending = stopPending,
            clearStopping = {
                clearStoppingCalls++
                if (throwOnClearStopping) {
                    error("clear failed")
                }
                clearStopping()
            },
            stopSelf = {
                stopSelfIds += it
                if (throwOnStopSelf) {
                    error("stopSelf failed")
                }
            },
            startVpn = { explicit ->
                explicitStarts.add(explicit)
                startCalls++
                if (throwOnStart) {
                    error("start failed")
                }
                startAction()
            },
            stopVpn = {
                stopCalls++
                if (throwOnStop && stopCalls == 1) {
                    error("stop failed")
                }
            },
            restartVpn = {
                restartCalls++
                if (throwOnRestart) {
                    error("restart failed")
                }
            },
        )
    }
}
