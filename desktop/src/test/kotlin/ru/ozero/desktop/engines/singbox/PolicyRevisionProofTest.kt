package ru.ozero.desktop.engines.singbox

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PolicyRevisionProofTest {
    @Test
    fun `unreadable revisions invalidate captured evidence and can recover`() {
        var fail = false
        val proof = PolicyRevisionProof(listOf({ if (fail) error("unavailable") else "revision" }), true)
        val initial = proof.revisions()
        proof.capture(initial)
        proof.started = true
        assertTrue(proof.startupCurrent(initial))
        assertFalse(proof.claimable(0, initial))

        fail = true
        val unavailable = proof.revisions()
        assertEquals(listOf<String?>(null), unavailable)
        assertFalse(proof.matches(unavailable))
        assertFalse(proof.claimable(0, unavailable))
        fail = false
        assertTrue(proof.claimable(0, proof.revisions()))
        proof.capture(proof.revisions())
        assertTrue(proof.matches(proof.revisions()))
    }

    @Test
    fun `recheck requires complete started evidence and expires its retry window`() {
        val revisions = listOf("new")
        val reader: () -> String? = { "new" }
        val incomplete = PolicyRevisionProof(listOf(reader), false)
        incomplete.started = true
        assertFalse(incomplete.startupCurrent(revisions))
        assertFalse(incomplete.claimable(0, revisions))
        val empty = PolicyRevisionProof(emptyList(), true)
        empty.started = true
        assertTrue(empty.startupCurrent(emptyList()))
        assertFalse(empty.claimable(0, emptyList()))

        val proof = PolicyRevisionProof(listOf(reader), true)
        assertFalse(proof.claimable(0, revisions))
        proof.started = true
        repeat(3) { index ->
            assertTrue(proof.claimable(index.toLong(), revisions))
            proof.claim(index.toLong())
        }
        assertFalse(proof.claimable(3, revisions))
        assertTrue(proof.claimable(60_000_000_002L, revisions))
    }
}
