package ru.ozero.desktop.session

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.linux.DesktopLinuxTrafficSampler
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopSessionStatus
import ru.ozero.desktop.settings.DesktopSpeedHistory
import ru.ozero.desktop.settings.DesktopTrafficSessionObservation
import ru.ozero.desktop.settings.DesktopTrafficSessionPhase
import ru.ozero.desktop.settings.DesktopTrafficStatsStore
import ru.ozero.desktop.vpn.core.DesktopVpnController.State
import ru.ozero.desktop.vpn.windows.WindowsInterfaceCounters
import ru.ozero.desktop.vpn.windows.WindowsTunTrafficSampler

class DesktopMeasuredDurationBoundariesTest {
    @TempDir lateinit var directory: Path
    private val file get() = directory.resolve("traffic.json")
    private val backup get() = directory.resolve("saved.json")

    @Test
    fun recorderRetainsFirstTerminalElapsedAcrossFailedWriteAndReconnect() {
        val store = DesktopTrafficStatsStore(file)
        val recorder = store.sessionRecorder()
        recorder.observe(listOf(active()), 100_000L, 1_000L)
        failWrites()
        assertThrows(IOException::class.java) {
            recorder.observe(listOf(active().copy(phase = DesktopTrafficSessionPhase.FAILED)), 50_000L, 6_000L)
        }
        restoreWrites()
        recorder.observe(listOf(active().copy(receivedBytes = 20L, sentBytes = 9L)), 160_000L, 10_000L)
        recorder.finishAllSessions(90_000L, false, 15_000L)
        val rows = DesktopTrafficStatsStore(file).load()
        assertEquals(listOf(100_000L, 160_000L), rows.map { it.startedAt })
        assertEquals(listOf(100_000L, 160_000L), rows.map { it.endedAt })
        assertEquals(listOf(5_000L, 5_000L), rows.map { it.durationMs })
        assertEquals(listOf(DesktopSessionStatus.FAILED, DesktopSessionStatus.DISCONNECTED), rows.map { it.status })
        assertEquals(listOf(10L, 20L), rows.map { it.rxBytes })
        assertEquals(listOf(5L, 9L), rows.map { it.txBytes })
    }

    @Test
    fun warpRetainsFirstTerminalElapsedAcrossFailedWriteAndReconnect() {
        val store = DesktopTrafficStatsStore(file)
        val tracker = tracker(store)
        tracker.observe(warp(DesktopWarpConnection.State.VERIFIED, 10, 5), 100_000L, 1_000L)
        failWrites()
        assertNotNull(tracker.observe(warp(DesktopWarpConnection.State.FAILED), 50_000L, 6_000L).error)
        restoreWrites()
        tracker.observe(warp(DesktopWarpConnection.State.VERIFIED, 20, 9), 160_000L, 10_000L)
        tracker.observe(warp(DesktopWarpConnection.State.STOPPED), 90_000L, 15_000L)
        val rows = DesktopTrafficStatsStore(file).load()
        assertEquals(listOf(100_000L, 160_000L), rows.map { it.startedAt })
        assertEquals(listOf(100_000L, 160_000L), rows.map { it.endedAt })
        assertEquals(listOf(5_000L, 5_000L), rows.map { it.durationMs })
        assertEquals(listOf(DesktopSessionStatus.FAILED, DesktopSessionStatus.DISCONNECTED), rows.map { it.status })
        assertEquals(listOf(10L, 20L), rows.map { it.rxBytes })
        assertEquals(listOf(5L, 9L), rows.map { it.txBytes })
    }

