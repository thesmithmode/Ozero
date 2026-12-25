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
            "MASQUE" to "masque",
            "GFVPN" to "gfvpn",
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
    fun `verification dispatches only callbacks owned by each attempted engine`() {
        val cases = listOf(
            Triple("WARP", "warp", listOf("policy", "warp")),
            Triple("WARP", null, listOf("warp")),
            Triple("FPTN", "fptn", listOf("policy", "fptn")),
            Triple("URNETWORK", "urnetwork", listOf("policy", "urnetwork")),
            Triple("SINGBOX", "singbox", listOf("policy")),
            Triple("OPERA", "opera", listOf("policy")),
            Triple("MASQUE", "masque", listOf("policy")),
            Triple("GFVPN", "gfvpn", listOf("policy")),
            Triple("BYEDPI", "byedpi-singbox", listOf("policy")),
            Triple("BYEDPI", null, listOf("byedpi")),
        )

        cases.forEach { (engineId, policyId, expectedCallbacks) ->
            val calls = mutableListOf<String>()
            val verified = DesktopEngineSessionVerifier.markVerified(
                attemptedEngineId = engineId.lowercase(),
                activePolicyEngineId = policyId,
                expectedPolicyEngineId = policyId,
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

            assertTrue(verified, "Expected $engineId to verify")
            assertEquals(expectedCallbacks, calls, "Unexpected callbacks for $engineId")
        }
    }

    @Test
    fun `failed per-engine verification returns false after matching owner`() {
        val cases = listOf(
            Triple("WARP", "warp", listOf("policy", "warp")),
            Triple("WARP", null, listOf("warp")),
            Triple("URNETWORK", "urnetwork", listOf("policy", "urnetwork")),
            Triple("BYEDPI", null, listOf("byedpi")),
        )

        cases.forEach { (engineId, policyId, expectedCalls) ->
            val calls = mutableListOf<String>()
            val verified = DesktopEngineSessionVerifier.markVerified(
                attemptedEngineId = engineId,
                activePolicyEngineId = policyId,
                expectedPolicyEngineId = policyId,
                markPolicyRuntime = {
                    calls += "policy"
                    true
                },
                markWarp = {
                    calls += "warp"
                    engineId != "WARP"
                },
                markFptn = {
                    calls += "fptn"
                    true
                },
                markByeDpi = {
                    calls += "byedpi"
                    false
                },
                markUrNetwork = {
                    calls += "urnetwork"
                    engineId != "URNETWORK"
                },
            )

            assertFalse(verified, "Expected $engineId verification callback to reject")
            assertEquals(expectedCalls, calls)
        }
    }

    @Test
    fun `standalone Windows WARP never verifies or disconnects a replacement policy session`() = runBlocking {
        val verifier = DesktopEngineSessionVerifier
        assertTrue(verifier.ownsCurrentSession("WARP", null, null))
        assertFalse(verifier.disconnectIfCurrentOwner("WARP", null, null) { false })

        val unexpected: () -> Boolean = { error("Standalone WARP must leave the replacement session alone") }
        for (owner in listOf("masque", "warp")) {
            assertFalse(verifier.ownsCurrentSession("WARP", owner, null))
            assertFalse(
                verifier.markVerified(
                    attemptedEngineId = "WARP",
                    activePolicyEngineId = owner,
                    expectedPolicyEngineId = null,
                    markPolicyRuntime = unexpected,
                    markWarp = unexpected,
                    markFptn = unexpected,
                    markByeDpi = unexpected,
                    markUrNetwork = unexpected,
                ),
            )
            assertTrue(verifier.disconnectIfCurrentOwner("WARP", owner, null) { unexpected() })
        }
    }

    @Test
    fun `gfVPN cleanup owns its policy session and leaves a replacement alone`() = runBlocking {
        val expected = DesktopEngineSessionVerifier.policyEngineIdForAttempt("GFVPN")
        var calls = 0
        assertTrue(
            DesktopEngineSessionVerifier.disconnectIfCurrentOwner("GFVPN", "gfvpn", expected) {
                calls++
                true
            },
        )
        assertTrue(
            DesktopEngineSessionVerifier.disconnectIfCurrentOwner("GFVPN", "masque", expected) {
                calls++
                false
            },
        )
        assertEquals(1, calls)
        assertFalse(DesktopEngineSessionVerifier.ownsCurrentSession("GFVPN", null, expected))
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
