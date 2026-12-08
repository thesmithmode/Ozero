package ru.ozero.desktop

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopEngineSessionVerifierTest {
    @Test
    fun `only the attempted and currently active engine is verified`() {
        val calls = mutableListOf<String>()

        val verified = DesktopEngineSessionVerifier.markVerified(
            attemptedEngineId = "WARP",
            activePolicyEngineId = "warp",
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
        ) {
            disconnectCalls += 1
            true
        }

        assertTrue(cleanupComplete)
        assertEquals(0, disconnectCalls)
    }

    @Test
    fun `ByeDPI chain and standalone start verify their own runtime`() {
        val calls = mutableListOf<String>()

        val chainVerified = DesktopEngineSessionVerifier.markVerified(
            attemptedEngineId = "BYEDPI",
            activePolicyEngineId = "byedpi-singbox",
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
}
