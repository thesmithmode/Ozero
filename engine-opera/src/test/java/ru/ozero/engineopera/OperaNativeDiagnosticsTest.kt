package ru.ozero.engineopera

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class OperaNativeDiagnosticsTest {
    @Test
    fun `native startup failures are reduced to safe categories`() {
        assertEquals(
            "api bootstrap failed",
            OperaNativeDiagnostics.category("CRITICAL All API proxy candidates failed: credentials omitted"),
        )
        assertEquals(
            "listener startup failed",
            OperaNativeDiagnostics.category("CRITICAL Failed to start: bind 127.0.0.1"),
        )
        assertEquals(
            "bundled CA rejected",
            OperaNativeDiagnostics.category("CRITICAL Unable to parse bundled certificate: private details"),
        )
        assertNull(OperaNativeDiagnostics.category("CRITICAL proxy connected"))
        assertNull(OperaNativeDiagnostics.category("warning Failed to start: ignored without critical prefix"))
    }
}
