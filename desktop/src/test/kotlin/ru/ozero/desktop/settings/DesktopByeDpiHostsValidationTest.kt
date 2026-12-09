package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class DesktopByeDpiHostsValidationTest {
    @Test
    fun trimsAndDeduplicatesValidHostsWithoutChangingFirstOccurrenceOrder() {
        assertEquals(
            listOf("Example.com", "cdn.example.com", "edge.example.net"),
            DesktopByeDpiSettings.validateHosts(
                listOf(" Example.com ", "cdn.example.com", "Example.com", "edge.example.net "),
            ),
        )
    }

    @Test
    fun acceptsEmptyListAndMaximumNumberOfUniqueHosts() {
        assertEquals(emptyList<String>(), DesktopByeDpiSettings.validateHosts(emptyList()))

        val hosts = List(DesktopByeDpiSettings.MAX_HOSTS) { "host$it.example" }

        assertEquals(hosts, DesktopByeDpiSettings.validateHosts(hosts))
    }

    @Test
    fun rejectsMoreThanMaximumNumberOfHostsBeforeValidatingEntries() {
        val tooManyHosts = List(DesktopByeDpiSettings.MAX_HOSTS + 1) { "host$it.example" }

        assertThrows(IllegalArgumentException::class.java) {
            DesktopByeDpiSettings.validateHosts(tooManyHosts)
        }
    }

    @Test
    fun acceptsHostnameAtMaximumTotalLength() {
        val longestValidHost = listOf("a".repeat(63), "b".repeat(63), "c".repeat(63), "d".repeat(61))
            .joinToString(".")

        assertEquals(253, longestValidHost.length)
        assertEquals(listOf(longestValidHost), DesktopByeDpiSettings.validateHosts(listOf(longestValidHost)))
    }

    @Test
    fun rejectsInvalidHostnameBoundariesAndCharacters() {
        val invalidHosts = listOf(
            "",
            " ",
            ".example.com",
            "example.com.",
            "example..com",
            "a".repeat(254),
            "a".repeat(64) + ".example",
            "-example.com",
            "example-.com",
            "example_name.com",
            "example/host",
            "exämple.com",
        )

        invalidHosts.forEach { host ->
            assertThrows(
                IllegalArgumentException::class.java,
                {
                    DesktopByeDpiSettings.validateHosts(listOf(host))
                },
                "Expected invalid host '$host' to be rejected",
            )
        }
    }
}
