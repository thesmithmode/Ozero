package ru.ozero.desktop

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.singboxfmt.V2RayFmt

internal class DesktopXhttpChainStartupTest : MainDesktopActionFixture() {
    @Test
    fun `manual connection retains xhttp selection when its chain is rejected`() {
        val group = cachedSource("Chain")
        val wrapper = group.profiles.first()
        val bean = V2RayFmt.parseVLESS(
            "vless://b831381d-6324-4d53-ad4f-8cda48b30811@node.example:443?type=xhttp&security=tls",
        )
        val xhttp = DesktopSubscriptionProfile.importedXhttp(group.id, "XHTTP", bean)
        val priority = listOf("FPTN", "SINGBOX", "WARP")
        with(desktop) {
            physicalNetwork = { listOf("test-network") }
            subscriptionGroups = listOf(group.copy(profiles = listOf(wrapper, xhttp)))
            userPreferences = userPreferences.copy(
                lastEngineId = "singbox", manualEngineId = "SINGBOX", languageTag = "ru",
                selectedServerId = "sb-${xhttp.id}", singboxSelectionId = "sb-${xhttp.id}",
                singboxAutoSelect = false, singboxChainProfileIds = listOf(wrapper.id),
                desktopProxyChainEnabled = false, engineAutoPriority = priority,
            )
            assertTrue(singboxConfiguredForStart)
            connectDesktopEngine()
            awaitUi { !autoConnectPending && profileError != null }
            assertTrue(profileError.orEmpty().contains(DesktopStrings.getExact("desktop_start_chain_invalid", "ru")))
            assertEquals("SINGBOX", userPreferences.manualEngineId)
            assertEquals("sb-${xhttp.id}", userPreferences.singboxSelectionId)
            assertEquals("sb-${xhttp.id}", userPreferences.selectedServerId)
            assertEquals(priority, userPreferences.engineAutoPriority)
            assertEquals(listOf(wrapper.id), userPreferences.singboxChainProfileIds)
            assertNull(activeEngineId)
            assertNull(autoContinuation.get())
            assertNull(policyRuntime.currentPolicySession)
            runBlocking { diagnosticQueue.awaitPending() }
            val attempts = desktopLogStore.readRecent().filter { "connect phase=PREPARING outcome=begin" in it }
            assertEquals(1, attempts.size)
            assertTrue(attempts.single().contains("[${desktopEngineLogLabel("SINGBOX")}]"))
        }
    }

    @Test
    fun `selected xhttp and xhttp wrapper both reject the declared chain`() {
        val group = cachedSource("Chain")
        val native = group.profiles.first()
        val bean = V2RayFmt.parseVLESS(
            "vless://b831381d-6324-4d53-ad4f-8cda48b30811@node.example:443?type=xhttp&security=tls",
        )
        val xhttp = DesktopSubscriptionProfile.importedXhttp(group.id, "XHTTP", bean)
        with(desktop) {
            subscriptionGroups = listOf(group.copy(profiles = listOf(native, xhttp)))
            for ((selected, wrapper) in listOf(xhttp to native, native to xhttp)) {
                profile = if (selected == native) SingboxDesktopProfile.parse(native.profileJson) else null
                userPreferences = userPreferences.copy(
                    lastEngineId = "singbox",
                    manualEngineId = "SINGBOX",
                    selectedServerId = "sb-${selected.id}",
                    singboxSelectionId = "sb-${selected.id}",
                    singboxAutoSelect = false,
                    singboxChainProfileIds = listOf(wrapper.id),
                    desktopProxyChainEnabled = false,
                )
                val failure = karingStartupSetupFailure("SINGBOX") { error("runtime must not be opened") }
                assertNotNull(failure)
                if (selected == xhttp) {
                    assertEquals(DesktopStrings.getExact("desktop_start_chain_invalid", "ru"), failure)
                } else {
                    assertTrue(resolveConfiguredSingbox().isFailure)
                }
                assertTrue(startDesktopEngine("SINGBOX").get(5, TimeUnit.SECONDS) is DesktopEngineStartOutcome.Failed)
                assertNull(activeEngineId)
                assertNull(policyRuntime.currentPolicySession)
                assertEquals(listOf(wrapper.id), userPreferences.singboxChainProfileIds)
            }
        }
    }
}
