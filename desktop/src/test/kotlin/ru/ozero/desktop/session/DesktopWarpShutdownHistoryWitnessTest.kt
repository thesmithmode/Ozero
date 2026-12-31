package ru.ozero.desktop.session

import java.nio.file.Files
import java.nio.file.Path
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.DesktopShutdownSequence
import ru.ozero.desktop.engines.linux.DesktopLinuxTrafficSampler
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopSessionStatus
import ru.ozero.desktop.settings.DesktopTrafficSession
import ru.ozero.desktop.settings.DesktopTrafficStatsStore
import ru.ozero.desktop.vpn.windows.WindowsTunTrafficSampler

class DesktopWarpShutdownHistoryWitnessTest {
    @TempDir
    lateinit var directory: Path

    @ParameterizedTest
    @ValueSource(strings = ["healthy-terminal", "monitor-retry", "shutdown-during-cooldown"])
    fun `shutdown retains the already observed durable WARP failure`(scenario: String) {
        val file = directory.resolve("traffic.json")
        var clock = 1_000L
        val store = DesktopTrafficStatsStore(file, now = { clock })
        val tracker = tracker(store)
        val idle = idleSnapshots()
        val active = DesktopWarpConnection.State.VERIFIED
        tracker.observe(idle.copy(warp = idle.warp.copy(state = active, receivedBytes = 80, sentBytes = 20)), clock)
        clock = 2_000L
        tracker.observe(idle.copy(warp = idle.warp.copy(state = active, receivedBytes = 100, sentBytes = 25)), clock)
        // Start and checkpoint both actually durable before the ordinary failure boundary.
        val original = store.load().single()
        assertEquals(DesktopSessionStatus.RUNNING, original.status)
        assertEquals(1_000L, original.startedAt)
        assertEquals(100L, original.rxBytes)
        assertEquals(25L, original.txBytes)
        val persisted = JSONObject(Files.readString(file)).getJSONArray("sessions").getJSONObject(0)
        assertEquals(original.id, persisted.getString("id"))
        assertEquals("RUNNING", persisted.getString("status"))
        assertEquals(original.startedAt, persisted.getLong("startedAt"))
        assertEquals(original.rxBytes, persisted.getLong("rxBytes"))
        assertEquals(original.txBytes, persisted.getLong("txBytes"))
        val terminalAt = 3_000L
        val terminal = idle.copy(warp = idle.warp.copy(state = DesktopWarpConnection.State.FAILED))
        clock = terminalAt
        if (scenario == "healthy-terminal") {
            val published = tracker.observe(terminal, clock).sessions?.single()
            assertEquals(DesktopSessionStatus.FAILED, published?.status)
            assertEquals(terminalAt, published?.endedAt)
        } else {
            refuseTerminalWrite(file, tracker, terminal, clock, store, original)
            // File is readable again, but an ordinary idle poll remains inside the existing retry cooldown.
            clock = 3_200L
            assertNull(tracker.observe(idle, clock).historyRead)
            assertEquals(original, store.load().single())
            if (scenario == "monitor-retry") {
                clock = 5_000L
                val published = tracker.observe(idle, clock).sessions?.single()
                assertEquals(DesktopSessionStatus.FAILED, published?.status)
                assertEquals(terminalAt, published?.endedAt)
            }
        }

        // Use the actual shutdown sequencer and the exact current Main.kt finalizer operations,
        // with local stop callbacks instead of real engine/OS operations, and a controlled clock.
        clock = if (scenario == "monitor-retry") 5_250L else 3_250L
        val completed = DesktopShutdownSequence(
            stopPolicy = { true },
            stopEngines = listOf({ true }),
            finishTrafficHistory = { stopped ->
                store.sessionRecorder().finishAllSessions(endedAt = clock, failed = !stopped)
                store.finishRunningSessions(failed = !stopped)
            },
        ).stop()
        assertTrue(completed)
        val saved = DesktopTrafficStatsStore(file, now = { 9_000L }).load().single()
        assertEquals(
            original.copy(
                endedAt = terminalAt,
                durationMs = terminalAt - original.startedAt,
                status = DesktopSessionStatus.FAILED,
            ),
            saved,
            "A clean shutdown must not replace a previously observed terminal failure or its timestamp",
        )
    }

