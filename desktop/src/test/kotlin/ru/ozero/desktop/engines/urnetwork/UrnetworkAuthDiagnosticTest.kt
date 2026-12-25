package ru.ozero.desktop.engines.urnetwork

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

class UrnetworkAuthDiagnosticTest {
    @Test
    fun `SDK failures expose only the operation category and status`() {
        val secret = "PRIVATE_BODY_TOKEN"
        val cases = listOf(
            "400 Bad Request $secret" to "category=http status=400",
            "lookup private.example: no such host $secret" to "category=dns",
            "TLS certificate error $secret" to "category=tls",
            "deadline exceeded $secret" to "category=timeout",
            "connection refused $secret" to "category=unavailable",
        )
        UrnetworkAuthAction.entries.forEach { action ->
            cases.forEach { (raw, expected) ->
                val safe = classifyUrnetworkAuthFailure(action, raw).safeMessage()
                assertEquals("URnetwork auth: action=${action.name.lowercase()} $expected", safe)
                assertFalse(safe.contains(secret))
                assertFalse(safe.contains("private.example"))
            }
        }
    }
}
