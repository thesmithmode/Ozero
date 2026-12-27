package ru.ozero.desktop

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopVpnController

class DesktopEngineSessionVerifierTest {
    @Test
    fun `HEV readiness remains unverified and requires the current ByeDPI owner`() {
        for (state in DesktopVpnController.State.entries) {
            assertEquals(
                state == DesktopVpnController.State.ACTIVE_UNVERIFIED,
                desktopAcceptByeDpiSession(true, null, "byedpi", state) { error("must stay unverified") },
            )
            assertFalse(desktopAcceptByeDpiSession(true, null, "other", state) { error("wrong owner") })
            assertFalse(desktopAcceptByeDpiSession(true, null, null, state) { error("missing owner") })
        }
    }

    @Test
    fun `only the attempted and currently active engine is verified`() {
        val calls = mutableListOf<String>()

        val verified = DesktopEngineSessionVerifier.markVerified(
            attemptedEngineId = "WARP",
            activePolicyEngineId = "warp",
            expectedPolicyEngineId = "warp",
            markPolicyRuntime = {
                calls += "policy"
                true
            },
            markWarp = {
                calls += "warp"
                true
            },
            markFptn = {
                calls += "fptn"
                true
            },
            markByeDpi = {
                calls += "byedpi"
                true
            },
            markUrNetwork = {
                calls += "urnetwork"
                true
            },
        )

        assertTrue(verified)
        assertEquals(listOf("policy", "warp"), calls)
    }

    @Test
    fun `stale attempt cannot verify a different active policy engine`() {
        val calls = mutableListOf<String>()

        val verified = DesktopEngineSessionVerifier.markVerified(
            attemptedEngineId = "SINGBOX",
            activePolicyEngineId = "masque",
            expectedPolicyEngineId = "singbox",
            markPolicyRuntime = {
                calls += "policy"
                true
            },
            markWarp = {
                calls += "warp"
                true
            },
            markFptn = {
                calls += "fptn"
                true
            },
            markByeDpi = {
                calls += "byedpi"
                true
            },
            markUrNetwork = {
                calls += "urnetwork"
                true
            },
        )

        assertFalse(verified)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `stale cleanup leaves a newer active engine alone`() = runBlocking {
        var disconnectCalls = 0

        val cleanupComplete = DesktopEngineSessionVerifier.disconnectIfCurrentOwner(
            attemptedEngineId = "SINGBOX",
            activePolicyEngineId = "masque",
            expectedPolicyEngineId = "singbox",
        ) {
            disconnectCalls += 1
            true
        }

        assertTrue(cleanupComplete)
        assertEquals(0, disconnectCalls)
    }

    @Test
    fun `sing-box chain and standalone ByeDPI verify their own runtime`() {
        val calls = mutableListOf<String>()

        val chainVerified = DesktopEngineSessionVerifier.markVerified(
            attemptedEngineId = "SINGBOX",
            activePolicyEngineId = "byedpi-singbox",
            expectedPolicyEngineId = "byedpi-singbox",
            markPolicyRuntime = {
                calls += "policy"
                true
            },
            markWarp = {
                calls += "warp"
                true
            },
            markFptn = {
                calls += "fptn"
                true
            },
            markByeDpi = {
                calls += "byedpi"
                true
            },
            markUrNetwork = {
                calls += "urnetwork"
                true
            },
        )
        val standaloneVerified = DesktopEngineSessionVerifier.markVerified(
            attemptedEngineId = "BYEDPI",
            activePolicyEngineId = null,
            expectedPolicyEngineId = null,
            markPolicyRuntime = {
                calls += "policy"
                true
            },
            markWarp = {
                calls += "warp"
                true
            },
            markFptn = {
                calls += "fptn"
                true
            },
            markByeDpi = {
                calls += "byedpi"
                true
            },
            markUrNetwork = {
                calls += "urnetwork"
                true
            },
        )

        assertTrue(chainVerified)
        assertTrue(standaloneVerified)
        assertEquals(listOf("policy", "byedpi"), calls)
    }

    @Test
    fun `Sing-box ByeDPI chain verifies the runtime selected for that attempt`() {
        val expectedPolicyEngineId = DesktopEngineSessionVerifier.policyEngineIdForAttempt(
            attemptedEngineId = "SINGBOX",
            singboxUsesByeDpiChain = true,
        )
        var policyVerifications = 0
        var byeDpiVerifications = 0

        val verified = DesktopEngineSessionVerifier.markVerified(
            attemptedEngineId = "SINGBOX",
            activePolicyEngineId = "byedpi-singbox",
            expectedPolicyEngineId = expectedPolicyEngineId,
            markPolicyRuntime = {
                policyVerifications += 1
                true
            },
            markWarp = { true },
            markFptn = { true },
            markByeDpi = {
                byeDpiVerifications += 1
                true
            },
            markUrNetwork = { true },
        )

        assertTrue(verified)
        assertEquals("byedpi-singbox", expectedPolicyEngineId)
        assertEquals(1, policyVerifications)
        assertEquals(0, byeDpiVerifications)
    }
}
