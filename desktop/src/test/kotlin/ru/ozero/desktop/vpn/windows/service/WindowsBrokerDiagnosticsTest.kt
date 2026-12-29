package ru.ozero.desktop.vpn.windows.service

import java.io.IOException
import java.util.UUID
import kotlin.reflect.KFunction0
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsBrokerDiagnosticsTest {
    @Test
    fun `health check is a zero argument Kotlin declaration that sends only Health`() {
        val pipe = RecordingTransport()
        val client = WindowsNetworkBrokerClient { pipe }
        val checkHealth: KFunction0<Unit> = client::healthCheck

        checkHealth()

        assertTrue(pipe.requests.single() is WindowsNetworkBrokerProtocol.Request.Health)
        assertEquals(1, pipe.closeCalls)
    }

    @Test
    fun `unavailable diagnostic sink never prevents a health exchange or pipe cleanup`() {
        val pipe = RecordingTransport()
        val client = WindowsNetworkBrokerClient { stage ->
            stage("service-identity-verified")
            pipe
        }
        val requestId = UUID.randomUUID()
        val stages = mutableListOf<String>()

        client.healthCheck(requestId) {
            stages += it
            throw IOException("log unavailable")
        }

        assertEquals("pipe-open-entered", stages.first())
        assertEquals("pipe-closed", stages.last())
        assertEquals(requestId, pipe.requests.single().requestId)
        assertEquals(1, pipe.closeCalls)
    }

    @Test
    fun `health check opens and closes a transient pipe on both success and failure`() {
        val stages = mutableListOf<String>()
        val success = RecordingTransport()
        val client = WindowsNetworkBrokerClient { onStage ->
            onStage("service-identity-check-entered")
            onStage("service-identity-scm-status succeeded=false win32Error=5")
            success
        }
        client.healthCheck(UUID.randomUUID(), stages::add)
        assertEquals(1, success.closeCalls)
        assertTrue("broker-service-identity-check-started" in stages)
        assertTrue("broker-scm-service-status-failed-win32-5" in stages)
        assertTrue("pipe-closed" in stages)

        val failedPipe = RecordingTransport(failure = IOException("unavailable"))
        val failedClient = WindowsNetworkBrokerClient { failedPipe }
        assertThrows(IOException::class.java) { failedClient.healthCheck() }
        assertEquals(1, failedPipe.closeCalls)
    }

    @Test
    fun `health check uses active lease and reports exchange failure`() {
        val pipe = RecordingTransport()
        val client = WindowsNetworkBrokerClient { pipe }
        val session = client.startWarpSession("[Interface]", bypassLan = false, egressOnly = true)
        client.healthCheck(UUID.randomUUID()) {}
        session.close()

        assertEquals(listOf("StartWarp", "Health", "Stop"), pipe.requests.map { it::class.simpleName })
        assertEquals(1, pipe.closeCalls)

        val failing = RecordingTransport()
        val recovery = RecordingTransport()
        val failingPipes = ArrayDeque(listOf(failing, recovery))
        val failingClient = WindowsNetworkBrokerClient { failingPipes.removeFirst() }
        val failingSession = failingClient.startWarpSession("[Interface]", bypassLan = false, egressOnly = true)
        failing.failure = IOException("status unavailable")
        val stages = mutableListOf<String>()
        assertThrows(IOException::class.java) { failingClient.healthCheck(UUID.randomUUID(), stages::add) }
        failingSession.close()

        assertTrue("active-lease-health-entered" in stages)
        assertTrue("active-lease-health-failed" in stages)
        assertEquals(1, failing.closeCalls)
        val start = failing.requests.filterIsInstance<WindowsNetworkBrokerProtocol.Request.StartWarp>().single()
        val stop = recovery.requests.filterIsInstance<WindowsNetworkBrokerProtocol.Request.Stop>().single()
        assertEquals(start.leaseId, stop.leaseId)
        assertEquals(1, recovery.closeCalls)
    }

    @Test
    fun `broker only emits fixed service result codes and sanitized error bounds`() {
        val stages = mutableListOf<String>()
        val inputs = linkedMapOf(
            "create-pipe-handle-entered" to "broker-pipe-handle-create-started",
            "create-pipe-handle-returned succeeded=false win32Error=0" to "broker-pipe-handle-create-failed-win32-0",
            "service-identity-pid succeeded=true pid=9999" to "broker-service-pid-query-succeeded",
            "service-identity-scm-open succeeded=false win32Error=4294967294" to
                "broker-scm-open-failed-win32-4294967294",
            "service-identity-scm-service-open succeeded=false win32Error=4294967295" to
                "broker-scm-service-open-failed-win32-unknown",
            "service-identity-scm-config-size bytes=100 win32Error=122" to "broker-scm-config-size-win32-122",
            "service-identity-scm-config succeeded=false win32Error=5 private" to
                "broker-scm-config-failed-win32-unknown",
            "service-identity-scm-config invalid" to "broker-scm-config-result-unavailable",
            "service-identity-program-files-present=true" to "broker-program-files-present",
            "service-identity-program-files-present=false" to "broker-program-files-missing",
            "service-identity-scm-matches=true pipePid=9999" to "broker-service-identity-matched",
            "service-identity-scm-matches=false servicePid=9999" to "broker-service-identity-rejected",
            "service-identity-verified" to "broker-service-identity-verified",
        )
        val client = WindowsNetworkBrokerClient { report ->
            inputs.keys.forEach(report)
            RecordingTransport()
        }
        client.healthCheck(UUID.randomUUID(), stages::add)
        assertEquals(inputs.values.toList(), stages.filter { it.startsWith("broker-") })
    }
}
