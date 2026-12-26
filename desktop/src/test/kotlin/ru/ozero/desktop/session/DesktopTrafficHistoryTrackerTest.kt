package ru.ozero.desktop.session

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.linux.DesktopLinuxTrafficSampler
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopLiveTraffic
import ru.ozero.desktop.settings.DesktopSessionStatus
import ru.ozero.desktop.settings.DesktopTrafficStatsStore
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.windows.WindowsInterfaceCounters
import ru.ozero.desktop.vpn.windows.WindowsTunTrafficSampler
import java.nio.file.Files
import java.nio.file.Path

class DesktopTrafficHistoryTrackerTest {
    @TempDir
    lateinit var directory: Path

    private val idle = idleSnapshots()
    private val sysClassNet by lazy { directory.resolve("net") }
    private val store by lazy { DesktopTrafficStatsStore(directory.resolve("traffic.json")) }

    private fun tracker(
        linuxHost: Boolean,
        checkpointMillis: Long = 15_000L,
        windowsHost: Boolean = false,
        windowsSampler: WindowsTunTrafficSampler = WindowsTunTrafficSampler(isWindowsHost = { false }),
    ) = DesktopTrafficHistoryTracker(
        store = store,
        recorder = store.sessionRecorder(),
        byeDpi = object : DesktopByeDpiTrafficSource {
            override val selectedEngineId = "byedpi"
            override val tunnelInterfaceName = "ozero"
        },
        linuxHost = linuxHost,
        sampler = DesktopLinuxTrafficSampler(sysClassNet),
        checkpointMillis = checkpointMillis,
        windowsHost = windowsHost,
        windowsSampler = windowsSampler,
    )

    private fun counters(name: String, received: Long, sent: Long) {
        val statistics = Files.createDirectories(sysClassNet.resolve(name).resolve("statistics"))
        Files.writeString(statistics.resolve("rx_bytes"), "$received\n")
        Files.writeString(statistics.resolve("tx_bytes"), "$sent\n")
    }

    private fun warp(state: DesktopWarpConnection.State, received: Long? = null, sent: Long? = null) =
        idle.copy(warp = idle.warp.copy(state = state, receivedBytes = received, sentBytes = sent))

    @Test
    fun `chart publishes a full second of traffic while session totals observe every poll`() {
        val tracker = tracker(linuxHost = false)
        val active = DesktopWarpConnection.State.VERIFIED
        val first = requireNotNull(tracker.observe(warp(active, 100, 50), 1_800).liveTraffic)
        assertTrue(first.samples.isEmpty())
        assertNull(tracker.observe(warp(active, 500, 50), 2_050).liveTraffic)
        assertNull(tracker.observe(warp(active, 650, 100), 2_300).liveTraffic)
        assertNull(tracker.observe(warp(active, 650, 200), 2_550).liveTraffic)
        val next = requireNotNull(tracker.observe(warp(active, 700, 250), 2_800).liveTraffic)
        assertEquals(600.0, next.rxBps)
        assertEquals(200.0, next.txBps)
        assertEquals(600f, next.samples.single().rxBps)
        assertEquals(200f, next.samples.single().txBps)
        assertNull(tracker.observe(warp(active, 750, 280), 3_050).liveTraffic)
        val stopped = tracker.observe(idle, 3_300)
        assertEquals(DesktopLiveTraffic.EMPTY, stopped.liveTraffic)
        assertEquals(750L, requireNotNull(stopped.sessions).single().rxBytes)
    }

    @Test
    fun `clock and counter rollbacks restart chart immediately during the publication interval`() {
        val tracker = tracker(linuxHost = false)
        val active = DesktopWarpConnection.State.VERIFIED
        tracker.observe(warp(active, 500, 200), 2_000)
        val reset = requireNotNull(tracker.observe(warp(active, 10, 20), 2_250).liveTraffic)
        assertEquals(2_250L, reset.sessionStartMs)
        assertEquals(0.0, reset.rxBps)
        val rewind = requireNotNull(tracker.observe(warp(active, 30, 40), 2_100).liveTraffic)
        assertEquals(2_100L, rewind.sessionStartMs)
        assertTrue(rewind.samples.isEmpty())
    }

