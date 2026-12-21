package ru.ozero.desktop.engines.warp

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopWarpEgressPublicationTest {
    @Test
    fun `partial IPv4 route cannot become an egress target when IPv6 is disabled`() {
        val parsed = DesktopWarpProfile.parse(
            """
            [Interface]
            PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            Address = 10.64.0.2/32, fd00::2/128
            DNS = 1.1.1.1

            [Peer]
            PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            AllowedIPs = 0.0.0.0/1, ::/0
            Endpoint = 198.51.100.1:2408
            """.trimIndent(),
        ) as DesktopWarpProfileResult.Parsed
        for (ipv6Enabled in listOf(false, true)) {
            val closes = AtomicInteger()
            val connection = DesktopWarpConnection(
                egressStartupOutcomeProvider = { _, _ ->
                    DesktopWarpConnection.StartupOutcome.Started(
                        session = AutoCloseable { closes.incrementAndGet() },
                        interfaceName = "ozero-test",
                        upstreamHosts = listOf("198.51.100.1"),
                    )
                },
            )
            connection.use {
                val outcome = it.connectEgressOnly(parsed.profile, "Egress", ipv6Enabled = ipv6Enabled)
                    .get(5, TimeUnit.SECONDS)
                if (ipv6Enabled) {
                    assertEquals(DesktopWarpConnection.StartupAttemptResult.Active, outcome)
                    assertEquals(listOf("fd00::2/128"), it.egressTarget()?.addresses)
                    assertTrue(it.snapshot().sessionPresent)
                    assertEquals(0, closes.get())
                } else {
                    assertEquals(DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete, outcome)
                    assertNull(it.egressTarget())
                    assertEquals(DesktopWarpConnection.State.STOPPED, it.snapshot().state)
                    assertFalse(it.snapshot().sessionPresent)
                    assertEquals(1, closes.get())
                }
            }
            assertEquals(1, closes.get())
        }
    }
}
