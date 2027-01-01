package ru.ozero.desktop

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopSplitTunnelMode
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopProxyChainEngine
import ru.ozero.desktop.vpn.core.KaringHandover
import ru.ozero.singboxfmt.V2RayFmt

internal class DesktopSingboxAutomaticHandoverTest : MainDesktopActionFixture() {
    @Test
    fun `group auto passes only allowed profiles through the configured upstream`() {
        val base = autoSubscription("blocked.example", "first.example", "second.example")
        val group = base.copy(
            profiles = base.profiles.mapIndexed { index, profile ->
                profile.copy(name = listOf("DE-01", "FR-01", "GB-01")[index])
            },
        )
        val other = autoSubscription("other.example")
        with(desktop) {
            subscriptionGroups = listOf(other, group)
            userPreferences = userPreferences.copy(
                manualEngineId = "SINGBOX", singboxAutoSelect = true, desktopProxyChainEnabled = true,
                singboxAutoGroupId = group.id, singboxExcludedCountriesByGroup = mapOf(group.id to setOf("DE")),
            )
            val selected = resolveConfiguredSingbox().getOrThrow()
            val json = DesktopProxyChainEngine.withSocksUpstream(selected.sourceJson, "127.0.0.1", 1081)
            val root = JSONObject(json)
            val outbounds = root.getJSONArray("outbounds")
            val entries = (0 until outbounds.length()).map { outbounds.getJSONObject(it) }
            val proxies = entries.filter { it.optString("server") in setOf("first.example", "second.example") }
            assertEquals(setOf("first.example", "second.example"), proxies.map { it.getString("server") }.toSet())
            assertTrue(proxies.all { it.optString("detour") == "ozero-chain-upstream" })
            val urltest = entries.single { it.optString("type") == "urltest" }
            assertEquals(urltest.getString("tag"), root.getJSONObject("route").getString("final"))
            val members = urltest.getJSONArray("outbounds")
            assertEquals(
                proxies.map { it.getString("tag") }.toSet(),
                (0 until members.length()).map { members.getString(it) }.toSet(),
            )
            assertTrue(entries.none { it.optString("server") in setOf("blocked.example", "other.example") })
            val upstream = entries.single { it.optString("tag") == "ozero-chain-upstream" }
            assertEquals("socks", upstream.getString("type"))
            assertEquals("127.0.0.1", upstream.getString("server"))
            assertEquals(1081, upstream.getInt("server_port"))
        }
    }

    @Test
    fun `missing xray does not block available native candidates`() {
        val group = autoSubscription(*(1..50).map { "node$it.example" }.toTypedArray())
        val bean = V2RayFmt.parseVLESS(
            "vless://b831381d-6324-4d53-ad4f-8cda48b30811@xhttp.example:443?type=xhttp&security=tls",
        )
        val profile = DesktopSubscriptionProfile.importedXhttp(group.id, "Node", bean)
        val missing = GfVpnV2Runtime({ null }, { error("Unexpected staging") }, "Linux", "amd64")
        with(desktop) {
            subscriptionGroups = listOf(group.copy(profiles = group.profiles + profile))
            userPreferences = userPreferences.copy(manualEngineId = "SINGBOX", singboxAutoSelect = true)
            assertEquals(null, karingStartupSetupFailure("SINGBOX") { missing })
        }
    }

    @Test
    fun `byedpi chain excludes xhttp and retains native target`() {
        val group = autoSubscription("native.example")
        val bean = V2RayFmt.parseVLESS(
            "vless://b831381d-6324-4d53-ad4f-8cda48b30811@xhttp.example:443?type=xhttp&security=tls",
        )
        val profile = DesktopSubscriptionProfile.importedXhttp(group.id, "Node", bean)
        with(desktop) {
            subscriptionGroups = listOf(group.copy(profiles = listOf(profile) + group.profiles))
            userPreferences = userPreferences.copy(
                manualEngineId = "SINGBOX", singboxAutoSelect = true, desktopProxyChainEnabled = true,
            )
            val plan = automaticCompatibleSingboxPlan(null, runtime = { error("Xray must not be checked for a chain") })
                .getOrThrow()
            assertEquals(1, plan.candidateCount)
            assertTrue(plan.targets.single() is ru.ozero.desktop.engines.singbox.DesktopSingboxAutomaticTarget.Native)
        }
    }

    @Test
    fun `native-only resolution for policy retains native after xhttp`() {
        val group = autoSubscription("native.example")
        val bean = V2RayFmt.parseVLESS(
            "vless://b831381d-6324-4d53-ad4f-8cda48b30811@xhttp.example:443?type=xhttp&security=tls",
        )
        val profile = DesktopSubscriptionProfile.importedXhttp(group.id, "Node", bean)
        with(desktop) {
            subscriptionGroups = listOf(group.copy(profiles = listOf(profile) + group.profiles))
            userPreferences = userPreferences.copy(manualEngineId = "SINGBOX", singboxAutoSelect = true)
            assertTrue(resolveConfiguredSingbox().getOrThrow().sourceJson.contains("native.example"))
            assertEquals(
                listOf("singbox"),
                configuredProxyTargetFactories(setOf("singbox"), emptySet(), false).map { it.engineId },
            )
            subscriptionGroups = listOf(group.copy(profiles = listOf(profile)))
            assertTrue(resolveConfiguredSingbox().isFailure)
        }
    }

