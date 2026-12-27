package ru.ozero.singboxsubscription

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SubscriptionDiagnosticPrivacyTest {
    @Test
    fun `diagnostics preserve known transport names and aliases after normalization`() {
        val transports = listOf(
            "tcp", "raw", "ws", "websocket", "http", "h2", "grpc", "httpupgrade",
            "splithttp", "xhttp", "quic", "kcp", "mkcp",
        )
        for (transport in transports) {
            assertEquals(transport, subscriptionTransportDiagnosticLabel(transport))
            assertEquals(transport, subscriptionTransportDiagnosticLabel(transport.uppercase()))
            assertEquals(transport, subscriptionTransportDiagnosticLabel(" ${transport.uppercase()} "))
        }
    }

    @Test
    fun `diagnostics never echo arbitrary input even after a known transport prefix`() {
        assertEquals("none", subscriptionTransportDiagnosticLabel(""))
        assertEquals("none", subscriptionTransportDiagnosticLabel(" \t "))
        assertEquals("other", subscriptionTransportDiagnosticLabel("ws?host=private.example"))
        assertEquals("other", subscriptionTransportDiagnosticLabel("example-sensitive-value"))
        assertEquals("other", subscriptionTransportDiagnosticLabel("https://example.invalid/path?token=value"))
    }
}
