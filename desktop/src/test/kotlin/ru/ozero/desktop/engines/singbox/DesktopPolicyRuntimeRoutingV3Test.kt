package ru.ozero.desktop.engines.singbox

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.RoutingRuleSetFiles
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingPresets
import ru.ozero.shared.routingui.RuleSetEntry

class DesktopPolicyRuntimeRoutingV3Test {
    private class CapturingProcess : PolicyTunProcess {
        @Volatile var configJson: String? = null

        @Volatile private var current: PolicyTunProcess.State = PolicyTunProcess.State.Stopped

        override fun start(configJson: String, privateDataDirectory: Path): PolicyTunProcess.State {
            this.configJson = configJson
            return PolicyTunProcess.State.Running(88).also { current = it }
        }

        override fun state(): PolicyTunProcess.State = current
        override fun exitSignal() = null
        override fun stop(): PolicyTunProcess.State {
            current = PolicyTunProcess.State.Stopped
            return current
        }
    }

    private class Files(private val root: Path) : RoutingRuleSetFiles {
        override fun catalogPath(entry: RuleSetEntry): String =
            root.resolve(entry.fileName).toString()

        override fun remotePath(remote: RemoteRuleSet): String? = null
    }

    @Test
    fun `stored v3 split dns pins probe hosts to the engine and uses rule sets`() = withRoutingHost("Linux") {
        val directory = java.nio.file.Files.createTempDirectory("ozero-policy-runtime-v3-")
        val process = CapturingProcess()
        val store = DesktopRoutingPolicyStore(directory.resolve("routing.json"))
        store.saveConfig(RoutingPresets.russia())
        val runtime = DesktopPolicyRuntime(
            policyStore = store,
            ruleSetFiles = Files(directory.resolve("rulesets")),
            runnerFactory = {
                SingboxPolicyTunRunner(
                    process = process,
                    deviceFactory = PolicyTunDeviceLeaseFactory { AutoCloseable {} },
                    routeFactory = PolicyTunRouteLeaseFactory { _, _ -> AutoCloseable {} },
                    privateDataDirectory = directory,
                    interfaceProbe = PolicyTunInterfaceProbe { true },
                    pollIntervalMillis = 1,
                )
            },
        )
        val target = DesktopPolicyRuntimeTestTarget("masque", 24011, mutableListOf())
        try {
            assertEquals(
                DesktopProxyConnection.StartOutcome.Started,
                runtime.startTargets(listOf(target), bypassLan = false, activeEngineId = "masque")
                    .get(5, TimeUnit.SECONDS),
            )
            val config = JSONObject(checkNotNull(process.configJson))
            val servers = config.getJSONObject("dns").getJSONArray("servers")
            val serverTags = (0 until servers.length()).map { servers.getJSONObject(it).getString("tag") }
            assertTrue(SingboxPolicyTunConfig.DIRECT_DNS_TAG !in serverTags, serverTags.toString())
            val route = config.getJSONObject("route")
            assertEquals("direct", route.getString("final"))
            val ruleSets = route.getJSONArray("rule_set")
            val paths = (0 until ruleSets.length()).map { ruleSets.getJSONObject(it).getString("path") }
            assertTrue(paths.any { it.endsWith("geosite-telegram.srs") }, paths.toString())
            val rules = route.getJSONArray("rules")
            val probeRule = (0 until rules.length()).map { rules.getJSONObject(it) }
                .first { it.has("domain") && it.getJSONArray("domain").toList().containsAll(PROBE_HOSTS) }
            assertTrue(probeRule.getString("outbound") != "direct")
            // A v3 file cannot be read by the legacy codec; verification falls back to the engine-default view.
            assertEquals(DesktopRoutingAction.ENGINE, runtime.currentPolicySession?.policy?.defaultAction)
            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
        } finally {
            runtime.close()
            directory.toFile().deleteRecursively()
        }
    }
}

internal fun withRoutingHost(name: String, block: () -> Unit) {
    val previous = System.setProperty("os.name", name)
    try {
        block()
    } finally {
        if (previous == null) System.clearProperty("os.name") else System.setProperty("os.name", previous)
    }
}