    @Test
    fun `protected auto considers numeric native candidate after xhttp`() {
        val group = autoSubscription("192.0.2.10")
        val bean = V2RayFmt.parseVLESS(
            "vless://b831381d-6324-4d53-ad4f-8cda48b30811@xhttp.example:443?type=xhttp&security=tls",
        )
        val profile = DesktopSubscriptionProfile.importedXhttp(group.id, "Node", bean)
        with(desktop) {
            subscriptionGroups = listOf(group.copy(profiles = listOf(profile) + group.profiles))
            userPreferences = userPreferences.copy(manualEngineId = "SINGBOX", singboxAutoSelect = true)
            assertEquals(supportsDesktopAutoGuard(System.getProperty("os.name")), supportsProtectedAuto("SINGBOX"))
            subscriptionGroups = listOf(group.copy(profiles = listOf(profile)))
            assertTrue(!supportsProtectedAuto("SINGBOX"))
        }
    }

    @Test
    fun `automatic startup rejects an empty catalog despite a previous manual profile and retries after refresh`() {
        val refreshed = autoSubscription("refreshed.example")
        val previous = autoSubscription("previous.example")
        with(desktop) {
            val preferences = userPreferences.copy(
                manualEngineId = "SINGBOX",
                singboxAutoSelect = true,
                singboxAutoGroupId = refreshed.id,
                singboxPinnedProfileId = null,
                splitTunnelMode = DesktopSplitTunnelMode.ALL,
                desktopProxyChainEnabled = false,
            )
            userPreferences = preferences
            profile = SingboxDesktopProfile.parse(previous.profiles.single().profileJson)
            subscriptionGroups = listOf(refreshed.copy(profiles = emptyList()))
            val oldArchitecture = System.setProperty("os.arch", "aarch64")
            try {
                assertEquals(
                    DesktopEngineStartOutcome.Failed(true, "Нет доступных серверов подписок для авто-выбора sing-box."),
                    attemptAutomaticSingbox(),
                )
                profile = null
                subscriptionGroups = listOf(refreshed)
                assertEquals(
                    DesktopEngineStartOutcome.Failed(true, "The bundled sing-box runtime is available on x64 only."),
                    attemptAutomaticSingbox(),
                )
                assertEquals(preferences, userPreferences)
                assertNull(activeEngineId)
                assertNull(policyRuntime.currentPolicySession)
            } finally {
                if (oldArchitecture == null) {
                    System.clearProperty("os.arch")
                } else {
                    System.setProperty("os.arch", oldArchitecture)
                }
            }
        }
    }

    private fun DesktopAppState.attemptAutomaticSingbox(): DesktopEngineStartOutcome =
        startIdleDesktopEngineAttempt(
            "SINGBOX", consentHandover = false, warpProfileForAttempt = null, cancellation = null,
        ).get(5, TimeUnit.SECONDS)

    @Test
    fun `missing xray for automatic group fails before handover`() = runBlocking {
        val bean = V2RayFmt.parseVLESS(
            "vless://b831381d-6324-4d53-ad4f-8cda48b30811@node.example:443?type=xhttp&security=tls",
        )
        val profile = DesktopSubscriptionProfile.importedXhttp("group", "Node", bean)
        val missing = GfVpnV2Runtime({ null }, { error("Unexpected staging") }, "Linux", "amd64")
        val owner = DesktopVpnRouteOwner("tun0", "karing", 7)
        val commands = mutableListOf<Boolean>()
        var starts = 0
        with(desktop) {
            subscriptionGroups = listOf(DesktopSubscriptionGroup("group", "Group", "", profiles = listOf(profile)))
            userPreferences = userPreferences.copy(manualEngineId = "SINGBOX", singboxAutoSelect = true)
            val handover = KaringHandover(
                linuxPreflight = { owner }, snapshot = { setOf(owner) },
                send = {
                    commands += it
                    true
                }, windows = { false }, pause = { error("Unexpected disconnect") },
            )
            val result = handover.start(
                consent = true, systemVpn = true,
                validateBeforeHandover = { karingStartupSetupFailure("SINGBOX") { missing } },
            ) {
                starts++
                DesktopEngineStartOutcome.Started
            }
            assertTrue(result is DesktopEngineStartOutcome.Failed)
            assertEquals(0, starts)
            assertTrue(commands.isEmpty())
        }
    }
}
