package ru.ozero.desktop.engines.byedpi

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ByeDpiDesktopArgumentsValueShapeTest {
    @Test
    fun `accepts fake SNI hosts built from every allowed label character`() {
        val host = "a-Z9.b" + "x".repeat(61) + "y.Example-1.org"

        assertEquals(listOf("-n", host), ByeDpiDesktopArguments.parse("-n $host"))
        assertEquals(listOf("--fake-sni=A.b"), ByeDpiDesktopArguments.parse("--fake-sni=A.b"))
    }

    @Test
    fun `rejects fake SNI hosts with malformed labels or lengths`() {
        listOf(
            ".example.org",
            "example.org.",
            "exa..mple.org",
            "-example.org",
            "example-.org",
            "exa_mple.org",
            "exa*mple.org",
            "пример.рф",
            "x".repeat(64) + ".org",
            List(64) { "abc" }.joinToString("."),
        ).forEach { host -> assertNull(ByeDpiDesktopArguments.parse("-n $host"), host) }
    }

    @Test
    fun `accepts visible ascii inline fake data and rejects other shapes`() {
        assertEquals(listOf("-l", ":GET/\"x\"~!"), ByeDpiDesktopArguments.parse("-l :GET/\"x\"~!"))
        listOf("GET", ":", ":é", ":\u00a0x").forEach { value ->
            assertNull(ByeDpiDesktopArguments.parse("--fake-data $value"), value)
        }
    }

    @Test
    fun `accepts only single digit auto modes from zero to three`() {
        listOf("0", "3").forEach { mode ->
            assertEquals(listOf("-L", mode), ByeDpiDesktopArguments.parse("-L $mode"), mode)
        }
        listOf("4", "00", "a", "/").forEach { mode ->
            assertNull(ByeDpiDesktopArguments.parse("--auto-mode $mode"), mode)
        }
    }

    @Test
    fun `validates comma separated auto event groups`() {
        assertEquals(listOf("-A", "t,rs,"), ByeDpiDesktopArguments.parse("-A t,rs,"))
        listOf(",t", "t,,r", "tx", "--auto=").forEach { value ->
            val command = if (value.startsWith("--")) value else "--auto $value"
            assertNull(ByeDpiDesktopArguments.parse(command), command)
        }
    }
}
