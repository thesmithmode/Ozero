package ru.ozero.app.ui.settings.engines.singbox

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.VpnSocketProtector
import ru.ozero.enginescore.VpnSocketProtectorHolder
import ru.ozero.enginesingbox.ISingboxEngineProcess
import ru.ozero.enginesingbox.ISingboxProtector
import ru.ozero.enginesingbox.RoutedProbeResult
import ru.ozero.enginesingbox.SingboxHttp204RoutedProbe
import ru.ozero.singboxfmt.VLESSBean
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class SingboxProbeProtectionFailureTest {
    @Test
    fun rejectedSocketProtectionInvalidatesSuccessfulLatencyAndCleansUp() = runBlocking {
        val context = mockk<Context>()
        val binder = mockk<IBinder>()
        val process = mockk<ISingboxEngineProcess>()
        val socket = mockk<ParcelFileDescriptor>()
        val connection = slot<ServiceConnection>()
        val recipient = slot<IBinder.DeathRecipient>()
        val owner = slot<Long>()
        val vpn = VpnSocketProtector { false }
        val flags = Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT
        every { context.bindService(any(), capture(connection), flags) } answers {
            connection.captured.onServiceConnected(ComponentName("test", "probe"), binder)
            true
        }
        justRun { context.unbindService(any()) }
        every { binder.queryLocalInterface(any()) } returns process
        justRun { binder.linkToDeath(capture(recipient), 0) }
        every { binder.unlinkToDeath(any(), 0) } returns true
        every { socket.fd } returns 42
        justRun { socket.close() }
        every { process.startProxyModeIfIdle(capture(owner), any(), any()) } answers {
            assertFalse(thirdArg<ISingboxProtector>().protect(socket))
            true
        }
        every { process.runtimeRunning() } returns true
        every { process.stopAndWait(any(), any()) } returns true
        val bean = VLESSBean().apply {
            uuid = "12345678-1234-1234-1234-123456789abc"
            serverAddress = "192.0.2.1"
            serverPort = 443
            type = "tcp"
        }
        val settings = SingboxProfileProbeSettings(3_000, listOf("1.1.1.1"), ipv6Enabled = true)
        VpnSocketProtectorHolder.bind(vpn)
        try {
            mockkConstructor(SingboxHttp204RoutedProbe::class) {
                every { anyConstructed<SingboxHttp204RoutedProbe>().probeUntil(any(), any(), any()) } returns
                    RoutedProbeResult.Success(42)
                val latency = SingboxServiceProfileProbe(context).probeLatencyMs(bean, settings)
                assertEquals(SingboxProbeService.LATENCY_FAILED, latency)
            }
            verify(exactly = 1) { socket.close() }
            verify(exactly = 1) { process.stopAndWait(owner.captured, 3_000L) }
            verify(exactly = 1) { binder.unlinkToDeath(recipient.captured, 0) }
            verify(exactly = 1) { context.unbindService(connection.captured) }
        } finally {
            VpnSocketProtectorHolder.unbind(vpn)
        }
    }
}
