package ru.ozero.desktop.session

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runDesktopComposeUiTest
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import ru.ozero.app.ui.components.HomeTrafficCard
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.linux.DesktopLinuxTrafficSampler
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopLiveTraffic
import ru.ozero.desktop.settings.DesktopSessionStatus
import ru.ozero.desktop.settings.desktopHomeTrafficModel
import ru.ozero.desktop.settings.DesktopTrafficStatsStore
import ru.ozero.desktop.vpn.core.DesktopVpnController.State
import ru.ozero.desktop.vpn.windows.WindowsTunTrafficSampler

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTestApi::class)
class DesktopMeasuredElapsedHistoryTest {
    @TempDir lateinit var directory: Path

    @ParameterizedTest
    @CsvSource("WARP,-60000", "WARP,0", "WARP,60000", "FPTN,-60000", "FPTN,0", "FPTN,60000")
    fun measuredSessionDurationIsIndependentOfWallCorrection(engine: String, correction: Long) {
        val file = directory.resolve("traffic.json")
        val wall = AtomicLong(100_000L)
        val store = DesktopTrafficStatsStore(file, now = wall::get)
        val tracker = tracker(store, engine)
        val idle = idleSnapshots()
        var snapshots = idle
        lateinit var live: DesktopLiveTraffic
        lateinit var id: String
        runTest {
            val monitor = DesktopConnectionMonitor(
                read = { snapshots },
                traffic = tracker,
                clock = wall::get,
                io = StandardTestDispatcher(testScheduler),
                elapsedClock = { testScheduler.currentTime },
            )
            snapshots = activeSnapshots(engine, 100, 50)
            monitor.tick()
            id = store.load().single().id
            advanceTimeBy(10_000L)
            wall.set(110_000L)
            snapshots = activeSnapshots(engine, 200, 100)
            monitor.tick()
            advanceTimeBy(5_000L)
            wall.set(115_000L + correction)
            snapshots = activeSnapshots(engine, 250, 125)
            live = requireNotNull(monitor.tick().traffic.liveTraffic)
            assertEquals(15_000L, testScheduler.currentTime - requireNotNull(live.sessionElapsedStartMs))
            // Existing chart measurement window still resets after a backward wall jump.
            assertEquals(if (correction < 0L) 115_000L + correction else 100_000L, live.sessionStartMs)
            assertEquals(id, store.load().single().id)
            advanceTimeBy(5_000L)
            wall.set(120_000L + correction)
            snapshots = idle
            monitor.tick()
        }
        assertUptime(live)
        val row = DesktopTrafficStatsStore(file, now = wall::get).load().single()
        assertEquals(id, row.id)
        assertEquals(engine, row.engineId)
        assertEquals(DesktopSessionStatus.DISCONNECTED, row.status)
        assertEquals(100_000L, row.startedAt)
        assertEquals((120_000L + correction).coerceAtLeast(100_000L), row.endedAt)
        assertEquals(20_000L, row.durationMs)
        assertEquals(if (engine == "WARP") 250L else 150L, row.rxBytes)
        assertEquals(if (engine == "WARP") 125L else 75L, row.txBytes)
    }

    private fun assertUptime(live: DesktopLiveTraffic) {
        val elapsed = AtomicLong(15_000L)
        runDesktopComposeUiTest(width = 360, height = 480) {
            mainClock.autoAdvance = false
            setContent {
                OzeroDesktopTheme(languageTag = "en") {
                    HomeTrafficCard(
                        desktopHomeTrafficModel(live, showIdleChart = true, elapsedNowMs = elapsed::get),
                        compact = true,
                    )
                }
            }
            mainClock.advanceTimeBy(1_100L)
            onNodeWithText("Uptime: 00:15").assertIsDisplayed()
            runOnIdle { elapsed.set(18_000L) }
            mainClock.advanceTimeBy(1_100L)
            onNodeWithText("Uptime: 00:18").assertIsDisplayed()
        }
    }

    private fun tracker(store: DesktopTrafficStatsStore, engine: String) = DesktopTrafficHistoryTracker(
        store = store,
        recorder = store.sessionRecorder(),
        byeDpi = object : DesktopByeDpiTrafficSource {
            override val selectedEngineId: String? = null
            override val tunnelInterfaceName = "unused-fixture"
        },
        linuxHost = engine == "FPTN",
        windowsHost = false,
        sampler = DesktopLinuxTrafficSampler(directory.resolve("fixture-net")),
        windowsSampler = WindowsTunTrafficSampler(isWindowsHost = { false }),
    )

    private fun activeSnapshots(engine: String, received: Long, sent: Long): DesktopEngineSnapshots {
        val idle = idleSnapshots()
        if (engine == "WARP") {
            return idle.copy(
                warp = idle.warp.copy(
                    state = DesktopWarpConnection.State.VERIFIED,
                    receivedBytes = received, sentBytes = sent,
                )
            )
        }
        val counters = Files.createDirectories(directory.resolve("fixture-net/ozero-sbox/statistics"))
        Files.writeString(counters.resolve("rx_bytes"), received.toString())
        Files.writeString(counters.resolve("tx_bytes"), sent.toString())
        return idle.copy(
            proxy = idle.proxy.copy(state = State.VERIFIED, engineId = "fptn"),
            fptn = idle.fptn.copy(state = State.VERIFIED),
        )
    }
}
