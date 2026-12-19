package ru.ozero.desktop

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntimeTestTarget
import ru.ozero.desktop.engines.singbox.desktopPolicyRuntimeFakeRunner
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

internal class MainPolicyDisconnectOwnershipTest : MainOrchestrationFixture() {
    @ParameterizedTest
    @ValueSource(strings = ["fptn", "byedpi-singbox"])
    fun `settings disconnect acts on its live owner and leaves a replacement engine alone`(owner: String) {
        val events = CopyOnWriteArrayList<String>()
        val policy = DesktopRoutingPolicyStore()
        val runtime = DesktopPolicyRuntime(policy) { desktopPolicyRuntimeFakeRunner(home.resolve("runner"), events) }
        fun start(id: String): DesktopPolicyRuntimeTestTarget {
            val target = DesktopPolicyRuntimeTestTarget(id, 24001, events)
            val outcome = runtime.startTargets(listOf(target), false).get(5, TimeUnit.SECONDS)
            assertEquals(DesktopProxyConnection.StartOutcome.Started, outcome)
            assertTrue(runtime.markVerified())
            return target
        }
        DesktopAppTestFixture(home, policy, policyRuntime = runtime).use { fixture ->
            val state = fixture.contentState()
            fun disconnect() = runBlocking {
                state.coroutineScope = this
                if (owner == "fptn") state.disconnectFptn() else state.disconnectByeDpi()
            }

            val first = start(owner)
            val stale = runtime.snapshot()
            assertNull(state.proxyConnectionSnapshot.engineId)
            disconnect()
            assertNull(runtime.currentPolicySession)
            runBlocking {
                withTimeout(5_000) {
                    while (runtime.snapshot().state != State.STOPPED) delay(10)
                }
            }
            assertEquals(1, first.closeCount.get())
            assertTrue(events.indexOf("routes:close") in 0 until events.indexOf("target:$owner"))

            val replacement = start("singbox")
            val session = checkNotNull(runtime.currentPolicySession)
            state.proxyConnectionSnapshot = stale
            disconnect()
            assertSame(session, runtime.currentPolicySession)
            assertEquals(State.VERIFIED, runtime.snapshot().state)
            assertEquals(0, replacement.closeCount.get())
        }
    }
}
