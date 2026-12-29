package ru.ozero.app.ui.settings.engines.singbox

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginesingbox.RoutedProbeResult
import ru.ozero.enginesingbox.SingboxCandidateMemory
import ru.ozero.enginesingbox.SingboxNetworkSnapshot
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.VpnSocketProtector
import ru.ozero.enginescore.VpnSocketProtectorHolder
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SingboxProbeServiceTest : SingboxProbeServiceTestFixture() {

    @Test
    fun `successful individual probe contributes to auto candidates`() = runTest {
        val dao = FakeProxyProfileDao()
        val first = makeProfile(1, "first.example", 443)
        val second = makeProfile(2, "second.example", 443)
        val memory = SingboxCandidateMemory { SingboxNetworkSnapshot("wifi", 1) }
        val prefs = MutableStateFlow<Preferences>(mutablePreferencesOf())
        val service = SingboxProbeService(
            dao,
            flowDataStore(prefs),
            FakeProfileProbe(mapOf("second.example:443" to 10)),
            candidateMemory = memory,
        )

        service.probeAndAutoSelect(listOf(first, second), updateManualSelection = false)

        assertEquals(listOf(second), memory.prioritize(listOf(first, second), 1, false))
    }

    @Test
    fun `failed individual probe does not contribute to auto candidates`() = runTest {
        val dao = FakeProxyProfileDao()
        val first = makeProfile(1, "first.example", 443)
        val second = makeProfile(2, "second.example", 443)
        val memory = SingboxCandidateMemory { SingboxNetworkSnapshot("wifi", 1) }
        val prefs = MutableStateFlow<Preferences>(mutablePreferencesOf())
        val service = SingboxProbeService(
            dao,
            flowDataStore(prefs),
            FakeProfileProbe(emptyMap()),
            candidateMemory = memory,
        )

        service.probeAndAutoSelect(listOf(second), updateManualSelection = false)

        assertEquals(listOf(first), memory.prioritize(listOf(first, second), 1, false))
    }

    @Test
    fun `cancelled individual probe does not contribute to auto candidates`() = runTest {
        val dao = FakeProxyProfileDao()
        val first = makeProfile(1, "first.example", 443)
        val second = makeProfile(2, "second.example", 443)
        val memory = SingboxCandidateMemory { SingboxNetworkSnapshot("wifi", 1) }
        val prefs = MutableStateFlow<Preferences>(mutablePreferencesOf())
        val probe = object : SingboxProfileProbe {
            override suspend fun probeLatencyMs(
                bean: ru.ozero.singboxfmt.AbstractBean,
                settings: SingboxProfileProbeSettings,
            ): Int = throw CancellationException("cancelled")
        }
        val service = SingboxProbeService(dao, flowDataStore(prefs), probe, candidateMemory = memory)

        assertFailsWith<CancellationException> {
            service.probeAndAutoSelect(listOf(second), updateManualSelection = false)
        }

        assertEquals(listOf(first), memory.prioritize(listOf(first, second), 1, false))
    }

    @Test
    fun `profile probe uses one bounded endpoint fallback pass`() {
        val source = java.io.File(
            "src/main/java/ru/ozero/app/ui/settings/engines/singbox/SingboxRoutedProfileProbe.kt",
        ).readText()

        assertTrue(source.contains("probe.probeUntil(port, deadlineNanos, probeCancellation)"))
        assertFalse(source.contains("PROBE_ATTEMPTS"))
        val service = java.io.File(
            "src/main/java/ru/ozero/app/ui/settings/engines/singbox/SingboxProbeService.kt",
        ).readText()
        assertTrue(service.contains("probeRouted("))
    }

    @Test
    fun `profile status stores stable category instead of diagnostic detail`() {
        assertEquals(
            SingboxProbeService.PROBE_ERROR_FAILED,
            RoutedProbeResult.Reason.REMOTE_CLOSED.profileProbeStatus(),
        )
        assertEquals(
            SingboxProbeService.PROBE_ERROR_FAILED,
            RoutedProbeResult.Reason.SOCKS_REPLY.profileProbeStatus(),
        )
        assertEquals(
            SingboxProbeService.PROBE_ERROR_FAILED,
            RoutedProbeResult.Reason.DNS.profileProbeStatus(),
        )
        assertEquals(
            SingboxProbeService.PROBE_ERROR_TLS,
            RoutedProbeResult.Reason.TLS_CERTIFICATE.profileProbeStatus(),
        )
        assertEquals(
            SingboxProbeService.PROBE_ERROR_TLS,
            RoutedProbeResult.Reason.TLS_HANDSHAKE.profileProbeStatus(),
        )
        assertEquals(
            SingboxProbeService.PROBE_ERROR_TIMEOUT,
            RoutedProbeResult.Reason.TIMEOUT.profileProbeStatus(),
        )
        assertEquals(
            SingboxProbeService.PROBE_ERROR_FAILED,
            RoutedProbeResult.Reason.UNEXPECTED_RESPONSE.profileProbeStatus(),
        )
    }

    @Test
    fun `profile protector permits proxy-only probe without active VPN`() {
        assertTrue(ProfileProbeProtector().protect(protectorSocket(7)))
    }

    @Test
    fun `profile protector delegates success and failure to active VPN`() {
        var acceptedFd = -1
        val accepting = VpnSocketProtector { fd ->
            acceptedFd = fd
            true
        }
        VpnSocketProtectorHolder.bind(accepting)
        try {
            assertTrue(ProfileProbeProtector().protect(protectorSocket(8)))
            assertEquals(8, acceptedFd)
        } finally {
            VpnSocketProtectorHolder.unbind(accepting)
        }
        val rejecting = VpnSocketProtector { false }
        VpnSocketProtectorHolder.bind(rejecting)
        try {
            assertEquals(false, ProfileProbeProtector().protect(protectorSocket(9)))
        } finally {
            VpnSocketProtectorHolder.unbind(rejecting)
        }
    }

    @Test
    fun `a rejected socket does not suppress later protection attempts and every descriptor is closed`() {
        val attempts = mutableListOf<Int>()
        val vpn = VpnSocketProtector { fd ->
            attempts += fd
            fd == 13
        }
        val protector = ProfileProbeProtector()
        val sockets = (11..13).map(::protectorSocket)
        VpnSocketProtectorHolder.bind(vpn)
        try {
            assertEquals(listOf(false, false, true), sockets.map { protector.protect(it) })
            assertEquals(listOf(11, 12, 13), attempts)
            sockets.forEach { socket -> verify(exactly = 1) { socket.close() } }
        } finally {
            VpnSocketProtectorHolder.unbind(vpn)
        }
    }

    @Test
    fun `empty DNS preference falls back to default resolvers without overwriting preferences`() = runTest {
        val prefs = MutableStateFlow<Preferences>(mutablePreferencesOf(dnsServersKey to emptySet()))
        val probe = SettingsRecordingProfileProbe()
        val service = SingboxProbeService(FakeProxyProfileDao(), flowDataStore(prefs), probe)

        service.probeAndAutoSelect(listOf(makeProfile(58L, "dns.example", 443)), updateManualSelection = false)

        assertEquals(EngineConfig.Singbox.DEFAULT_DNS_SERVERS, probe.settings.single().dnsServers)
        assertEquals(emptySet(), prefs.value[dnsServersKey])
    }
}
