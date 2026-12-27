package ru.ozero.singboxsubscription

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SubscriptionDiagnosticPrivacyTest {
    @Test
    fun `transport diagnostics retain known types but never echo arbitrary input`() {
        assertEquals("ws", subscriptionTransportDiagnosticLabel("WS"))
        assertEquals("grpc", subscriptionTransportDiagnosticLabel("grpc"))
        assertEquals("none", subscriptionTransportDiagnosticLabel(""))
        assertEquals("other", subscriptionTransportDiagnosticLabel("example-sensitive-value"))
        assertEquals("other", subscriptionTransportDiagnosticLabel("https://example.invalid/path?token=value"))
    }
}
