package ru.ozero.desktop.engines.tgwss

import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class TelegramWssOwnedResourcesTest {
    @Test
    fun `failed proxy close keeps underlay alive until retry`() {
        val events = mutableListOf<String>()
        val failure = IOException("proxy busy")
        var attempts = 0
        val owned = TelegramWssOwnedResources().apply {
            proxy = AutoCloseable {
                events += "proxy"
                if (++attempts == 1) throw failure
            }
            underlay = AutoCloseable { events += "underlay" }
        }

        assertSame(failure, assertThrows(IOException::class.java) { owned.close() })
        assertEquals(listOf("proxy"), events)
        owned.close()
        owned.close()
        assertEquals(listOf("proxy", "proxy", "underlay"), events)
    }

    @Test
    fun `failed underlay close retries only the underlay`() {
        val events = mutableListOf<String>()
        val failure = IOException("underlay busy")
        var attempts = 0
        val owned = TelegramWssOwnedResources().apply {
            proxy = AutoCloseable { events += "proxy" }
            underlay = AutoCloseable {
                events += "underlay"
                if (++attempts == 1) throw failure
            }
        }

        assertSame(failure, assertThrows(IOException::class.java) { owned.close() })
        owned.close()
        owned.close()
        assertEquals(listOf("proxy", "underlay", "underlay"), events)
    }
}
