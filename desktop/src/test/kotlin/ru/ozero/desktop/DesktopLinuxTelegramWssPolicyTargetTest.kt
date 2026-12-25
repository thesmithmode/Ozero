package ru.ozero.desktop

import java.util.concurrent.CompletableFuture
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import ru.ozero.desktop.engines.singbox.SingboxPolicyTunConfig
import ru.ozero.desktop.engines.singbox.DesktopPolicyTunBridgeTarget
import ru.ozero.desktop.engines.singbox.withRoutingHost
import ru.ozero.desktop.engines.warp.DesktopWarpEgressTarget
import ru.ozero.shared.routingui.RoutingPresets
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntimeTestTarget

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class DesktopLinuxTelegramWssPolicyTargetTest {
    @Test
    fun `TGWSS builds a policy TUN bound to its exact WARP owner and protected DNS`() = withRoutingHost("Linux") {
        val lease = "11111111-1111-4111-8111-111111111111"
        val warp = DesktopWarpEgressTarget(
            "ozero-warp-lab", 1280, listOf("10.4.0.2/32"), listOf("192.0.2.10"),
            lease, ready = true, peerHandshakeConfirmed = true,
        )
        val exit = CompletableFuture<Throwable>()
        var alive = true
        var closed = false
        val target = LinuxTelegramWssPolicyTarget(
            24000, warp, false, AutoCloseable { closed = true }, { alive }, exit,
        )
        val json = SingboxPolicyTunConfig.build(RoutingPresets.fullTunnel(), target)
        val config = SingboxPolicyTunConfig.parse(json, target)
        assertEquals(lease, config.parentHelperLeaseId)
        assertTrue(config.groupedParentHelperLeaseIds.isEmpty())
        assertTrue(config.bridgeRouteTables.isEmpty())
        // Direct WSS sockets are marked by the helper, not globally bypassed
        // by an exception that would also cover ordinary Telegram traffic.
        assertEquals(warp.upstreamHosts, config.upstreamHosts)
        assertFalse(config.ipv6Enabled)
        val realDns = JSONObject(json).getJSONObject("dns").getJSONArray("servers").getJSONObject(1)
        assertEquals("engine", realDns.getString("detour"))
        assertFalse(target.isExited())
        alive = false
        assertTrue(target.isExited())
        target.close()
        assertTrue(closed)
    }

    @Test
    fun `grouped TGWSS has one exact WARP parent and reserves each native Bridge table`() = withRoutingHost("Linux") {
        val group = "09c7ef09-5515-4d22-91cf-5fce81df09b4"
        val warpId = "11111111-1111-4111-8111-111111111111"
        val otherId = "22222222-2222-4222-8222-222222222222"
        val warp = DesktopWarpEgressTarget(
            "ozero-warp-lab", 1280, listOf("10.4.0.2/32"), listOf("192.0.2.10"),
            warpId, ready = true, peerHandshakeConfirmed = true,
        )
        val exit = CompletableFuture<Throwable>()
        fun telegram(lease: String = warpId, groupId: String? = group) = LinuxTelegramWssPolicyTarget(
            24000, warp.copy(parentHelperLeaseId = lease), false, AutoCloseable {}, { true }, exit, groupId,
        )
        val alias = DesktopPolicyTunBridgeTarget("warp", warp.interfaceName, warp.upstreamHosts, warpId, false, group)
        val other = DesktopPolicyTunBridgeTarget("fptn", "ozero-fptn", listOf("192.0.2.20"), otherId, false, group)
        val tg = telegram()
        val targets = listOf(tg, alias, other)
        val json = SingboxPolicyTunConfig.build(RoutingPresets.fullTunnel(), tg, targets)
        val config = SingboxPolicyTunConfig.parse(json, tg, targets)
        assertNull(config.parentHelperLeaseId)
        assertEquals(listOf(warpId, otherId), config.groupedParentHelperLeaseIds)
        assertEquals(listOf(20300, 20301), config.bridgeRouteTables)
        assertEquals(listOf("192.0.2.10", "192.0.2.20"), config.upstreamHosts)
        val dns = JSONObject(json).getJSONObject("dns").getJSONArray("servers").getJSONObject(1)
        assertEquals("engine", dns.getString("detour"))
        for (bad in listOf(telegram(otherId), telegram(groupId = "other"), telegram(groupId = null))) {
            assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.build(RoutingPresets.fullTunnel(), bad, listOf(bad, alias, other))
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyTunConfig.build(RoutingPresets.fullTunnel(), tg, listOf(tg, other))
        }
    }

    @Test
    fun `secondary Telegram retains its WARP parent and primary DNS`() = withRoutingHost("Linux") {
        val warpId = "11111111-1111-4111-8111-111111111111"
        val otherId = "22222222-2222-4222-8222-222222222222"
        val group = "09c7ef09-5515-4d22-91cf-5fce81df09b4"
        val warp = DesktopWarpEgressTarget(
            "ozero-warp-lab", 1280, listOf("10.4.0.2/32"), listOf("192.0.2.10"),
            warpId, ready = true, peerHandshakeConfirmed = true,
        )
        val policy = RoutingPresets.fullTunnel().copy(
            groups = listOf(
                RoutingGroup(
                    "telegram", "Telegram", true, RoutingGroupAction.engine("tgwss"),
                    RoutingGroupSources(domains = listOf("telegram.example")),
                ),
            ),
        )
        for (grouped in listOf(false, true)) {
            val tg = LinuxTelegramWssPolicyTarget(
                24000, warp, false, AutoCloseable {}, { true }, CompletableFuture<Throwable>(),
                group.takeIf { grouped },
            )
            val primary = if (grouped) {
                DesktopPolicyTunBridgeTarget("fptn", "ozero-fptn", listOf("192.0.2.20"), otherId, false, group)
            } else {
                DesktopPolicyRuntimeTestTarget("singbox", 24001, mutableListOf())
            }
            val alias =
                DesktopPolicyTunBridgeTarget("warp", warp.interfaceName, warp.upstreamHosts, warpId, false, group)
            val targets = listOf(primary, tg) + listOf(alias).filter { grouped }
            val json = SingboxPolicyTunConfig.build(policy, primary, targets)
            val config = SingboxPolicyTunConfig.parse(json, primary, targets)
            val root = JSONObject(json)
            val outbounds = root.getJSONArray("outbounds")
            val tgOutbound = (0 until outbounds.length()).map(outbounds::getJSONObject)
                .single { it.optInt("server_port") == 24000 }
            val rules = root.getJSONObject("route").getJSONArray("rules")
            assertTrue(
                (0 until rules.length()).map(rules::getJSONObject).any {
                    it.optString("outbound") == tgOutbound.getString("tag") &&
                        it.optJSONArray("domain")?.toList() == listOf("telegram.example")
                }
            )
            assertEquals("engine", root.getJSONObject("route").getString("final"))
            if (grouped) {
                assertNull(config.parentHelperLeaseId)
                assertEquals(listOf(otherId, warpId), config.groupedParentHelperLeaseIds)
                assertEquals(listOf(20300, 20301), config.bridgeRouteTables)
                val aliasTag = (0 until outbounds.length()).map(outbounds::getJSONObject)
                    .single { it.optString("interface") == warp.interfaceName }.getString("tag")
                assertFalse(
                    (0 until rules.length()).map(rules::getJSONObject).any {
                        it.optString("outbound") ==
                            aliasTag
                    }
                )
                val dns = root.getJSONObject("dns").getJSONArray("servers").getJSONObject(1)
                assertEquals("ozero-fptn", dns.getString("bind_interface"))
            } else {
                assertEquals(warpId, config.parentHelperLeaseId)
                assertTrue(config.groupedParentHelperLeaseIds.isEmpty())
                assertTrue(config.bridgeRouteTables.isEmpty())
                val dns = root.getJSONObject("dns").getJSONArray("servers").getJSONObject(1)
                assertEquals("engine", dns.getString("detour"))
            }
        }
    }

    @Test
    fun `unsupported TGWSS has no policy owner but enabling the gate requires one`() {
        assertNull(DesktopEngineSessionVerifier.policyEngineIdForAttempt("TGWSS"))
        assertEquals(
            "tgwss",
            DesktopEngineSessionVerifier.policyEngineIdForAttempt(
                "TGWSS", telegramWssPolicySupported = true,
            )
        )
    }
}
