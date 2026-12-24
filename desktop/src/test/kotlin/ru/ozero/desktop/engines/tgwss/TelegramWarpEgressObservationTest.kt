package ru.ozero.desktop.engines.tgwss

import java.util.concurrent.CompletableFuture
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult

class TelegramWarpEgressObservationTest {
    @Test
    fun `verified lease remains live and exit notifies only the subscribed observer`() = runTest {
        val parsed = DesktopWarpProfile.parse(
            """
            [Interface]
            PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            Address = 10.64.0.2/32
            DNS = 1.1.1.1
            [Peer]
            PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            AllowedIPs = 0.0.0.0/0
            Endpoint = 198.51.100.1:2408
            """.trimIndent(),
        ) as DesktopWarpProfileResult.Parsed
        val exit = CompletableFuture<Int>()
        var closes = 0
        val warp = DesktopWarpConnection(
            egressStartupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Started(
                    session = AutoCloseable { closes++ },
                    interfaceName = "ozero-warp0",
                    upstreamHosts = listOf("198.51.100.1"),
                    onExit = exit,
                )
            },
        )
        try {
            val egress = TelegramWssRuntime.WarpEgress(warp, StandardTestDispatcher(testScheduler))
            assertEquals(
                TelegramWssRuntime.LeaseResult.ACTIVE,
                egress.start(parsed.profile, "test", false, false, null),
            )
            var losses = 0
            var removedLosses = 0
            val observer = egress.watchLoss { losses++ }
            val removed = egress.watchLoss { removedLosses++ }
            try {
                removed.close()
                assertTrue(warp.markVerified())
                testScheduler.runCurrent()
                assertEquals(0, losses)
                exit.complete(1)
                testScheduler.runCurrent()
                assertEquals(1, losses)
                assertEquals(0, removedLosses)
            } finally {
                observer.close()
                removed.close()
            }
            egress.close()
            assertEquals(1, closes)
        } finally {
            assertTrue(warp.stopAndClose())
        }
    }
}
