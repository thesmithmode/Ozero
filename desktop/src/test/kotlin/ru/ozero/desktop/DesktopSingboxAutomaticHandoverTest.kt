package ru.ozero.desktop

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.KaringHandover
import ru.ozero.singboxfmt.V2RayFmt

internal class DesktopSingboxAutomaticHandoverTest : MainDesktopActionFixture() {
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
