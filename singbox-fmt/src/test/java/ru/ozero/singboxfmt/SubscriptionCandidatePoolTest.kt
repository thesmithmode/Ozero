package ru.ozero.singboxfmt

import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

class SubscriptionCandidatePoolTest {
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
