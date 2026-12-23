package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import ru.ozero.desktop.vpn.windows.service.DefinitiveWindowsBrokerStopRejection

class DesktopWarpPackageSmokeReportingFailureTest {
    @Test
    fun `cleanup cannot be skipped when its reporter fails`() {
        var closes = 0
        val outcome = DesktopWarpConnection.StartupOutcome.Started(
            AutoCloseable { closes++ },
            "ozeroWarp1",
            listOf("198.51.100.1"),
        )
        val connection = DesktopWarpConnection(egressStartupOutcomeProvider = { _, _ -> outcome })
        DesktopWarpPackageSmoke.verifyInstalledWindowsRuntime(profile(), { stage ->
            if (stage == "package:generated-warp-runtime-stop-started" ||
                stage == "package:warp-installed-cleanup-attempt-1-started"
            ) {
                error("reporter failed")
            }
        }, connection)
        assertEquals(1, closes)
    }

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

    @Test
    fun `reporter failure after installed connection still closes the injected lease`() {
        val reporterFailure = IllegalStateException("reporter failed")
        val stages = mutableListOf<String>()
        var closes = 0
        val outcome = DesktopWarpConnection.StartupOutcome.Started(
            AutoCloseable { closes++ },
            "ozeroWarp1",
            listOf("198.51.100.1"),
        )
        val connection = DesktopWarpConnection(egressStartupOutcomeProvider = { _, _ -> outcome })
        val failure = assertThrows(IllegalStateException::class.java) {
            DesktopWarpPackageSmoke.verifyInstalledWindowsRuntime(profile(), { stage ->
                stages += stage
                if (stage == "package:warp-installed-snapshot-verified") throw reporterFailure
            }, connection)
        }
        assertSame(reporterFailure, failure)
        assertEquals(1, closes)
        assertTrue("package:warp-installed-cleanup-verified" in stages)
    }

    @Test
    fun `synthetic route verification cleans up when reporting fails after startup`() {
        val reporterFailure = IllegalStateException("reporter failed")
        val stages = mutableListOf<String>()
        val failure = assertThrows(IllegalStateException::class.java) {
            DesktopWarpPackageSmoke.verifyWindowsConnectionRoutePlan(profile()) { stage ->
                stages += stage
                if (stage == "package:warp-synthetic-session-verified") throw reporterFailure
            }
        }
        assertSame(reporterFailure, failure)
        assertEquals("package:warp-synthetic-cleanup-verified", stages.last())
        assertTrue("package:warp-synthetic-cleanup-attempt-1-succeeded" in stages)
    }

    @Test
    fun `synthetic IPv4 route verification releases its session`() {
        val stages = mutableListOf<String>()
        DesktopWarpPackageSmoke.verifyWindowsConnectionRoutePlan(profile()) { stages += it }
        assertEquals(
            listOf(
                "package:warp-synthetic-connect-started",
                "package:warp-synthetic-session-verified",
                "package:warp-synthetic-cleanup-attempt-1-started",
                "package:warp-synthetic-cleanup-attempt-1-succeeded",
                "package:warp-synthetic-cleanup-verified",
            ),
            stages,
        )
    }

    @Test
    fun `cleanup milestones cannot turn a verified session into a failed smoke`() {
        val cleanupStages = listOf(
            "package:generated-warp-runtime-stop-started",
            "package:warp-installed-cleanup-attempt-1-started",
            "package:warp-installed-cleanup-attempt-1-succeeded",
            "package:generated-warp-runtime-stop-completed",
            "package:warp-installed-cleanup-verified",
        )
        for (failedStage in cleanupStages) {
            var closes = 0
            val stages = mutableListOf<String>()
            val connection = DesktopWarpConnection(
                egressStartupOutcomeProvider = { _, _ ->
                    DesktopWarpConnection.StartupOutcome.Started(
                        AutoCloseable { closes++ }, "ozeroWarp1", listOf("198.51.100.1"),
                    )
                },
            )
            DesktopWarpPackageSmoke.verifyInstalledWindowsRuntime(profile(), { stage ->
                stages += stage
                if (stage == failedStage) error("reporter failed")
            }, connection)
            assertEquals(1, closes)
            assertTrue(failedStage in stages)
            assertTrue("package:warp-installed-cleanup-verified" in stages)
        }
        val stages = mutableListOf<String>()
        DesktopWarpPackageSmoke.verifyWindowsConnectionRoutePlan(profile()) { stage ->
            stages += stage
            if (stage == "package:warp-synthetic-cleanup-verified") error("reporter failed")
        }
        assertEquals("package:warp-synthetic-cleanup-verified", stages.last())
    }

    @Test
    fun `failed cleanup is suppressed behind the original verification failure`() {
        val primary = IllegalArgumentException("verification failed")
        var closes = 0
        val connection = DesktopWarpConnection(
            egressStartupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Started(
                    AutoCloseable {
                        closes++
                        if (closes == 1) error("uncertain stop")
                    },
                    "ozeroWarp1",
                    listOf("198.51.100.1"),
                )
            },
        )
        try {
            val failure = assertThrows(IllegalArgumentException::class.java) {
                DesktopWarpPackageSmoke.verifyInstalledWindowsRuntime(profile(), { stage ->
                    if (stage == "package:warp-installed-snapshot-verified") throw primary
                }, connection)
            }
            assertSame(primary, failure)
            assertEquals(1, closes)
            assertTrue(failure.suppressed.single().message.orEmpty().contains("could not clean up"))
        } finally {
            connection.stopAndClose()
        }
    }

    @Test
    fun `only a definitive broker rejection permits a cleanup retry`() {
        for (definitive in listOf(false, true)) {
            var closes = 0
            val stages = mutableListOf<String>()
            val connection = DesktopWarpConnection(
                egressStartupOutcomeProvider = { _, _ ->
                    DesktopWarpConnection.StartupOutcome.Started(
                        AutoCloseable {
                            closes++
                            if (closes == 1) {
                                if (definitive) {
                                    throw IllegalStateException(DefinitiveWindowsBrokerStopRejection())
                                }
                                throw IllegalStateException("Uncertain stop")
                            }
                        },
                        "ozeroWarp1",
                        listOf("198.51.100.1"),
                    )
                },
            )
            try {
                if (definitive) {
                    DesktopWarpPackageSmoke.verifyInstalledWindowsRuntime(profile(), { stages += it }, connection)
                    assertEquals(2, closes)
                    assertTrue("package:warp-installed-cleanup-attempt-2-succeeded" in stages)
                } else {
                    assertThrows(IllegalStateException::class.java) {
                        DesktopWarpPackageSmoke.verifyInstalledWindowsRuntime(profile(), { stages += it }, connection)
                    }
                    assertEquals(1, closes)
                    assertTrue("package:warp-installed-cleanup-attempt-2-started" !in stages)
                }
            } finally {
                connection.stopAndClose()
            }
        }
    }
}