    @Test
    fun normalQuitFinalizesBothMeasuredOwnersAtOneBoundary() {
        val store = DesktopTrafficStatsStore(file)
        val tracker = tracker(store)
        tracker.observe(warp(DesktopWarpConnection.State.VERIFIED, 10, 5), 100_000L, 1_000L)
        store.sessionRecorder().observe(listOf(active()), 110_000L, 3_000L)
        store.finishOnShutdown(failed = false, endedAt = 70_000L, elapsedEndedAt = 10_000L)
        val rows = DesktopTrafficStatsStore(file).load().associateBy { it.engineId }
        assertEquals(9_000L, rows.getValue("WARP").durationMs)
        assertEquals(7_000L, rows.getValue("SINGBOX").durationMs)
        assertEquals(100_000L, rows.getValue("WARP").endedAt)
        assertEquals(110_000L, rows.getValue("SINGBOX").endedAt)
        assertEquals(setOf(DesktopSessionStatus.DISCONNECTED), rows.values.map { it.status }.toSet())
    }

    @Test
    fun failedBulkShutdownKeepsFirstKnownBoundaryAndDoesNotApplyItToANewRow() {
        val store = DesktopTrafficStatsStore(file)
        val tracker = tracker(store)
        tracker.observe(warp(DesktopWarpConnection.State.VERIFIED, 10, 5), 100_000L, 1_000L)
        failWrites()
        assertThrows(IOException::class.java) {
            store.finishOnShutdown(failed = false, endedAt = 60_000L, elapsedEndedAt = 6_000L)
        }
        restoreWrites()
        val later = store.startSession("FPTN", 160_000L, elapsedStartedAt = 8_000L)
        store.finishOnShutdown(failed = true, endedAt = 165_000L, elapsedEndedAt = 10_000L)
        val rows = DesktopTrafficStatsStore(file).load().associateBy { it.engineId }
        assertEquals(5_000L, rows.getValue("WARP").durationMs)
        assertEquals(100_000L, rows.getValue("WARP").endedAt)
        assertEquals(DesktopSessionStatus.DISCONNECTED, rows.getValue("WARP").status)
        assertEquals(later, rows.getValue("FPTN").id)
        assertEquals(2_000L, rows.getValue("FPTN").durationMs)
        assertEquals(165_000L, rows.getValue("FPTN").endedAt)
        assertEquals(DesktopSessionStatus.FAILED, rows.getValue("FPTN").status)
    }

    @Test
    fun earlierObservedWarpTerminalBeatsLaterRetryShutdownBoundary() {
        val store = DesktopTrafficStatsStore(file)
        val tracker = tracker(store)
        tracker.observe(warp(DesktopWarpConnection.State.VERIFIED, 10, 5), 100_000L, 1_000L)
        failWrites()
        assertNotNull(tracker.observe(warp(DesktopWarpConnection.State.FAILED), 50_000L, 6_000L).error)
        assertThrows(IOException::class.java) {
            store.finishOnShutdown(failed = false, endedAt = 160_000L, elapsedEndedAt = 10_000L)
        }
        restoreWrites()
        store.finishOnShutdown(failed = false, endedAt = 165_000L, elapsedEndedAt = 15_000L)
        val row = DesktopTrafficStatsStore(file).load().single()
        assertEquals(5_000L, row.durationMs)
        assertEquals(100_000L, row.endedAt)
        assertEquals(DesktopSessionStatus.FAILED, row.status)
        assertEquals(10L, row.rxBytes)
        assertEquals(5L, row.txBytes)
    }

    @Test
    fun zeroAndNegativeElapsedOriginsAreNotMissingAnchors() {
        val store = DesktopTrafficStatsStore(file)
        val negative = store.startSession("WARP", 100_000L, elapsedStartedAt = -5_000L)
        store.finishSession(negative, 30_000L, elapsedEndedAt = -1_000L)
        val zero = store.startSession("FPTN", 200_000L, elapsedStartedAt = 0L)
        store.finishSession(zero, 280_000L, elapsedEndedAt = 4_000L)
        assertEquals(listOf(4_000L, 4_000L), DesktopTrafficStatsStore(file).load().map { it.durationMs })
    }

