package ru.ozero.enginebyedpi

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.enginescore.settings.ByeDpiUiSettings.DesyncMethod

class ByeDpiFakeSniValidationMatrixTest {
    @Test
    fun `accepts DNS hostnames at the maximum total length and label length`() {
        val longest = listOf("a".repeat(63), "b".repeat(63), "c".repeat(63), "d".repeat(61)).joinToString(".")
        val longestLabel = "a".repeat(63) + ".example"

        assertEquals(253, longest.length)
        assertIncludesFakeSni(longest)
        assertIncludesFakeSni(longestLabel)
        assertIncludesFakeSni("A0-z9.Example")
    }

    @Test
    fun `rejects invalid DNS label structures and overlong names`() {
        val invalidNames = listOf(
            "",
            "single-label",
            ".example.com",
            "example.com.",
            "example..com",
            "example.-com",
            "example.com-",
            "-example.com",
            "example-.com",
            "a".repeat(64) + ".example",
            listOf("a".repeat(63), "b".repeat(63), "c".repeat(63), "d".repeat(62)).joinToString("."),
            "example_name.com",
            "example.com/path",
            "example.com:443",
            "example .com",
        )

        invalidNames.forEach { name ->
            assertOmittedFakeSni(name)
        }
    }

    @Test
    fun `trims outer whitespace but rejects whitespace retained inside hostname`() {
        assertIncludesFakeSni("  front.example.com\t\n")
        assertOmittedFakeSni("front. example.com")
        assertOmittedFakeSni("front\t.example.com")
    }

    @Test
    fun `fake SNI option only appears for fake desync method`() {
        val args = ByeDpiUiArgsBuilder.buildArgsOnly(
            ByeDpiUiSettings.DEFAULT.copy(
                desyncMethod = DesyncMethod.SPLIT,
                splitPosition = 3,
                fakeSni = "front.example.com",
            ),
        )

        assertTrue(args.none { it.startsWith("-n") })
    }

    private fun assertIncludesFakeSni(value: String) {
        assertTrue("-n${value.trim()}" in buildArgs(value), "Expected accepted SNI: $value")
    }

    private fun assertOmittedFakeSni(value: String) {
        assertTrue(buildArgs(value).none { it.startsWith("-n") }, "Expected rejected SNI: $value")
    }

    private fun buildArgs(value: String): List<String> = ByeDpiUiArgsBuilder.buildArgsOnly(
        ByeDpiUiSettings.DEFAULT.copy(desyncMethod = DesyncMethod.FAKE, fakeSni = value),
    )
}
