package ru.ozero.singboxsubscription

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SubscriptionCandidateProbeStateTest {
    @Test
    fun `imported candidate list does not create probe results`() {
        val body = "vless://00000000-0000-4000-8000-000000000000@node.example:443" +
            "?type=tcp&security=none#Available"
        val profiles = SubscriptionProfilePreparation(FakeProxyProfileDao()) {}.parseProfiles(1L, body, emptyList())

        assertEquals(1, profiles.size)
        assertEquals(-1, profiles.single().latencyMs)
        assertNull(profiles.single().probeError)
        assertEquals(0L, profiles.single().lastProbeAt)
    }
}
