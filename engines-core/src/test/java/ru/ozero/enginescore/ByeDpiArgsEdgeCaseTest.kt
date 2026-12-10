package ru.ozero.enginescore

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ByeDpiArgsEdgeCaseTest {

    @Test
    fun `tokenizer treats all whitespace as separators and preserves token content`() {
        val raw = "\t--split\n1,host\r--fake\u2003value"

        assertEquals(listOf("--split", "1,host", "--fake", "value"), ByeDpiArgs.tokens(raw))
        assertTrue(ByeDpiArgs.validate(raw))
    }

    @Test
    fun `empty whitespace and exact boundaries are valid`() {
        assertEquals(emptyList(), ByeDpiArgs.tokens(" \t\n"))
        assertTrue(ByeDpiArgs.validate("x".repeat(ByeDpiArgs.MAX_LENGTH)))
        assertTrue(ByeDpiArgs.validate((1..ByeDpiArgs.MAX_TOKENS).joinToString(" ") { "x" }))
        assertTrue(ByeDpiArgs.validate(""))
    }

    @Test
    fun `validation rejects just over either independent limit`() {
        val tooLong = "x".repeat(ByeDpiArgs.MAX_LENGTH + 1)
        val tooManyTokens = (1..ByeDpiArgs.MAX_TOKENS + 1).joinToString(" ") { "x" }

        assertFalse(ByeDpiArgs.validate(tooLong))
        assertFalse(ByeDpiArgs.validate(tooManyTokens))
        assertFailsWith<IllegalArgumentException> { ByeDpiArgs.tokens(tooLong) }
        assertFailsWith<IllegalArgumentException> { ByeDpiArgs.tokens(tooManyTokens) }
    }

    @Test
    fun `token limit counts separated runs not whitespace characters`() {
        val exactlyAtLimit = (1..ByeDpiArgs.MAX_TOKENS).joinToString(" \t\n") { "arg$it" }

        assertEquals(ByeDpiArgs.MAX_TOKENS, ByeDpiArgs.tokens(exactlyAtLimit).size)
        assertTrue(ByeDpiArgs.validate(exactlyAtLimit))
    }
}
