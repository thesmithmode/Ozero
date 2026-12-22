package ru.ozero.desktop.engines.singbox

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PolicyNetworkProofTest {
    private fun time(seconds: Long) = PolicyTime(seconds * 1_000_000_000L, seconds * 1_000L)

    @Test
    fun `offline retries are delayed and bounded until another change`() {
        val proof = PolicyNetworkProof()
        proof.changed(time(0))
        val first = proof.generation
        assertTrue(proof.claimable(time(0)))
        proof.claim(time(0))
        proof.finish(first, time(0), false)
        assertFalse(proof.claimable(time(1)))
        assertTrue(proof.claimable(time(2)))
        proof.claim(time(2))
        proof.finish(first, time(2), false)
        assertFalse(proof.claimable(time(6)))
        assertTrue(proof.claimable(time(7)))
        proof.claim(time(7))
        proof.finish(first, time(7), false)
        assertFalse(proof.claimable(time(20)))

        proof.changed(time(20))
        assertFalse(proof.claimable(time(20)))
        assertTrue(proof.claimable(time(60)))
        proof.claim(time(60))
        proof.finish(proof.generation, time(60), true)
        assertFalse(proof.claimable(time(61)))
    }

    @Test
    fun `new network generations reject late results and expire during suspend`() {
        val proof = PolicyNetworkProof()
        proof.changed(time(0))
        val old = proof.generation
        proof.claim(time(0))
        proof.changed(time(1))
        proof.finish(old, time(1), true)
        assertFalse(proof.current(old, time(1), true))
        assertTrue(proof.claimable(time(1)))
        proof.claim(time(1))

        val afterSleep = PolicyTime(2_000_000_000L, 28_801_000L)
        assertFalse(proof.current(proof.generation, afterSleep, true))
        assertFalse(proof.claimable(afterSleep))
        proof.changed(afterSleep)
        assertTrue(proof.claimable(afterSleep))
    }

    @Test
    fun `wake detection handles ordinary ticks suspend and clock rollback`() {
        val detector = PolicyWakeDetector()
        assertFalse(detector.observe(time(0)))
        assertFalse(detector.observe(time(1)))
        assertTrue(detector.observe(PolicyTime(2_000_000_000L, 28_800_000L)))
        assertFalse(detector.observe(PolicyTime(3_000_000_000L, 28_801_000L)))
        assertTrue(detector.observe(PolicyTime(4_000_000_000L, 28_800_000L)))
    }
}
