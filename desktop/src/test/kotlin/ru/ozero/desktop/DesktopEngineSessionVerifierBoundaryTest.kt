package ru.ozero.desktop

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopEngineSessionVerifierBoundaryTest {
    @Test
    fun `maps every policy backed engine and both ByeDPI chain forms`() {
        val cases = listOf(
            "BYEDPI" to null,
            "WARP" to "warp",
            "FPTN" to "fptn",
            "URNETWORK" to "urnetwork",
            "SINGBOX" to "singbox",
            "OPERA" to "opera",
            "MASTERDNS" to "masterdns",
            "MASQUE" to "masque",
        )

        cases.forEach { (engineId, expected) ->
            assertEquals(expected, DesktopEngineSessionVerifier.policyEngineIdForAttempt(engineId.lowercase()))
        }
        assertEquals(
            "byedpi-singbox",
            DesktopEngineSessionVerifier.policyEngineIdForAttempt("BYEDPI", byeDpiUsesSingboxChain = true),
        )
        assertEquals(
            "byedpi-singbox",
            DesktopEngineSessionVerifier.policyEngineIdForAttempt("SINGBOX", singboxUsesByeDpiChain = true),
        )
        assertNull(DesktopEngineSessionVerifier.policyEngineIdForAttempt("unknown"))
    }

    @Test
    fun `owner match is case insensitive and standalone ByeDPI requires no policy owner`() {
        assertTrue(DesktopEngineSessionVerifier.ownsCurrentSession("WARP", "WaRp", "warp"))
        assertFalse(DesktopEngineSessionVerifier.ownsCurrentSession("WARP", "masque", "warp"))
        assertTrue(DesktopEngineSessionVerifier.ownsCurrentSession("BYEDPI", null, null))
        assertFalse(DesktopEngineSessionVerifier.ownsCurrentSession("BYEDPI", "warp", null))
        assertFalse(DesktopEngineSessionVerifier.ownsCurrentSession("SINGBOX", null, null))
    }

    @Test
    fun `verification stops when fake policy callback fails and reports engine callback result`() {
        val calls = mutableListOf<String>()

        val policyRejected = DesktopEngineSessionVerifier.markVerified(
            attemptedEngineId = "FPTN",
            activePolicyEngineId = "fptn",
            expectedPolicyEngineId = "fptn",
            markPolicyRuntime = {
                calls += "policy"
                false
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
        assertFalse(policyRejected)
        assertEquals(listOf("policy"), calls)

        calls.clear()
        val engineRejected = DesktopEngineSessionVerifier.markVerified(
            attemptedEngineId = "fptn",
            activePolicyEngineId = "fptn",
            expectedPolicyEngineId = "fptn",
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
                false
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
        assertFalse(engineRejected)
        assertEquals(listOf("policy", "fptn"), calls)
    }

    @Test
    fun `active owner cleanup delegates to fake callback and preserves its result`() = runBlocking {
        var calls = 0

        val disconnected = DesktopEngineSessionVerifier.disconnectIfCurrentOwner(
            attemptedEngineId = "WARP",
            activePolicyEngineId = "WARP",
            expectedPolicyEngineId = "warp",
        ) {
            calls++
            false
        }

        assertFalse(disconnected)
        assertEquals(1, calls)
    }
}