    @Test
    fun `warp session is started updated and finished in the persisted history`() {
        val tracker = tracker(linuxHost = true, checkpointMillis = 0L)
        assertNull(tracker.observe(warp(DesktopWarpConnection.State.VERIFIED, 100, 50), 1_000).error)
        val live = tracker.observe(warp(DesktopWarpConnection.State.VERIFIED, 300, 90), 2_000).liveTraffic
        assertNotNull(live)
        val finished = tracker.observe(warp(DesktopWarpConnection.State.STOPPED), 3_000)
        val session = requireNotNull(finished.sessions).single()
        assertEquals("WARP", session.engineId)
        assertEquals(300L, session.rxBytes)
        assertEquals(90L, session.txBytes)
        assertEquals(3_000L, session.endedAt)
        assertTrue(finished.errorChanged)
        assertNull(finished.error)
        tracker.observe(warp(DesktopWarpConnection.State.VERIFIED, 1, 1), 4_000)
        val failed = tracker.observe(warp(DesktopWarpConnection.State.FAILED), 5_000)
        assertEquals(DesktopSessionStatus.FAILED, requireNotNull(failed.sessions).last().status)
    }

    @Test
    fun `verified policy engine on linux is recorded with tunnel counters`() {
        val tracker = tracker(linuxHost = true)
        counters("ozero-sbox", 1_000, 400)
        val verified = idle.copy(
            proxy = idle.proxy.copy(state = DesktopVpnController.State.VERIFIED, engineId = "urnetwork"),
            urNetwork = idle.urNetwork.copy(state = UrnetworkDesktopConnection.State.VERIFIED),
        )
        tracker.observe(verified, 1_000)
        counters("ozero-sbox", 5_000, 900)
        assertNotNull(tracker.observe(verified, 2_000).liveTraffic)
        val stopped = tracker.observe(idle, 3_000)
        val session = requireNotNull(stopped.sessions).single()
        assertEquals("URNETWORK", session.engineId)
        assertEquals(4_000L, session.rxBytes)
        assertEquals(500L, session.txBytes)
    }

    @Test
    fun `Windows policy counters use the shared singbox classifier for FPTN sessions`() {
        var raw = WindowsInterfaceCounters(10, 7, 1_000, 500)
        val sampler = WindowsTunTrafficSampler(
            isWindowsHost = { true },
            readCounters = { alias ->
                assertEquals("ozero-sbox", alias)
                raw
            },
        )
        val tracker = tracker(linuxHost = false, windowsHost = true, windowsSampler = sampler)
        val active = idle.copy(
            proxy = idle.proxy.copy(state = DesktopVpnController.State.VERIFIED, engineId = "fptn"),
            fptn = idle.fptn.copy(state = DesktopVpnController.State.VERIFIED),
        )
        tracker.observe(active, 1_000)
        raw = WindowsInterfaceCounters(10, 7, 1_100, 550)
        tracker.observe(active, 2_000)
        raw = WindowsInterfaceCounters(10, 7, 1_150, 570)
        tracker.observe(active, 3_000)
        val session = requireNotNull(tracker.observe(idle, 4_000).sessions).single()
        assertEquals("FPTN", session.engineId)
        assertEquals(150L, session.rxBytes)
        assertEquals(70L, session.txBytes)
    }

