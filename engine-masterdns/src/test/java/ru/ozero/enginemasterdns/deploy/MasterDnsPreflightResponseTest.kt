package ru.ozero.enginemasterdns.deploy

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

class MasterDnsPreflightResponseTest {
    private suspend fun preflight(transport: FakeSshTransport): MasterDnsDeployState {
        val credentials = MasterDnsDeployCredentials("192.0.2.1", 22, "user", "fixture".toCharArray())
        val states = FakeSshMasterDnsDeployer(transport).deploy(credentials).toList()
        assertFalse(MasterDnsDeployState.InstallingDocker in states)
        return states.last()
    }

    @Test
    fun `incomplete or corrupt resource totals prevent installation`() = runTest {
        for (report in listOf("invalid 4096", "4096 invalid", "4096", "")) {
            val transport = FakeSshTransport()
            transport.setResponse("bind_probe", MasterDnsDockerScripts.MARKER_PORT_FREE)
            transport.setResponse("free -m", report)
            assertEquals(MasterDnsDeployState.Error("insufficient_resources"), preflight(transport))
        }
    }

    @Test
    fun `missing conflict fields preserve raw diagnostics without cleanup`() = runTest {
        for (details in listOf("=ignored|proto=udp|addr=|owner=other", "proto=udp|addr=192.0.2.1:53|owner=")) {
            val transport = FakeSshTransport()
            transport.setResponse("bind_probe", "PORT_BUSY|$details")
            assertEquals(MasterDnsDeployState.Error("port_53_busy|$details"), preflight(transport))
            assertFalse(transport.executedCommands.any { "LEGACY_MASTERDNS_CLEANUP_OK" in it })
        }
    }

    @Test
    fun `unexpected legacy cleanup result still requires a fresh conflict check`() = runTest {
        val transport = FakeSshTransport()
        transport.setResponse("LEGACY_MASTERDNS_CLEANUP_OK", "no status")
        transport.setResponses(
            "bind_probe",
            listOf(
                "PORT_BUSY|proto=udp|addr=192.0.2.1:53|owner=MasterDnsVPN",
                "PORT_BUSY|proto=tcp|addr=192.0.2.1:53|owner=other",
            ),
        )
        assertEquals(MasterDnsDeployState.PortBusy("tcp", "192.0.2.1:53", "other"), preflight(transport))
        assertEquals(2, transport.executedCommands.count { "bind_probe" in it })
    }
}
