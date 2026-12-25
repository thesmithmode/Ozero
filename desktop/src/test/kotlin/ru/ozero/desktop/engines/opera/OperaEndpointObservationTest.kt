package ru.ozero.desktop.engines.opera

import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

internal class OperaEndpointObservationTest {
    @Test
    fun `only one exact native marker is accepted and repeated selections invalidate ownership`() {
        var invalid = 0
        val observer = OperaEndpointObservation { invalid++ }
        observer.accept("API returned Selected endpoint address: 8.8.8.8:443")
        observer.accept(marker("93.184.216.34:443"))
        assertEquals("93.184.216.34", observer.await(TimeUnit.SECONDS.toNanos(1)))
        observer.accept(marker("8.8.8.8:443"))
        assertEquals(1, invalid)
        assertThrows(IllegalStateException::class.java) { observer.await(TimeUnit.SECONDS.toNanos(1)) }
    }

    @Test
    fun `incomplete malformed or local endpoint selections cannot be granted bypass`() {
        val outcomes = listOf("127.0.0.1:443", "192.168.0.2:443", "host.example:443", "93.184.216.34:65536")
        for (value in outcomes) {
            var invalid = 0
            val observer = OperaEndpointObservation { invalid++ }
            observer.accept(marker(value))
            assertThrows(Exception::class.java) { observer.await(TimeUnit.SECONDS.toNanos(1)) }
            assertEquals(1, invalid)
        }
        val missing = OperaEndpointObservation {}
        missing.finish()
        assertThrows(Exception::class.java) { missing.await(TimeUnit.SECONDS.toNanos(1)) }
    }

    private fun marker(value: String) =
        "MAIN    : 2026/12/24 12:00:00 main.go:1044: INFO     Selected endpoint address: $value"
}