    @Test
    fun `Windows WARP uses classifier traffic once and rebases on reconnect`() {
        var raw = WindowsInterfaceCounters(10, 7, 1_000, 500)
        val sampler = WindowsTunTrafficSampler(
            isWindowsHost = { true },
            readCounters = { alias ->
                assertEquals("ozero-sbox", alias)
                raw
            },
        )
        val tracker = tracker(linuxHost = false, windowsHost = true, windowsSampler = sampler, checkpointMillis = 0L)
        val active = warp(DesktopWarpConnection.State.VERIFIED).copy(
            proxy = idle.proxy.copy(state = DesktopVpnController.State.VERIFIED, engineId = "warp"),
        )
        tracker.observe(active, 1_000)
        raw = WindowsInterfaceCounters(10, 7, 1_100, 550)
        val live = requireNotNull(tracker.observe(active, 2_000).liveTraffic)
        assertEquals(100L, live.rxBytes)
        assertEquals(50L, live.txBytes)
        val first = requireNotNull(tracker.observe(idle, 3_000).sessions).single()
        assertEquals("WARP", first.engineId)
        assertEquals(100L, first.rxBytes)
        assertEquals(50L, first.txBytes)

        raw = WindowsInterfaceCounters(11, 8, 9_000, 3_000)
        tracker.observe(active, 4_000)
        raw = WindowsInterfaceCounters(11, 8, 9_020, 3_010)
        tracker.observe(active, 5_000)
        val sessions = requireNotNull(tracker.observe(idle, 6_000).sessions)
        assertEquals(2, sessions.size)
        assertEquals(listOf(100L, 20L), sessions.map { it.rxBytes })
        assertEquals(listOf(50L, 10L), sessions.map { it.txBytes })
    }

    @Test
    fun `Windows policy adapter replacement retains measured totals in the current session`() {
        var raw = WindowsInterfaceCounters(10, 7, 1_000, 500)
        val sampler = WindowsTunTrafficSampler(isWindowsHost = { true }, readCounters = { raw })
        val tracker = tracker(linuxHost = false, windowsHost = true, windowsSampler = sampler)
        val active = idle.copy(
            proxy = idle.proxy.copy(state = DesktopVpnController.State.VERIFIED, engineId = "fptn"),
            fptn = idle.fptn.copy(state = DesktopVpnController.State.VERIFIED),
        )
        tracker.observe(active, 1_000)
        raw = WindowsInterfaceCounters(10, 7, 1_100, 550)
        tracker.observe(active, 2_000)
        raw = WindowsInterfaceCounters(11, 8, 7_000, 8_000)
        tracker.observe(active, 3_000)
        raw = WindowsInterfaceCounters(11, 8, 7_020, 8_030)
        tracker.observe(active, 4_000)
        val session = requireNotNull(tracker.observe(idle, 5_000).sessions).single()
        assertEquals(120L, session.rxBytes)
        assertEquals(80L, session.txBytes)
    }

    @Test
    fun `standalone byedpi uses its own tunnel interface`() {
        val tracker = tracker(linuxHost = true)
        counters("ozero", 10, 10)
        val active = idle.copy(byeDpiState = DesktopVpnController.State.VERIFIED)
        tracker.observe(active, 1_000)
        counters("ozero", 70, 30)
        tracker.observe(active, 2_000)
        val session = requireNotNull(tracker.observe(idle, 3_000).sessions).single()
        assertEquals("BYEDPI", session.engineId)
        assertEquals(60L, session.rxBytes)
        assertEquals(20L, session.txBytes)
    }

    @Test
    fun `switching directly between Linux and WARP never mixes chart counters or session clocks`() {
        val tracker = tracker(linuxHost = true)
        val linux = idle.copy(byeDpiState = DesktopVpnController.State.VERIFIED)
        counters("ozero", 100, 200)
        tracker.observe(linux, 1_000)
        counters("ozero", 300, 500)
        tracker.observe(linux, 2_000)
        val firstWarp = tracker.observe(warp(DesktopWarpConnection.State.VERIFIED, 800, 900), 3_000)
        val warpStart = requireNotNull(firstWarp.liveTraffic)
        assertEquals(3_000L, warpStart.sessionStartMs)
        assertTrue(warpStart.samples.isEmpty())
        assertTrue(warpStart.hasTrafficSample)
        assertFalse(warpStart.hasSpeedSample)
        assertEquals(0.0, warpStart.rxBps)
        counters("ozero", 700, 800)
        val linuxRestart = requireNotNull(tracker.observe(linux, 4_000).liveTraffic)
        assertEquals(4_000L, linuxRestart.sessionStartMs)
        assertTrue(linuxRestart.samples.isEmpty())
        assertTrue(linuxRestart.hasTrafficSample)
        assertFalse(linuxRestart.hasSpeedSample)
        assertEquals(0L, linuxRestart.rxBytes)
    }