    @Test
    fun interruptedProcessUsesCalendarFallbackAndDoesNotRewriteCompletedDuration() {
        val store = DesktopTrafficStatsStore(file)
        val completed = store.startSession("WARP", 100_000L, elapsedStartedAt = 1_000L)
        store.finishSession(completed, 50_000L, false, elapsedEndedAt = 6_000L)
        val interrupted = store.startSession("FPTN", 110_000L, elapsedStartedAt = 7_000L)
        val rows = DesktopTrafficStatsStore(file) { 113_000L }.load().associateBy { it.id }
        assertEquals(5_000L, rows.getValue(completed).durationMs)
        assertEquals(100_000L, rows.getValue(completed).endedAt)
        assertEquals(3_000L, rows.getValue(interrupted).durationMs)
        assertEquals(113_000L, rows.getValue(interrupted).endedAt)
        assertEquals(DesktopSessionStatus.FAILED, rows.getValue(interrupted).status)
    }

    @Test
    fun warpStartRetryRetainsFirstObservedWallAndElapsed() {
        Files.createDirectory(file)
        val store = DesktopTrafficStatsStore(file)
        val tracker = tracker(store)
        val first = warp(DesktopWarpConnection.State.VERIFIED, 10, 5)
        assertNotNull(tracker.observe(first, 100_000L, 1_000L).error)
        Files.delete(file)
        tracker.observe(first, 160_000L, 4_000L)
        tracker.observe(warp(DesktopWarpConnection.State.STOPPED), 90_000L, 6_000L)
        val row = DesktopTrafficStatsStore(file).load().single()
        assertEquals(100_000L, row.startedAt)
        assertEquals(100_000L, row.endedAt)
        assertEquals(5_000L, row.durationMs)
    }

    @Test
    fun recorderStartRetryRetainsExistingAdmittedRowBoundary() {
        Files.createDirectory(file)
        val store = DesktopTrafficStatsStore(file)
        val recorder = store.sessionRecorder()
        assertThrows(IOException::class.java) { recorder.observe(listOf(active()), 100_000L, 1_000L) }
        Files.delete(file)
        recorder.observe(listOf(active()), 160_000L, 4_000L)
        recorder.observe(listOf(active().copy(phase = DesktopTrafficSessionPhase.STOPPED)), 90_000L, 6_000L)
        val row = DesktopTrafficStatsStore(file).load().single()
        assertEquals(160_000L, row.startedAt)
        assertEquals(160_000L, row.endedAt)
        assertEquals(2_000L, row.durationMs)
    }

    @Test
    fun warpElapsedRemainsWithTheSameOwnerWhenItsWindowsMeasurementSourceChanges() {
        val store = DesktopTrafficStatsStore(file)
        val sampler = WindowsTunTrafficSampler(
            isWindowsHost = { true },
            readCounters = { WindowsInterfaceCounters(10, 7, 500, 250) },
        )
        val tracker = DesktopTrafficHistoryTracker(
            store = store, recorder = store.sessionRecorder(),
            byeDpi = object : DesktopByeDpiTrafficSource {
                override val selectedEngineId: String? = null
                override val tunnelInterfaceName = "unused-fixture"
            },
            linuxHost = false,
            windowsHost = true,
            sampler = DesktopLinuxTrafficSampler(directory.resolve("fixture-net")),
            windowsSampler = sampler,
        )
        val running = warp(DesktopWarpConnection.State.VERIFIED, 100, 50)
        val first = requireNotNull(tracker.observe(running, 100_000L, 0L).liveTraffic)
        val id = store.load().single().id
        val routed = running.copy(proxy = running.proxy.copy(state = State.VERIFIED, engineId = "warp"))
        val changed = requireNotNull(tracker.observe(routed, 30_000L, 5_000L).liveTraffic)
        // Chart switched measurement source; actual WARP run did not reconnect.
        assertEquals(100_000L, first.sessionStartMs)
        assertEquals(30_000L, changed.sessionStartMs)
        assertEquals(0L, first.sessionElapsedStartMs)
        assertEquals(0L, changed.sessionElapsedStartMs)
        assertEquals(id, store.load().single().id)
        tracker.observe(routed.copy(warp = idleSnapshots().warp, proxy = idleSnapshots().proxy), 35_000L, 10_000L)
        val row = DesktopTrafficStatsStore(file).load().single()
        assertEquals(id, row.id)
        assertEquals(10_000L, row.durationMs)
        assertEquals(100_000L, row.endedAt)
    }

