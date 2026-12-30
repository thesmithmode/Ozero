package ru.ozero.enginescore

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

abstract class ByeDpiPortableArgumentsTest {
    protected abstract fun parse(command: String): List<String>?

    @Test
    fun `parses supported flags separated values and attached values`() {
        assertEquals(
            listOf("-N", "--no-ipv6", "-s2+h", "--ttl=64", "-n", "example.com"),
            parse("-N --no-ipv6 -s2+h --ttl=64 -n example.com"),
        )
    }

    @Test
    fun `accepts valid option value formats`() {
        assertEquals(
            listOf(
                "-e", "-128", "-a0", "-b1", "-d1:2:3", "-K", "th,", "-Mhdr", "-A", "trs",
                "-R1-3", "-V80-443", "-L", "3", "-Q", "r", "-n", "example.com",
                "-l:abc", "-H:example.com", "-j:1.2.3.4/24",
            ),
            parse(
                "-e -128 -a0 -b1 -d1:2:3 -K th, -Mhdr -A trs -R1-3 -V80-443 -L 3 " +
                    "-Q r -n example.com -l:abc -H:example.com -j:1.2.3.4/24",
            ),
        )
    }

    @Test
    fun `rejects unsupported syntax shell text malformed values and missing values`() {
        listOf(
            "--daemon",
            "-Z",
            "; echo unsafe",
            "--ttl=64;echo",
            "-t 0",
            "-e 256",
            "-n -bad.example",
            "-n bad..example",
            "-s 1:2",
            "-l file.dat",
            "-K thx",
            "-M h?",
            "-A xyz",
            "-Q x",
            "-L 4",
            "-H:bad_host",
            "-j:bad@value",
            "--ttl",
        ).forEach { command ->
            assertNull(parse(command), command)
        }
    }

    @Test
    fun `rejects control characters and command limits`() {
        assertNull(parse("-N\n-X"))
        assertNull(parse("x".repeat(16_385)))
        assertNull(parse(List(257) { "-N" }.joinToString(" ")))
    }

    @Test
    fun `rejects platform specific options outside linux`() {
        if (!System.getProperty("os.name").orEmpty().contains("Linux", ignoreCase = true)) {
            assertNull(parse("-F"))
            assertNull(parse("--tfo"))
        }
    }
}
