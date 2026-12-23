package ru.ozero.desktop.engines.tgwss

import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TelegramWarpLeaseCleanupTest {
    @Test
    fun `a failed WARP lease remains owned until cleanup succeeds`() {
        val parsed = DesktopWarpProfile.parse(
            """
            [Interface]
            PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            Address = 10.64.0.2/32, fd00::2/128
            DNS = 1.1.1.1
            [Peer]
            PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            AllowedIPs = 0.0.0.0/0, ::/0
            Endpoint = 198.51.100.1:2408
            """.trimIndent(),
        ) as DesktopWarpProfileResult.Parsed
        var allowCleanup = false
        var cleanupCalls = 0
        val lease = AutoCloseable {
            cleanupCalls++
            check(allowCleanup) { "Lease is still in use" }
        }
        DesktopWarpConnection(
            egressStartupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Failed(IllegalStateException("Start failed"), lease)
            },
        ).use { warp ->
            val proxy = object : TelegramWssRuntime.Proxy {
                override fun start(config: String): ProxyEngineSession = error("Unexpected proxy startup")
                override fun close() = error("Unexpected proxy cleanup")
            }
            val runtime = TelegramWssRuntime(TelegramWssRuntime.WarpEgress(warp), proxy)
            try {
                assertEquals(
                    TelegramWssRuntime.Result.Failed(false),
                    runtime.start(parsed.profile, "test", false, false).get(5, TimeUnit.SECONDS),
                )
                assertTrue(cleanupCalls > 0)
                assertFalse(runtime.stop().get(5, TimeUnit.SECONDS))
                val previousCalls = cleanupCalls
                allowCleanup = true
                assertTrue(runtime.stop().get(5, TimeUnit.SECONDS))
                assertEquals(previousCalls + 1, cleanupCalls)
                assertEquals(TelegramWssRuntime.State.STOPPED, runtime.state)
            } finally {
                allowCleanup = true
                assertTrue(runtime.stopAndClose())
            }
        }
    }
}
