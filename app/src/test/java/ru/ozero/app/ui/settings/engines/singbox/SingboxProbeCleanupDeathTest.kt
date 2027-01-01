package ru.ozero.app.ui.settings.engines.singbox

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import ru.ozero.enginesingbox.ISingboxEngineProcess
import ru.ozero.enginesingbox.RoutedProbeResult
import ru.ozero.enginesingbox.SingboxHttp204RoutedProbe
import ru.ozero.singboxfmt.VLESSBean
import kotlin.test.assertEquals

class SingboxProbeCleanupDeathTest {
    @Test
    fun processDeathDuringCleanupOverridesSuccessfulProbe() = runBlocking {
        val context = mockk<Context>()
        val binder = mockk<IBinder>()
        val process = mockk<ISingboxEngineProcess>()
        val connection = slot<ServiceConnection>()
        val recipient = slot<IBinder.DeathRecipient>()
        val completions = mutableListOf<Pair<Long, SingboxProbeOutcome>>()
        val component = ComponentName("test", "probe")
        val flags = Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT
        every { context.bindService(any(), capture(connection), flags) } answers {
            connection.captured.onServiceConnected(component, binder)
            true
        }
        justRun { context.unbindService(any()) }
        every { binder.queryLocalInterface(any()) } returns process
        justRun { binder.linkToDeath(capture(recipient), 0) }
        every { binder.unlinkToDeath(any(), 0) } returns true
        every { process.startProxyModeIfIdle(any(), any(), any()) } returns true
        every { process.runtimeRunning() } returns true
        every { process.stopAndWait(any(), any()) } answers {
            recipient.captured.binderDied()
            true
        }
        val bean = VLESSBean().apply {
            uuid = "12345678-1234-1234-1234-123456789abc"
            serverAddress = "192.0.2.1"
            serverPort = 443
            type = "tcp"
        }
        val settings = SingboxProfileProbeSettings(3_000, listOf("1.1.1.1"), ipv6Enabled = true)
        mockkConstructor(SingboxHttp204RoutedProbe::class) {
            every { anyConstructed<SingboxHttp204RoutedProbe>().probeUntil(any(), any(), any()) } returns
                RoutedProbeResult.Success(42)
            val outcomes = (SingboxServiceProfileProbe(context) as SingboxBatchProfileProbe).probeBatch(
                listOf(SingboxProfileProbeTarget(1L, bean)),
                settings,
                onTargetStarted = {},
                onTargetCompleted = { id, outcome -> completions.add(id to outcome) },
            )
            assertEquals(
                listOf<Pair<Long, SingboxProbeOutcome>>(1L to SingboxProbeOutcome.Success(42)),
                completions,
            )
            assertEquals(
                SingboxProbeOutcome.Failure(SingboxProbeService.PROBE_ERROR_PROCESS_DIED),
                outcomes[1L],
            )
        }
    }
}
