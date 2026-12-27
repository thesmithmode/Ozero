package ru.ozero.app.ui.settings.engines.singbox

import android.os.ParcelFileDescriptor
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.byteArrayPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringSetPreferencesKey
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginesingbox.RoutedProbeResult
import ru.ozero.enginesingbox.SingboxEngine
import ru.ozero.enginesingbox.SINGBOX_PINNED_PROFILE_KEY
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.VpnSocketProtector
import ru.ozero.enginescore.VpnSocketProtectorHolder
import ru.ozero.enginescore.settings.AppMode
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.enginescore.settings.HostsMode
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.enginescore.settings.SplitTunnelMode
import ru.ozero.enginescore.settings.TrafficMode
import ru.ozero.singboxconfig.PersistedProtocol
import ru.ozero.singboxfmt.EnterpriseVpnBean
import ru.ozero.singboxfmt.AbstractBean
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.VLESSBean
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.entity.ProxyProfile
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SingboxProbeServiceTest : SingboxProbeServiceTestFixture() {

    @Test
    fun `profile probe uses one bounded endpoint fallback pass`() {
        val source = java.io.File(
            "src/main/java/ru/ozero/app/ui/settings/engines/singbox/SingboxProbeService.kt",
        ).readText()

        assertTrue(source.contains("probe.probeUntil(port, deadlineNanos, probeCancellation)"))
        assertFalse(source.contains("PROBE_ATTEMPTS"))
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