    @Test
    fun `WARP buffers changing samples between checkpoints and clean exit persists the latest totals`() {
        val tracker = tracker(linuxHost = false, checkpointMillis = 15_000)
        val path = directory.resolve("traffic.json")
        val active = DesktopWarpConnection.State.VERIFIED
        tracker.observe(warp(active, 100, 50), 1_000)
        val initial = Files.readString(path)
        tracker.observe(warp(active, 200, 80), 1_250)
        assertEquals(initial, Files.readString(path))
        tracker.observe(warp(active, 300, 120), 16_000)
        assertFalse(initial == Files.readString(path))
        tracker.observe(warp(active, 400, 180), 16_250)
        store.finishRunningSessions(16_300, failed = false)
        val saved = DesktopTrafficStatsStore(path).load().single()
        assertEquals(400L, saved.rxBytes)
        assertEquals(180L, saved.txBytes)
        assertEquals(DesktopSessionStatus.DISCONNECTED, saved.status)
    }

    @Test
    fun `missing Linux counters clear the chart without losing the recorded session totals`() {
        val tracker = tracker(linuxHost = true)
        val active = idle.copy(byeDpiState = DesktopVpnController.State.VERIFIED)
        counters("ozero", 100, 50)
        tracker.observe(active, 1_000)
        counters("ozero", 300, 80)
        tracker.observe(active, 2_000)
        Files.delete(sysClassNet.resolve("ozero/statistics/rx_bytes"))
        val gap = tracker.observe(active, 3_000)
        assertEquals(DesktopLiveTraffic.EMPTY, gap.liveTraffic)
        assertNull(gap.sessions)

        counters("ozero", 500, 100)
        val recovered = requireNotNull(tracker.observe(active, 4_000).liveTraffic)
        assertEquals(200L, recovered.rxBytes)
        assertEquals(0.0, recovered.rxBps)
        val session = requireNotNull(tracker.observe(idle, 5_000).sessions).single()
        assertEquals(200L, session.rxBytes)
        assertEquals(30L, session.txBytes)
    }

    @Test
    fun `unwritable standalone history reports a precise error and retries when it becomes writable`() {
        val path = Files.createDirectory(directory.resolve("traffic.json"))
        val tracker = tracker(linuxHost = true)
        val active = idle.copy(byeDpiState = DesktopVpnController.State.VERIFIED)
        counters("ozero", 10, 20)
        val failure = tracker.observe(active, 1_000)
        assertTrue(failure.errorChanged)
        assertEquals("Не удалось сохранить историю desktop-сессий.", failure.error)
        assertNotNull(failure.liveTraffic)
        Files.delete(path)
        tracker.observe(active, 2_000)
        counters("ozero", 35, 40)
        tracker.observe(active, 3_000)

        val terminal = tracker.observe(idle, 4_000)
        assertTrue(terminal.errorChanged)
        assertNull(terminal.error)
        val session = requireNotNull(terminal.sessions).single()
        assertEquals(2_000L, session.startedAt)
        assertEquals(25L, session.rxBytes)
        assertEquals(20L, session.txBytes)
    }

    @Test
    fun `an unrecorded WARP run ending during cooldown does not delay the next connection`() {
        val path = Files.createDirectory(directory.resolve("traffic.json"))
        val tracker = tracker(linuxHost = false)
        val active = DesktopWarpConnection.State.VERIFIED
        val first = tracker.observe(warp(active, 1, 1), 1_000)
        assertEquals("Не удалось сохранить WARP-сессию в истории статистики.", first.error)
        Files.delete(path)
        tracker.observe(warp(active, 2, 2), 2_000)
        assertTrue(Files.notExists(path))
        tracker.observe(idle, 3_000)
        tracker.observe(warp(active, 50, 25), 4_000)

        val saved = requireNotNull(tracker.observe(idle, 5_000).sessions).single()
        assertEquals(4_000L, saved.startedAt)
        assertEquals(50L, saved.rxBytes)
        assertEquals(25L, saved.txBytes)
    }

