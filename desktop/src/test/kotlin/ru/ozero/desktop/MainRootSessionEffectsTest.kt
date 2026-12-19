package ru.ozero.desktop

import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.tooling.CompositionData
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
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

@OptIn(ExperimentalTestApi::class, InternalComposeApi::class)
internal class MainRootSessionEffectsTest : MainOrchestrationFixture() {
    @ParameterizedTest
    @ValueSource(strings = ["warp", "ByEdPi"])
    fun `metadata follows the chain owner and is released on external shutdown`(owner: String) {
        val events = CopyOnWriteArrayList<String>()
        val policy = DesktopRoutingPolicyStore()
        val runtime = DesktopPolicyRuntime(policy) { desktopPolicyRuntimeFakeRunner(home, events) }
        val target = DesktopPolicyRuntimeTestTarget("byedpi-singbox", 24001, events)
        val lookup = Job()
        try {
            DesktopAppTestFixture(home, policy, policyRuntime = runtime).use { fixture ->
                runComposeUiTest {
                    mainClock.autoAdvance = false
                    lateinit var data: CompositionData
                    setContent {
                        data = currentComposer.compositionData
                        fixture.Content()
                    }
                    settle()
                    val state = runOnIdle { data.rememberedAppState() }
                    val generation = state.desktopIpMetadataRequestGeneration.get()
                    state.desktopIpMetadataLookupJob.set(lookup)
                    state.desktopIpMetadataLookupEngineId.set(owner)
                    val outcome = runtime.startTargets(listOf(target), false).get(5, TimeUnit.SECONDS)
                    assertEquals(DesktopProxyConnection.StartOutcome.Started, outcome)
                    assertTrue(runtime.markVerified())
                    awaitState { state.previousActiveEngineId == "BYEDPI" }
                    val sameOwner = owner.equals("BYEDPI", ignoreCase = true)
                    if (sameOwner) {
                        assertTrue(lookup.isActive)
                        assertSame(lookup, state.desktopIpMetadataLookupJob.get())
                        assertEquals(generation, state.desktopIpMetadataRequestGeneration.get())
                    } else {
                        assertTrue(lookup.isCancelled)
                        assertNull(state.desktopIpMetadataLookupEngineId.get())
                        assertEquals(generation + 1, state.desktopIpMetadataRequestGeneration.get())
                    }
                    assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
                    awaitState { state.previousActiveEngineId == null }
                    assertTrue(lookup.isCancelled)
                    assertNull(state.desktopIpMetadataLookupJob.get())
                    assertNull(state.desktopIpMetadataLookupEngineId.get())
                    assertEquals(generation + (if (sameOwner) 1 else 2), state.desktopIpMetadataRequestGeneration.get())
                    assertEquals(1, target.closeCount.get())
                }
            }
        } finally {
            lookup.cancel()
        }
    }
}