    @Test
    fun `shutdown cannot report success while the observed WARP terminal write still fails`() {
        val file = directory.resolve("traffic.json")
        var clock = 1_000L
        val store = DesktopTrafficStatsStore(file, now = { clock })
        val tracker = tracker(store)
        val idle = idleSnapshots()
        val active = idle.copy(
            warp = idle.warp.copy(state = DesktopWarpConnection.State.VERIFIED, receivedBytes = 80, sentBytes = 20),
        )
        tracker.observe(active, clock)
        clock = 2_000L
        tracker.observe(active.copy(warp = active.warp.copy(receivedBytes = 100, sentBytes = 25)), clock)
        val original = store.load().single()
        assertEquals(DesktopSessionStatus.RUNNING, original.status)
        val terminalAt = 3_000L
        val before = Files.readAllBytes(file)
        val parked = directory.resolve("prior-history.json")
        Files.move(file, parked)
        Files.createDirectory(file)
        try {
            clock = terminalAt
            val terminal = idle.copy(warp = idle.warp.copy(state = DesktopWarpConnection.State.FAILED))
            assertTrue(tracker.observe(terminal, clock).errorChanged)
            clock = 3_250L
            assertFalse(shutdown(store, clock))
            assertEquals(original, store.load().single())
            assertArrayEquals(before, Files.readAllBytes(parked))
            val bytes = JSONObject(Files.readString(parked)).getJSONArray("sessions").getJSONObject(0)
            assertEquals("RUNNING", bytes.getString("status"))
            assertEquals(original.id, bytes.getString("id"))
        } finally {
            Files.delete(file)
            Files.move(parked, file)
        }

        clock = 3_500L
        // Still within the monitor cooldown; the explicit shutdown retry must use the observed end.
        assertTrue(shutdown(store, clock))
        val persisted = JSONObject(Files.readString(file)).getJSONArray("sessions").getJSONObject(0)
        assertEquals("FAILED", persisted.getString("status"))
        assertEquals(terminalAt, persisted.getLong("endedAt"))
        assertEquals(terminalAt - original.startedAt, persisted.getLong("durationMs"))
        assertEquals(original.id, persisted.getString("id"))
        val expected = original.copy(
            endedAt = terminalAt,
            durationMs = terminalAt - original.startedAt,
            status = DesktopSessionStatus.FAILED,
        )
        assertEquals(expected, DesktopTrafficStatsStore(file, now = { 9_000L }).load().single())
    }

    private fun shutdown(store: DesktopTrafficStatsStore, clock: Long): Boolean =
        DesktopShutdownSequence(
            stopPolicy = { true },
            stopEngines = listOf({ true }),
            finishTrafficHistory = { stopped ->
                store.sessionRecorder().finishAllSessions(endedAt = clock, failed = !stopped)
                store.finishRunningSessions(failed = !stopped)
            },
        ).stop()

    private fun refuseTerminalWrite(
        file: Path,
        tracker: DesktopTrafficHistoryTracker,
        terminal: DesktopEngineSnapshots,
        now: Long,
        store: DesktopTrafficStatsStore,
        original: DesktopTrafficSession,
    ) {
        val parked = directory.resolve("prior-history.json")
        Files.move(file, parked)
        Files.createDirectory(file)
        try {
            val failure = tracker.observe(terminal, now)
            assertTrue(failure.errorChanged)
            assertNotNull(failure.error)
            assertEquals(original, store.load().single())
        } finally {
            Files.delete(file)
            Files.move(parked, file)
        }
    }

    private fun tracker(store: DesktopTrafficStatsStore) = DesktopTrafficHistoryTracker(
        store = store,
        recorder = store.sessionRecorder(),
        byeDpi = object : DesktopByeDpiTrafficSource {
            override val selectedEngineId = "byedpi"
            override val tunnelInterfaceName = "ozero"
        },
        linuxHost = false,
        sampler = DesktopLinuxTrafficSampler(directory.resolve("net")),
        checkpointMillis = 1_000L,
        windowsHost = false,
        windowsSampler = WindowsTunTrafficSampler(isWindowsHost = { false }),
    )
}