    @Test
    fun `transient WARP start failures are throttled and recover the same run without duplicate history`() {
        val path = Files.createDirectory(directory.resolve("traffic.json"))
        val tracker = tracker(linuxHost = false)
        val active = DesktopWarpConnection.State.VERIFIED
        assertNotNull(tracker.observe(warp(active, 100, 50), 1_000).error)
        assertFalse(tracker.observe(warp(active, 300, 80), 1_250).errorChanged)
        assertNotNull(tracker.observe(warp(active, 400, 90), 3_000).error)

        Files.delete(path)
        tracker.observe(warp(active, 500, null), 4_999)
        assertTrue(Files.notExists(path))
        val retry = tracker.observe(warp(active), 5_000)
        assertTrue(retry.errorChanged)
        assertNull(retry.error)
        assertEquals(1, store.load().size)
        tracker.observe(warp(active, 200, 60), 5_250)
        val saved = requireNotNull(tracker.observe(idle, 6_000).sessions).single()
        assertEquals(1_000L, saved.startedAt)
        assertEquals(6_000L, saved.endedAt)
        assertEquals(400L, saved.rxBytes)
        assertEquals(90L, saved.txBytes)
        assertEquals(listOf(saved), DesktopTrafficStatsStore(path).load())
    }

    @Test
    fun `reconnecting after a failed WARP finish keeps counters status and timestamps on the correct runs`() {
        val tracker = tracker(linuxHost = false)
        val path = directory.resolve("traffic.json")
        val active = DesktopWarpConnection.State.VERIFIED
        tracker.observe(warp(active, 100, 25), 1_000)
        Files.delete(path)
        Files.createDirectory(path)
        assertNotNull(tracker.observe(warp(DesktopWarpConnection.State.FAILED), 2_000).error)
        tracker.observe(idle, 2_100)
        tracker.observe(warp(active, 700, 90), 2_250)
        Files.delete(path)
        tracker.observe(warp(active, 750, 100), 3_750)
        assertTrue(Files.notExists(path))
        tracker.observe(warp(active), 4_000)
        val sessions = requireNotNull(tracker.observe(idle, 4_500).sessions)
        assertEquals(2, sessions.size)
        val (first, second) = sessions
        assertEquals(DesktopSessionStatus.FAILED, first.status)
        assertEquals(2_000L, first.endedAt)
        assertEquals(100L, first.rxBytes)
        assertEquals(25L, first.txBytes)
        assertEquals(DesktopSessionStatus.DISCONNECTED, second.status)
        assertEquals(2_250L, second.startedAt)
        assertEquals(4_500L, second.endedAt)
        assertEquals(750L, second.rxBytes)
        assertEquals(100L, second.txBytes)
        assertEquals(sessions, DesktopTrafficStatsStore(path).load())
    }

    @Test
    fun `windows hosts still record policy sessions without linux counters`() {
        val tracker = tracker(linuxHost = false)
        val verified = idle.copy(
            proxy = idle.proxy.copy(state = DesktopVpnController.State.VERIFIED, engineId = "opera"),
        )
        assertNull(tracker.observe(verified, 1_000).liveTraffic)
        val session = requireNotNull(tracker.observe(idle, 2_000).sessions).single()
        assertEquals("OPERA", session.engineId)
        assertFalse(session.hasTraffic)
    }

    @Test
    fun `an unwritable history reports an error without stopping observation`() {
        Files.createDirectories(directory.resolve("traffic.json"))
        val tracker = tracker(linuxHost = true)
        val update = tracker.observe(warp(DesktopWarpConnection.State.VERIFIED, 1, 1), 1_000)
        assertTrue(update.errorChanged)
        assertNotNull(update.error)
        assertNull(tracker.observe(idle, 2_000).sessions)
    }

