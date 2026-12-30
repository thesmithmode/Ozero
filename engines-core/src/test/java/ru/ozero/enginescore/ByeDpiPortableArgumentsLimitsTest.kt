package ru.ozero.enginescore

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ByeDpiPortableArgumentsLimitsTest {
    @Test
    fun `saved command enforces token count and command length boundaries`() {
        val maxTokens = List(256) { "-N" }
        assertEquals(maxTokens, ByeDpiPortableArguments.parseSavedCommand(maxTokens.joinToString(" ")))
        assertNull(ByeDpiPortableArguments.parseSavedCommand((maxTokens + "-N").joinToString(" ")))
        val maxLength = "-s" + "1".repeat(16_382)
        assertEquals(listOf(maxLength), ByeDpiPortableArguments.parseSavedCommand(maxLength))
        assertNull(ByeDpiPortableArguments.parseSavedCommand(maxLength + "1"))
    }

    @Test
    fun `saved command rejects control characters and missing or unexpected values`() {
        listOf("-s2\n-N", "-s2\t-N", "-s", "--split", "--no-domain=value", "-Nextra", "--unknown")
            .forEach { command -> assertNull(ByeDpiPortableArguments.parseSavedCommand(command), command) }
        assertEquals(listOf("-s", "2", "--no-domain"), ByeDpiPortableArguments.parseSavedCommand("-s 2 --no-domain"))
    }
}