    @Test
    fun cachedChartSampleChangesOnlyElapsedAnchorWhenTheOwnerChanges() {
        val history = DesktopSpeedHistory()
        val first = history.recordLive(1_000L, 100L, 50L, 0L)
        val changed = history.recordLive(1_200L, 110L, 55L, 200L)
        assertEquals(first.copy(sessionElapsedStartMs = 200L), changed)
        val next = history.recordLive(2_000L, 200L, 100L, 200L)
        assertEquals(200L, next.sessionElapsedStartMs)
        assertEquals(100.0, next.rxBps)
        assertEquals(50.0, next.txBps)
    }

    @Test
    fun fastWarpReconnectPublishesNewElapsedOwnerBeforeTheNextChartSample() {
        val store = DesktopTrafficStatsStore(file)
        var raw = WindowsInterfaceCounters(10, 7, 500, 250)
        val tracker = DesktopTrafficHistoryTracker(
            store = store,
            recorder = store.sessionRecorder(),
            byeDpi = object : DesktopByeDpiTrafficSource {
                override val selectedEngineId: String? = null
                override val tunnelInterfaceName = "unused-fixture"
            },
            linuxHost = false,
            windowsHost = true,
            sampler = DesktopLinuxTrafficSampler(directory.resolve("fixture-net")),
            windowsSampler = WindowsTunTrafficSampler(isWindowsHost = { true }, readCounters = { raw }),
        )
        val base = warp(DesktopWarpConnection.State.VERIFIED)
        val routed = base.copy(proxy = base.proxy.copy(state = State.VERIFIED, engineId = "warp"))
        val first = requireNotNull(tracker.observe(routed, 1_000L, 0L).liveTraffic)
        val firstId = store.load().single().id
        tracker.observe(routed.copy(warp = idleSnapshots().warp), 1_100L, 100L)
        raw = WindowsInterfaceCounters(10, 7, 510, 255)
        val next = requireNotNull(tracker.observe(routed, 1_200L, 200L).liveTraffic)
        assertEquals(first.copy(sessionElapsedStartMs = 200L), next)
        val sessions = store.load()
        assertEquals(2, sessions.size)
        assertEquals(firstId, sessions.first().id)
        assertEquals(100L, sessions.first().durationMs)
        assertEquals(DesktopSessionStatus.DISCONNECTED, sessions.first().status)
        assertEquals(DesktopSessionStatus.RUNNING, sessions.last().status)
    }

    private fun failWrites() {
        Files.move(file, backup)
        Files.createDirectory(file)
    }

    private fun restoreWrites() {
        Files.delete(file)
        Files.move(backup, file)
    }

    private fun active() = DesktopTrafficSessionObservation(
        "singbox", "SINGBOX", DesktopTrafficSessionPhase.ACTIVE, 10, 5,
    )

    private fun tracker(store: DesktopTrafficStatsStore) = DesktopTrafficHistoryTracker(
        store = store,
        recorder = store.sessionRecorder(),
        byeDpi = object : DesktopByeDpiTrafficSource {
            override val selectedEngineId: String? = null
            override val tunnelInterfaceName = "unused-fixture"
        },
        linuxHost = false, windowsHost = false,
        sampler = DesktopLinuxTrafficSampler(directory.resolve("fixture-net")),
        windowsSampler = WindowsTunTrafficSampler(isWindowsHost = { false }),
    )

    private fun warp(
        state: DesktopWarpConnection.State,
        received: Long? = null,
        sent: Long? = null,
    ): DesktopEngineSnapshots {
        val idle = idleSnapshots()
        return idle.copy(warp = idle.warp.copy(state = state, receivedBytes = received, sentBytes = sent))
    }
}
