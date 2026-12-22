package ru.ozero.desktop

import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import ru.ozero.desktop.vpn.windows.service.DefinitiveWindowsBrokerStopRejection

class DesktopWarpSmokeCleanupOwnershipTest {
    @Test
    fun `reporter failure cannot prevent definitive stop retry`() {
        val closes = AtomicInteger()
        val stages = mutableListOf<String>()
        val connection = connection {
            if (closes.incrementAndGet() == 1) {
                throw IllegalStateException(DefinitiveWindowsBrokerStopRejection())
            }
        }
        try {
            DesktopWarpPackageSmoke.verifyInstalledWindowsRuntime(profile(), { stage ->
                stages += stage
                if ("cleanup-attempt-2" in stage) error("reporter failed")
            }, connection)
            assertEquals(2, closes.get())
            assertTrue("package:warp-installed-cleanup-attempt-2-succeeded" in stages)
            assertEquals("package:warp-installed-cleanup-verified", stages.last())
            assertFalse(connection.snapshot().sessionPresent)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `uncertain stop retains ownership until explicit cleanup`() {
        val closes = AtomicInteger()
        val stages = mutableListOf<String>()
        val connection = connection {
            if (closes.incrementAndGet() == 1) throw IOException("unknown stop status")
        }
        try {
            assertThrows(IllegalStateException::class.java) {
                DesktopWarpPackageSmoke.verifyInstalledWindowsRuntime(profile(), { stages += it }, connection)
            }
            assertEquals(1, closes.get())
            assertTrue(connection.snapshot().sessionPresent)
            assertFalse(stages.any { "cleanup-attempt-2" in it })
            assertTrue("package:warp-installed-cleanup-verified" !in stages)
        } finally {
            assertTrue(connection.stopAndClose())
        }
        assertEquals(2, closes.get())
        assertFalse(connection.snapshot().sessionPresent)
    }

    private fun connection(close: () -> Unit) = DesktopWarpConnection(
        egressStartupOutcomeProvider = { _, _ ->
            DesktopWarpConnection.StartupOutcome.Started(
                AutoCloseable(close),
                "ozeroWarp1",
                listOf("198.51.100.1"),
            )
        },
    )

    private fun profile(): DesktopWarpProfile {
        val parsed = DesktopWarpProfile.parse(
            """
            [Interface]
            PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            Address = 10.64.0.2/32
            DNS = 1.1.1.1

            [Peer]
            PublicKey = bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo=
            AllowedIPs = 0.0.0.0/0
            Endpoint = 198.51.100.1:2408
            """.trimIndent(),
        )
        check(parsed is DesktopWarpProfileResult.Parsed)
        return parsed.profile
    }
}
