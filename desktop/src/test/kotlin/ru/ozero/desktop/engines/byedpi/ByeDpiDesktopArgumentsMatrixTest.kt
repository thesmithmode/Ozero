package ru.ozero.desktop.engines.byedpi

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ByeDpiDesktopArgumentsMatrixTest {
    @Test
    fun `accepts integer bounds and rejects values just outside each range`() {
        val accepted = listOf(
            "-e -128", "-e 255", "-a 0", "-a 2147483647", "-b 1", "-c 2147483647",
            "-g 0", "-g 2147483647", "-m 0", "-u 2147483647", "-t 1", "-t 2147483647",
        )
        accepted.forEach { command -> assertEquals(command.split(' '), ByeDpiDesktopArguments.parse(command), command) }

        listOf(
            "-e -129", "-e 256", "-e 2147483648", "-e 999999999999999999999",
            "-a -1", "-a 2147483648", "-b 0", "-b -1", "-c 0", "-g -1", "-m -1", "-u -1",
            "-t 0", "-t -1", "-t 2147483648",
        ).forEach { command -> assertNull(ByeDpiDesktopArguments.parse(command), command) }
    }

    @Test
    fun `long option aliases accept separated and equals values`() {
        val cases = mapOf(
            "--udp-fake=2" to listOf("--udp-fake=2"),
            "--buf-size 4096" to listOf("--buf-size", "4096"),
            "--max-conn=10" to listOf("--max-conn=10"),
            "--fake-sni example.org" to listOf("--fake-sni", "example.org"),
            "--proto th,ui" to listOf("--proto", "th,ui"),
            "--mod-http=hdr" to listOf("--mod-http=hdr"),
            "--auto trs" to listOf("--auto", "trs"),
            "--pf 80-443" to listOf("--pf", "80-443"),
        )
        cases.forEach { (command, expected) ->
            assertEquals(expected, ByeDpiDesktopArguments.parse(command), command)
        }
    }

    @Test
    fun `rejects empty attached values and invalid character classes`() {
        listOf(
            "--ttl=", "-t", "--proto=", "--auto=", "--mod-http=", "-n", "-n .example.org",
            "-n example.org.", "-n a..b", "-n ${"a".repeat(64)}.org", "-n ${"a".repeat(254)}",
            "-K ,", "-K thx", "-M hdx", "-A t r", "-Q R", "-L 00", "-L 4", "-R 3--2",
            "-V 80-443-80", "-H:", "-j:", "-l:", "-H:host_name", "-j:bad@address", "-l:hello\u007f",
        ).forEach { command -> assertNull(ByeDpiDesktopArguments.parse(command), command) }
    }

    @Test
    fun `preserves accepted whitespace boundaries without shell tokenization`() {
        assertEquals(listOf("-N", "-X", "-U"), ByeDpiDesktopArguments.parse("  -N   -X   -U  "))
        assertNull(ByeDpiDesktopArguments.parse("-N\t-X"))
        assertNull(ByeDpiDesktopArguments.parse("-N; -X"))
        assertNull(ByeDpiDesktopArguments.parse("-N #comment"))
        assertNull(ByeDpiDesktopArguments.parse(""))
        assertNull(ByeDpiDesktopArguments.parse("   "))
    }

    @Test
    fun `accepts exact command and token count limits`() {
        val maxLength = "-l:" + "a".repeat(16_381)
        assertEquals(listOf(maxLength), ByeDpiDesktopArguments.parse(maxLength))
        assertNull(ByeDpiDesktopArguments.parse("-l:" + "a".repeat(16_382)))

        val maxTokens = List(256) { "-N" }.joinToString(" ")
        assertEquals(List(256) { "-N" }, ByeDpiDesktopArguments.parse(maxTokens))
    }
}