    @Test
    fun `partial warp counters do not overwrite a sample and failed checkpoints are retried`() {
        val tracker = tracker(linuxHost = false, checkpointMillis = 1000)
        val active = DesktopWarpConnection.State.VERIFIED
        val path = directory.resolve("traffic.json")
        tracker.observe(warp(active, 100, 50), 1000)
        val initial = Files.readString(path)
        tracker.observe(warp(active, 150, null), 1500)
        assertEquals(initial, Files.readString(path))
        Files.delete(path)
        Files.createDirectory(path)
        val failure = tracker.observe(warp(active, 200, 80), 2000)
        assertTrue(failure.errorChanged)
        assertNotNull(failure.error)
        Files.delete(path)
        val coolingDown = tracker.observe(warp(active, 250, 90), 2250)
        assertFalse(coolingDown.errorChanged)
        assertTrue(Files.notExists(path))
        tracker.observe(warp(active, 500, null), 3999)
        assertTrue(Files.notExists(path))
        val recovered = tracker.observe(warp(active), 4000)
        assertTrue(Files.isRegularFile(path))
        assertTrue(recovered.errorChanged)
        assertNull(recovered.error)
        val finished = requireNotNull(tracker.observe(idle, 4250).sessions).single()
        assertEquals(250L, finished.rxBytes)
        assertEquals(90L, finished.txBytes)
    }

    @Test
    fun `missing samples do not postpone a WARP checkpoint and unchanged totals need no further write`() {
        val tracker = tracker(linuxHost = false, checkpointMillis = 1000)
        val verified = DesktopWarpConnection.State.VERIFIED
        val path = directory.resolve("traffic.json")
        tracker.observe(warp(verified, 100, 50), 1000)
        tracker.observe(warp(verified, 150, 75), 1250)
        tracker.observe(warp(verified, 999, null), 2000)
        val persisted = JSONObject(Files.readString(path)).getJSONArray("sessions").getJSONObject(0)
        assertEquals(150L, persisted.getLong("rxBytes"))
        assertEquals(75L, persisted.getLong("txBytes"))

        val backup = directory.resolve("saved.json")
        Files.move(path, backup)
        Files.createDirectory(path)
        assertFalse(tracker.observe(warp(verified, 150, 75), 3000).errorChanged)
        Files.delete(path)
        Files.move(backup, path)
        tracker.observe(warp(verified, 200, 100), 3250)
        assertTrue(Files.readString(path).contains("\"rxBytes\":200"))
    }

    @Test
    fun `WARP terminal persistence does not wait for a failed periodic checkpoint cooldown`() {
        val tracker = tracker(linuxHost = false, checkpointMillis = 1000)
        val active = DesktopWarpConnection.State.VERIFIED
        val path = directory.resolve("traffic.json")
        tracker.observe(warp(active, 100, 50), 1000)
        Files.delete(path)
        Files.createDirectory(path)
        assertNotNull(tracker.observe(warp(active, 200, 80), 2000).error)
        Files.delete(path)
        tracker.observe(warp(active, 250, 90), 2250)
        assertTrue(Files.notExists(path))

        val stopped = tracker.observe(idle, 2300)
        val saved = DesktopTrafficStatsStore(path).load().single()
        assertEquals(saved, requireNotNull(stopped.sessions).single())
        assertEquals(2300L, saved.endedAt)
        assertEquals(250L, saved.rxBytes)
        assertEquals(90L, saved.txBytes)
    }

    @Test
    fun `recovered WARP checkpoint does not erase an unrelated recorder error`() {
        val tracker = tracker(linuxHost = false, checkpointMillis = 1000)
        val active = warp(DesktopWarpConnection.State.VERIFIED, 100, 50)
        val path = directory.resolve("traffic.json")
        tracker.observe(active, 1000)
        Files.delete(path)
        Files.createDirectory(path)
        assertNotNull(tracker.observe(active, 2000).error)
        val simultaneous = active.copy(byeDpiState = DesktopVpnController.State.VERIFIED)
        assertEquals("Не удалось сохранить историю desktop-сессий.", tracker.observe(simultaneous, 2250).error)

        Files.delete(path)
        val recovered = tracker.observe(active, 4000)
        assertTrue(Files.isRegularFile(path))
        assertFalse(recovered.errorChanged)
    }
}
