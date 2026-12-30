package ru.ozero.singboxfmt

import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

class SubscriptionCandidatePoolTest {
    @Test
    fun `cap reserves priority keys while preserving provider order`() {
        val profiles = listOf("a", "b", "c", "d", "saved1", "saved2")
        assertEquals(
            listOf("a", "b", "saved1", "saved2"),
            capSubscriptionCandidates(profiles, 4, setOf("saved1", "saved2", "missing")) { it },
        )
    }

    @Test
    fun `confirmation accepts the same complete snapshot or an explicit expiration`() {
        val first = listOf("a", "b")
        assertTrue(isSubscriptionConfirmationAccepted(first, listOf("a", "b"), false, false))
        assertFalse(isSubscriptionConfirmationAccepted(first, listOf("a"), false, false))
        assertFalse(isSubscriptionConfirmationAccepted(first, listOf("b", "a"), false, false))
        assertFalse(isSubscriptionConfirmationAccepted(first, first, true, false))
        assertTrue(isSubscriptionConfirmationAccepted(first, listOf("a"), false, true))
        assertTrue(isSubscriptionExpired(1, 2_000))
        assertFalse(isSubscriptionExpired(0, 2_000))
        assertFalse(isSubscriptionExpired(3, 2_000))
    }

    @Test
    fun `any known reduction requires confirmation`() {
        val previous = listOf("a", "b", "c", "d")
        assertTrue(requiresSubscriptionConfirmation(previous, listOf("a", "b"), false))
        assertFalse(requiresSubscriptionConfirmation(previous, listOf("a", "b"), true))
        assertFalse(requiresSubscriptionConfirmation(previous, listOf("a", "b", "c", "d"), false))
        assertTrue(requiresSubscriptionConfirmation(previous, listOf("a", "c"), false))
        assertTrue(requiresSubscriptionConfirmation(previous, listOf("b", "a"), false))
        assertTrue(requiresSubscriptionConfirmation(previous, listOf("a", "x"), false))
        assertFalse(requiresSubscriptionConfirmation(previous, emptyList(), false))
        assertFalse(requiresSubscriptionConfirmation(previous, listOf("a", "b"), false, expired = true))
    }

    @Test
    fun `deduplicates in order and finds cached candidates beyond the limit`() {
        val converted = mutableListOf<String>()
        val result = collectSubscriptionCandidates(
            listOf("a", "a", "b", "c", "saved", "later"),
            2,
            setOf("saved"),
        ) {
            converted.add(it)
            it to it
        }
        assertEquals(listOf("a", "b", "saved"), result.candidates)
        assertTrue(result.truncated)
        assertEquals(listOf("a", "a", "b", "c", "saved"), converted)
    }

    @Test
    fun `rejects zero limit before converting inputs`() {
        var converted = false
        assertFailsWith<IllegalArgumentException> {
            collectSubscriptionCandidates(listOf("a"), 0) {
                converted = true
                it to it
            }
        }
        assertFalse(converted)
    }

    @Test
    fun `skips unsupported inputs and duplicates without truncating at exact limit`() {
        val result = collectSubscriptionCandidates(listOf("invalid", "a", "a", "b", "invalid"), 2) {
            if (it == "invalid") null else it to it
        }
        assertEquals(listOf("a", "b"), result.candidates)
        assertFalse(result.truncated)
    }

    @Test
    fun `does not restore a cached key missing from the response`() {
        val result = collectSubscriptionCandidates(listOf("a", "b", "c"), 2, setOf("missing")) { it to it }
        assertEquals(listOf("a", "b"), result.candidates)
        assertTrue(result.truncated)
    }

    @Test
    fun `stops after the first extra candidate when no cached keys remain`() {
        val converted = mutableListOf<String>()
        val result = collectSubscriptionCandidates(listOf("a", "b", "c", "d"), 2) {
            converted.add(it)
            it to it
        }
        assertEquals(listOf("a", "b"), result.candidates)
        assertTrue(result.truncated)
        assertEquals(listOf("a", "b", "c"), converted)
    }
}
