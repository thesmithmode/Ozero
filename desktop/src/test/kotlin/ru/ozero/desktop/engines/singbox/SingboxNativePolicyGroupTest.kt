package ru.ozero.desktop.engines.singbox

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import ru.ozero.desktop.NativeAttemptOwner
import ru.ozero.desktop.LinuxTelegramWssPolicyTarget
import ru.ozero.desktop.engines.warp.DesktopWarpEgressTarget
import ru.ozero.desktop.awaitNativeStart
import ru.ozero.desktop.desktopPolicyTestStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.desktop.vpn.routing.DesktopRoutingRule

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class SingboxNativePolicyGroupTest {
    @TempDir
    lateinit var directory: Path

    private val group = "09c7ef09-5515-4d22-91cf-5fce81df09b4"
    private val bridgeTargets = listOf("warp", "fptn", "urnetwork").mapIndexed { index, engine ->
        DesktopPolicyTunBridgeTarget(
            engineId = engine,
            interfaceName = listOf("ozero012345678", "ozero-fptn", "ozero-urnet")[index],
            upstreamHosts = listOf("192.0.2.${index + 10}"),
            parentHelperLeaseId = "00000000-0000-4000-8000-00000000000${index + 1}",
            policyGroupId = group,
        )
    }
    private val policy = DesktopRoutingPolicy(
        DesktopRoutingAction.ENGINE,
        listOf(
            DesktopRoutingRule(
                "fptn", 0, true, domains = listOf("fptn.example"),
                action = DesktopRoutingAction.ENGINE, engineId = "fptn",
            ),
            DesktopRoutingRule(
                "urnetwork", 1, true, domains = listOf("ur.example"),
                action = DesktopRoutingAction.ENGINE, engineId = "urnetwork",
            ),
        ),
        "warp",
    )

    @Test
    fun `three Linux native targets receive distinct route-table and parent ownership`() = withRoutingHost("Linux") {
        val json = SingboxPolicyTunConfig.build(policy, bridgeTargets.first(), bridgeTargets)
        val config = SingboxPolicyTunConfig.parse(json, bridgeTargets.first(), bridgeTargets)
        assertNull(config.parentHelperLeaseId)
        assertEquals(bridgeTargets.map { it.parentHelperLeaseId }, config.groupedParentHelperLeaseIds)
        assertEquals(listOf(20300, 20301, 20302), config.bridgeRouteTables)
        assertEquals(bridgeTargets.map { it.interfaceName }, config.permittedEgressInterfaces)
        assertEquals(bridgeTargets.flatMap { it.upstreamHosts }, config.upstreamHosts)
        val outbounds = JSONObject(json).getJSONArray("outbounds")
        val bridges = (0 until outbounds.length()).map { outbounds.getJSONObject(it) }
            .filter { it.getString("type") == "bridge" }
        assertEquals(listOf(18000, 18002, 18004), bridges.map { it.getInt("iproute2_rule_index") })
        assertEquals(bridgeTargets.map { it.interfaceName }, bridges.map { it.getString("interface") })
    }

    @Test
    fun `mixed group identity or duplicate parent and adapter fail before privileged work`() =
        withRoutingHost("Linux") {
            val last = bridgeTargets.last()
            for (invalid in listOf(
                last.copy(policyGroupId = null),
                last.copy(policyGroupId = "other"),
                last.copy(parentHelperLeaseId = bridgeTargets.first().parentHelperLeaseId),
                last.copy(interfaceName = bridgeTargets.first().interfaceName),
                last.copy(parentHelperLeaseId = null),
            )) {
                assertThrows(IllegalArgumentException::class.java) {
                    SingboxPolicyTunConfig.build(policy, bridgeTargets.first(), bridgeTargets.dropLast(1) + invalid)
                }
            }
        }

    @Tag("native")
    @Test
    fun `bundled sing-box admits native Bridge and grouped Telegram routing configurations`() {
        val path = Path.of("src/main/resources/native/singbox/linux-x86_64/sing-box")
        val executable = if (Files.isExecutable(path)) path else Path.of("desktop").resolve(path)
        assumeTrue(Files.isExecutable(executable), "Packaged native sing-box is not staged")
        val bridge = bridgeTargets.first()
        val warp = DesktopWarpEgressTarget(
            bridge.interfaceName, 1280, listOf("10.4.0.2/32"), bridge.upstreamHosts,
            bridge.parentHelperLeaseId, ready = true, peerHandshakeConfirmed = true,
        )
        val tg = LinuxTelegramWssPolicyTarget(
            24000, warp, false, AutoCloseable {}, { true }, CompletableFuture<Throwable>(), group,
        )
        val configs = listOf(directory.resolve("group-bridge.json"), directory.resolve("group-tgwss.json"))
        withRoutingHost("Linux") {
            Files.writeString(configs[0], SingboxPolicyTunConfig.build(policy, bridge, bridgeTargets))
            Files.writeString(
                configs[1],
                SingboxPolicyTunConfig.build(
                    policy.copy(defaultEngineId = "tgwss"), tg,
                    listOf(tg) + bridgeTargets
                ),
            )
        }
        for (config in configs) {
            val process = ProcessBuilder(executable.toAbsolutePath().toString(), "check", "-c", config.toString())
                .redirectErrorStream(true).start()
            try {
                assertTrue(process.waitFor(15, TimeUnit.SECONDS), "native config check timed out")
                assertEquals(0, process.exitValue(), process.inputStream.bufferedReader().readText())
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        }
    }

    @Test
    fun `partially prepared native target cleanup remains retryable and blocks reconnect`() {
        val startupFailure = IOException("native target startup failed")
        val events = mutableListOf<String>()
        var attempts = 0
        val failedOwner = NativeAttemptOwner {
            events += "native"
            if (++attempts == 1) throw IOException("cleanup still pending")
        }
        val first = DesktopPolicyRuntimeTestTarget("masque", 24001, events)
        val runtime = DesktopPolicyRuntime(
            policyStore = desktopPolicyTestStore(directory.resolve("policy.json")),
            runnerFactory = { desktopPolicyRuntimeFakeRunner(directory, events) },
        )
        runtime.use {
            val outcome = it.startTargets(
                emptyList(), false,
                listOf(
                    PolicyTunTargetFactory("masque") { first },
                    PolicyTunTargetFactory("warp", failedOwner) {
                        failedOwner.claim()
                        throw startupFailure
                    },
                ),
            ).get(5, TimeUnit.SECONDS) as DesktopProxyConnection.StartOutcome.Failed
            assertSame(startupFailure, outcome.failure)
            assertFalse(outcome.cleanupComplete)
            assertEquals(listOf("native", "target:masque"), events)
            assertEquals(
                DesktopProxyConnection.StartOutcome.Rejected,
                it.startTargets(listOf(first), false).get(5, TimeUnit.SECONDS),
            )
            assertTrue(it.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(listOf("native", "target:masque", "native"), events)
        }
    }

    @Test
    fun `rejected native attempt does not close an unclaimed existing owner`() {
        var releases = 0
        val owner = NativeAttemptOwner { releases++ }
        val result = awaitNativeStart(CompletableFuture.completedFuture("rejected"), { false }) {
            if (it == "active") owner.claim()
        }
        assertEquals("rejected", result)
        owner.close()
        assertEquals(0, releases)
    }
}
