package ru.ozero.desktop.vpn.linux

import java.io.IOException
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess
import ru.ozero.desktop.vpn.routing.RoutePlan

@Timeout(15)
class LinuxWarpStartupStopRetryTest {
    private val plan = RoutePlan(
        interfaceName = "ozero-warp",
        fwmark = 438,
        tunnelRoutes = emptyList(),
        bypassRoutes = listOf("198.51.100.8/32"),
        egressOnly = true,
    )

    private fun exercise(stopFailures: Int, verify: (LinuxWarpSessionProvider, FakeBrokerProcess) -> Unit) {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        val process = FakeBrokerProcess(
            startResultOverride = JSONObject().put("ready", 17),
            stopFailureCount = stopFailures,
        )
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
            shutdownTimeoutMillis = 2_000,
        )
        client.use {
            LinuxHelperSessionBroker.installClientForPackageSmoke(client).use {
                val provider = LinuxWarpSessionProvider()
                try {
                    assertInvalidReadinessRollsBack(provider, process, stopFailures)
                    verify(provider, process)
                } finally {
                    stopFirstLease(process)
                }
            }
        }
    }

    private fun assertInvalidReadinessRollsBack(
        provider: LinuxWarpSessionProvider,
        process: FakeBrokerProcess,
        stopFailures: Int,
    ) {
        val error = assertThrows(IOException::class.java) {
            provider.start("[Interface]\nPrivateKey = test-key\n", plan, listOf("1.1.1.1"))
        }
        assertEquals("Linux helper returned invalid readiness metadata", error.message)
        assertEquals(if (stopFailures == 0) 0 else 1, error.suppressed.size)
        assertEquals(listOf("start", "stop"), requests(process).map { it.getString("operation") })
    }

    private fun stopFirstLease(process: FakeBrokerProcess) {
        val leaseId = requests(process).firstOrNull()?.getString("leaseId") ?: return
        runCatching { LinuxHelperSessionBroker.stop(leaseId, 2_000) }
            .getOrElse { LinuxHelperSessionBroker.stop(leaseId, 2_000) }
    }

    private fun requests(process: FakeBrokerProcess): List<JSONObject> =
        process.requestBytes.toString(
            Charsets.UTF_8,
        ).lineSequence().filter(String::isNotBlank).map(::JSONObject).toList()

    @Test
    fun `broker rejection before lease publication exposes failed rollback for disconnect retry`() {
        exercise(2) { provider, process ->
            val pending = provider.takePendingCleanupSession()
            assertNotNull(pending, "the failed stop has no owner after broker start throws")
            assertThrows(IOException::class.java) { pending!!.close() }
            val retry = provider.takePendingCleanupSession()
            assertNotNull(retry)
            retry!!.close()
            assertNull(provider.takePendingCleanupSession())
            val frames = requests(process)
            assertEquals(listOf("start", "stop", "stop", "stop"), frames.map { it.getString("operation") })
            assertEquals(1, frames.map { it.getString("leaseId") }.distinct().size)
        }
    }

    @Test
    fun `successful rollback before lease publication does not create a pending disconnect`() {
        exercise(0) { provider, _ -> assertNull(provider.takePendingCleanupSession()) }
    }
}
