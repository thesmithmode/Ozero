package ru.ozero.desktop.engines.singbox

import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.routing.RoutingRuleSetFiles
import ru.ozero.shared.routingui.RoutingPresets

class DesktopPolicyMissingRuleSetsTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `missing required Linux lists fail before routes or classifier start`() {
        val store = DesktopRoutingPolicyStore(directory.resolve("policy.json"))
        store.saveConfig(RoutingPresets.russia())
        val events = mutableListOf<String>()
        val target = DesktopPolicyRuntimeTestTarget("masque", 24001, events)
        DesktopPolicyRuntime(store, RoutingRuleSetFiles.None) {
            desktopPolicyRuntimeFakeRunner(directory, events)
        }.use { runtime ->
            val outcome = runtime.startTargets(listOf(target), false).get(5, TimeUnit.SECONDS)
            assertTrue(outcome is DesktopProxyConnection.StartOutcome.Failed)
            assertNull(runtime.currentPolicySession)
            assertFalse("routes:activate" in events)
            assertFalse("process:start" in events)
            assertEquals(1, target.closeCount.get())
            assertEquals(RoutingPresets.russia(), store.loadConfig())
        }
    }
}
