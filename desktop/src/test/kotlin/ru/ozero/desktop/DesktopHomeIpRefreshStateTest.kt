package ru.ozero.desktop

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntimeTestTarget
import ru.ozero.desktop.engines.singbox.PolicyTunTargetFactory
import ru.ozero.desktop.engines.singbox.desktopPolicyRuntimeFakeRunner
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult

internal class DesktopHomeIpRefreshStateTest : MainOrchestrationFixture() {
    private val info = DesktopIpInfo("192.0.2.1", null, null, null)

    private fun startSession(
        runtime: DesktopPolicyRuntime,
        events: MutableList<String>,
    ): DesktopPolicyRuntime.PolicySession {
        val target = DesktopPolicyRuntimeTestTarget("masque", 24001, events)
        val start = runtime.startTargets(emptyList(), false, listOf(PolicyTunTargetFactory(target.engineId) { target }))
        assertEquals(DesktopProxyConnection.StartOutcome.Started, start.get(5, TimeUnit.SECONDS))
        return checkNotNull(runtime.currentPolicySession)
    }

    @Test
    fun `refresh requires a verified session and probe and retries after failure`() = runBlocking {
        val events = mutableListOf<String>()
        val store = DesktopRoutingPolicyStore(home.resolve("policy.json"))
        val runtime = DesktopPolicyRuntime(store, runnerFactory = { desktopPolicyRuntimeFakeRunner(home, events) })
        DesktopAppTestFixture(home, routingPolicyStore = store, policyRuntime = runtime).use { fixture ->
            val state = fixture.contentState()
            state.coroutineScope = this
            var calls = 0
            state.refreshDesktopHomeIp()
            assertNull(state.desktopIpMetadataLookupJob.get())

            val session = startSession(runtime, events)
            state.policyProbe = DesktopPolicyProbe {
                calls++
                LinuxPolicyProbeResult.Verified(info)
            }
            state.refreshDesktopHomeIp()
            assertEquals(0, calls)
            assertTrue(runtime.markVerified(session, LinuxPolicyProbeResult.Verified(info)))
            state.policyProbe = null
            state.refreshDesktopHomeIp()
            assertNull(state.desktopIpMetadataLookupJob.get())

            state.policyProbe = DesktopPolicyProbe {
                calls++
                error("offline")
            }
            state.refreshDesktopHomeIp()
            withTimeout(10_000) { checkNotNull(state.desktopIpMetadataLookupJob.get()).join() }
            assertEquals(
                DesktopConnectionIpMetadata("masque", null, session = session),
                state.desktopConnectionIpMetadata,
            )
            assertNull(state.desktopIpMetadataLookupEngineId.get())

            state.policyProbe = DesktopPolicyProbe {
                calls++
                LinuxPolicyProbeResult.Verified(info)
            }
            state.refreshDesktopHomeIp()
            withTimeout(10_000) { checkNotNull(state.desktopIpMetadataLookupJob.get()).join() }
            assertEquals(2, calls)
            assertEquals(
                DesktopConnectionIpMetadata("masque", info, session = session),
                state.desktopConnectionIpMetadata,
            )
        }
    }

    @Test
    fun `in-flight refresh ignores duplicate clicks and cannot publish after reconnect`() = runBlocking {
        val events = mutableListOf<String>()
        val store = DesktopRoutingPolicyStore(home.resolve("policy.json"))
        val runtime = DesktopPolicyRuntime(store, runnerFactory = { desktopPolicyRuntimeFakeRunner(home, events) })
        DesktopAppTestFixture(home, routingPolicyStore = store, policyRuntime = runtime).use { fixture ->
            val state = fixture.contentState()
            state.coroutineScope = this
            val session = startSession(runtime, events)
            assertTrue(runtime.markVerified(session, LinuxPolicyProbeResult.Verified(info)))
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            state.policyProbe = DesktopPolicyProbe {
                entered.complete(Unit)
                release.await()
                LinuxPolicyProbeResult.Verified(info)
            }
            state.refreshDesktopHomeIp()
            val lookup = checkNotNull(state.desktopIpMetadataLookupJob.get())
            try {
                withTimeout(5_000) { entered.await() }
                val loading = state.desktopConnectionIpMetadata
                state.refreshDesktopHomeIp()
                assertSame(lookup, state.desktopIpMetadataLookupJob.get())
                assertTrue(checkNotNull(loading).loading)
                assertTrue(runtime.disconnectSession(session).get(5, TimeUnit.SECONDS))
                val next = startSession(runtime, events)
                assertFalse(next === session)
                assertTrue(runtime.markVerified(next, LinuxPolicyProbeResult.Verified(info)))
                release.complete(Unit)
                withTimeout(10_000) { lookup.join() }
                assertSame(loading, state.desktopConnectionIpMetadata)
                assertNull(state.desktopIpMetadataLookupJob.get())
            } finally {
                release.complete(Unit)
                withTimeout(10_000) { lookup.cancelAndJoin() }
            }
        }
    }

    @Test
    fun `cancelled refresh clears its ownership without publishing a result`() = runBlocking {
        val events = mutableListOf<String>()
        val store = DesktopRoutingPolicyStore(home.resolve("policy.json"))
        val runtime = DesktopPolicyRuntime(store, runnerFactory = { desktopPolicyRuntimeFakeRunner(home, events) })
        DesktopAppTestFixture(home, routingPolicyStore = store, policyRuntime = runtime).use { fixture ->
            val state = fixture.contentState()
            state.coroutineScope = this
            val session = startSession(runtime, events)
            assertTrue(runtime.markVerified(session, LinuxPolicyProbeResult.Verified(info)))
            val entered = CompletableDeferred<Unit>()
            state.policyProbe = DesktopPolicyProbe {
                entered.complete(Unit)
                CompletableDeferred<Unit>().await()
                LinuxPolicyProbeResult.Verified(info)
            }
            state.refreshDesktopHomeIp()
            val lookup = checkNotNull(state.desktopIpMetadataLookupJob.get())
            try {
                withTimeout(5_000) { entered.await() }
                val loading = state.desktopConnectionIpMetadata
                withTimeout(10_000) { lookup.cancelAndJoin() }
                assertSame(loading, state.desktopConnectionIpMetadata)
                assertNull(state.desktopIpMetadataLookupJob.get())
                assertNull(state.desktopIpMetadataLookupEngineId.get())
            } finally {
                withTimeout(10_000) { lookup.cancelAndJoin() }
            }
        }
    }
}
