package ru.ozero.singboxsubscription

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class SubscriptionMetadataTest {
    @Test
    fun `stored refresh codes are preserved only if publicly recognized`() {
        val known = listOf(
            "tls_certificate", "timeout", "dns", "http", "no_profiles", "body_too_large",
            "invalid_url", "network", "unknown",
        )
        for (code in known) {
            assertEquals(code, SubscriptionRefreshErrorCode.safeCode(code))
        }
        for (raw in listOf(null, "", "DNS", " http ", "https://private.example/sub")) {
            assertEquals("unknown", SubscriptionRefreshErrorCode.safeCode(raw))
        }
    }
}
