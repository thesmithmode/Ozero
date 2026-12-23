package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopTrafficSessionRecorderTest {
    @TempDir
    lateinit var temporaryDirectory: Path

    @Test
    fun `records a desktop engine session without inventing traffic counters`() {
        val store = DesktopTrafficStatsStore(temporaryDirectory.resolve("traffic.json"))
        val recorder = DesktopTrafficSessionRecorder(store)

        assertFalse(recorder.observe(listOf(observation(DesktopTrafficSessionPhase.STARTING)), now = 1_000L))
        assertFalse(recorder.observe(listOf(observation(DesktopTrafficSessionPhase.ACTIVE)), now = 2_000L))
        assertFalse(recorder.observe(listOf(observation(DesktopTrafficSessionPhase.STOPPING)), now = 4_000L))
        assertTrue(recorder.observe(listOf(observation(DesktopTrafficSessionPhase.STOPPED)), now = 7_000L))

        val session = store.load().single()
        assertEquals("SINGBOX", session.engineId)
        assertEquals(2_000L, session.startedAt)
        assertEquals(7_000L, session.endedAt)
        assertEquals(5_000L, session.durationMs)
        assertNull(session.rxBytes)
        assertNull(session.txBytes)
        assertEquals(DesktopSessionStatus.DISCONNECTED, session.status)
    }

    @Test
    fun `marks a desktop engine session failed when its runtime fails`() {
        val store = DesktopTrafficStatsStore(temporaryDirectory.resolve("traffic.json"))
        val recorder = DesktopTrafficSessionRecorder(store)

        recorder.observe(
            listOf(observation(DesktopTrafficSessionPhase.ACTIVE).copy(receivedBytes = 120L, sentBytes = 45L)),
            now = 2_000L,
        )
        assertTrue(recorder.observe(listOf(observation(DesktopTrafficSessionPhase.FAILED)), now = 5_000L))

        val session = store.load().single()
        assertEquals(3_000L, session.durationMs)
        assertEquals(120L, session.rxBytes)
        assertEquals(45L, session.txBytes)
        assertEquals(DesktopSessionStatus.FAILED, session.status)
    }

    @Test
    fun `stores only counters supplied by the active engine observation`() {
        val store = DesktopTrafficStatsStore(temporaryDirectory.resolve("traffic.json"))
        val recorder = DesktopTrafficSessionRecorder(store)

        recorder.observe(
            listOf(observation(DesktopTrafficSessionPhase.ACTIVE).copy(receivedBytes = 120L, sentBytes = 45L)),
            now = 2_000L,
        )
        recorder.observe(listOf(observation(DesktopTrafficSessionPhase.ACTIVE)), now = 3_000L)
        recorder.observe(listOf(observation(DesktopTrafficSessionPhase.STOPPED)), now = 4_000L)

        val session = store.load().single()
        assertEquals(120L, session.rxBytes)
        assertEquals(45L, session.txBytes)
    }

    @Test
    fun `rejects incomplete and negative counters before creating a session`() {
        val file = temporaryDirectory.resolve("invalid-traffic.json")
        val store = DesktopTrafficStatsStore(file)
        val recorder = DesktopTrafficSessionRecorder(store)
        val invalidObservations = listOf(
            observation(DesktopTrafficSessionPhase.ACTIVE).copy(receivedBytes = 1L),
            observation(DesktopTrafficSessionPhase.ACTIVE).copy(sentBytes = 1L),
            observation(DesktopTrafficSessionPhase.ACTIVE).copy(receivedBytes = -1L, sentBytes = 0L),
            observation(DesktopTrafficSessionPhase.ACTIVE).copy(receivedBytes = 0L, sentBytes = -1L),
        )

        invalidObservations.forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) {
                recorder.observe(listOf(invalid), now = 2_000L)
            }
        }

        assertTrue(Files.notExists(file))
        assertEquals(emptyList<DesktopTrafficSession>(), store.load())
    }

    @Test
    fun `records observed zero counters instead of treating them as unavailable`() {
        val store = DesktopTrafficStatsStore(temporaryDirectory.resolve("zero-traffic.json"))
        val recorder = DesktopTrafficSessionRecorder(store)
        val zeroTraffic = observation(DesktopTrafficSessionPhase.ACTIVE).copy(receivedBytes = 0L, sentBytes = 0L)

        recorder.observe(listOf(zeroTraffic), now = 2_000L)
        recorder.observe(listOf(observation(DesktopTrafficSessionPhase.STOPPED)), now = 4_000L)

        val session = store.load().single()
        assertEquals(0L, session.rxBytes)
        assertEquals(0L, session.txBytes)
        assertEquals(2_000L, session.startedAt)
        assertEquals(4_000L, session.endedAt)
    }

    @Test
    fun `caches traffic between observations and flushes totals at checkpoint cadence`() {
        val file = temporaryDirectory.resolve("traffic-checkpoint.json")
        val store = DesktopTrafficStatsStore(file)
        val recorder = DesktopTrafficSessionRecorder(store)

        recorder.observe(
            listOf(observation(DesktopTrafficSessionPhase.ACTIVE).copy(receivedBytes = 10L, sentBytes = 20L)),
            now = 1_000L,
        )
        recorder.observe(
            listOf(observation(DesktopTrafficSessionPhase.ACTIVE).copy(receivedBytes = 30L, sentBytes = 50L)),
            now = 5_000L,
        )
        assertTrue(Files.readString(file).contains("\"rxBytes\":null"))

        recorder.observe(
            listOf(observation(DesktopTrafficSessionPhase.ACTIVE).copy(receivedBytes = 60L, sentBytes = 80L)),
            now = 16_000L,
        )

        val saved = store.load().single()
        assertEquals(60L, saved.rxBytes)
        assertEquals(80L, saved.txBytes)
    }

    @Test
    fun `unchanged traffic needs no disk write but a changed checkpoint still retries after failure`() {
        val file = temporaryDirectory.resolve("checkpoint.json")
        val backup = temporaryDirectory.resolve("saved-checkpoint.json")
        val store = DesktopTrafficStatsStore(file)
        val recorder = DesktopTrafficSessionRecorder(store, checkpointIntervalMs = 1_000L)
        val steady = observation(DesktopTrafficSessionPhase.ACTIVE).copy(receivedBytes = 12L, sentBytes = 7L)
        recorder.observe(listOf(steady), now = 1_000L)
        recorder.observe(listOf(steady), now = 2_000L)
        assertEquals(12L, store.load().single().rxBytes)

        Files.move(file, backup)
        Files.createDirectory(file)
        // A stable connection has nothing to write: an unavailable save destination is not a traffic error yet.
        assertFalse(recorder.observe(listOf(steady), now = 3_000L))
        val changed = steady.copy(receivedBytes = 14L)
        assertThrows(IOException::class.java) { recorder.observe(listOf(changed), now = 4_000L) }
        Files.delete(file)
        Files.move(backup, file)
        recorder.observe(listOf(changed), now = 4_250L)
        assertTrue(Files.readString(file).contains("\"rxBytes\":14"))
        recorder.finishAllSessions(endedAt = 5_000L, failed = false)
        val recorded = DesktopTrafficStatsStore(file).load().single()
        assertEquals(14L, recorded.rxBytes)
        assertEquals(7L, recorded.txBytes)
        assertEquals(DesktopSessionStatus.DISCONNECTED, recorded.status)
    }

    @Test
    fun `engine change ends the prior source session and starts fresh traffic totals`() {
        val store = DesktopTrafficStatsStore(temporaryDirectory.resolve("traffic-engine-switch.json"))
        val recorder = DesktopTrafficSessionRecorder(store)

        recorder.observe(
            listOf(observation(DesktopTrafficSessionPhase.ACTIVE).copy(receivedBytes = 20L, sentBytes = 10L)),
            now = 1_000L,
        )
        recorder.observe(
            listOf(observation(DesktopTrafficSessionPhase.ACTIVE).copy(receivedBytes = 55L, sentBytes = 35L)),
            now = 2_000L,
        )
        recorder.observe(
            listOf(
                observation(DesktopTrafficSessionPhase.ACTIVE).copy(
                    engineId = "PROXY",
                    receivedBytes = 5L,
                    sentBytes = 7L,
                ),
            ),
            now = 3_000L,
        )
        recorder.observe(
            listOf(
                observation(DesktopTrafficSessionPhase.STOPPED).copy(
                    engineId = "PROXY",
                ),
            ),
            now = 4_000L,
        )

        val sessions = store.load()
        assertEquals(listOf("SINGBOX", "PROXY"), sessions.map { it.engineId })
        assertEquals(listOf(55L, 5L), sessions.map { it.rxBytes })
        assertEquals(listOf(35L, 7L), sessions.map { it.txBytes })
        assertEquals(
            listOf(DesktopSessionStatus.DISCONNECTED, DesktopSessionStatus.DISCONNECTED),
            sessions.map { it.status },
        )
    }

    @Test
    fun `shutdown flushes pending traffic before ending active sessions`() {
        val store = DesktopTrafficStatsStore(temporaryDirectory.resolve("traffic-shutdown.json"))
        val recorder = DesktopTrafficSessionRecorder(store)
        recorder.observe(
            listOf(observation(DesktopTrafficSessionPhase.ACTIVE).copy(receivedBytes = 30L, sentBytes = 20L)),
            now = 1_000L,
        )

        recorder.finishAllSessions(endedAt = 3_000L, failed = false)

        val session = store.load().single()
        assertEquals(30L, session.rxBytes)
        assertEquals(20L, session.txBytes)
        assertEquals(DesktopSessionStatus.DISCONNECTED, session.status)
    }

    @Test
    fun `a failed history write cannot merge the next connection into the failed session`() {
        val file = temporaryDirectory.resolve("traffic.json")
        val backup = temporaryDirectory.resolve("saved.json")
        val store = DesktopTrafficStatsStore(file)
        val recorder = DesktopTrafficSessionRecorder(store)
        val active = observation(DesktopTrafficSessionPhase.ACTIVE)
        recorder.observe(listOf(active.copy(receivedBytes = 100, sentBytes = 200)), now = 1_000)

        Files.move(file, backup)
        Files.createDirectory(file)
        assertThrows(IOException::class.java) {
            recorder.observe(listOf(observation(DesktopTrafficSessionPhase.FAILED)), now = 2_000)
        }
        Files.delete(file)
        Files.move(backup, file)

        assertTrue(recorder.observe(listOf(active.copy(receivedBytes = 5, sentBytes = 9)), now = 4_000))
        recorder.finishAllSessions(endedAt = 5_000, failed = false)
        val history = DesktopTrafficStatsStore(file).load()
        assertEquals(listOf(1_000L, 4_000L), history.map { it.startedAt })
        assertEquals(listOf(2_000L, 5_000L), history.map { it.endedAt })
        assertEquals(listOf(DesktopSessionStatus.FAILED, DesktopSessionStatus.DISCONNECTED), history.map { it.status })
        assertEquals(listOf(100L, 5L), history.map { it.rxBytes })
        assertEquals(listOf(200L, 9L), history.map { it.txBytes })
    }

    @Test
    fun `shutdown retry does not replace a recorded failure with a clean exit`() {
        val file = temporaryDirectory.resolve("traffic.json")
        val backup = temporaryDirectory.resolve("saved.json")
        val store = DesktopTrafficStatsStore(file)
        val recorder = DesktopTrafficSessionRecorder(store)
        val a = observation(DesktopTrafficSessionPhase.ACTIVE)
        val b = a.copy(sourceId = "proxy", engineId = "PROXY")
        recorder.observe(listOf(a, b), now = 1_000)

        Files.move(file, backup)
        Files.createDirectory(file)
        assertThrows(IOException::class.java) {
            recorder.observe(listOf(a.copy(phase = DesktopTrafficSessionPhase.FAILED), b), now = 2_000)
        }
        Files.delete(file)
        Files.move(backup, file)
        recorder.finishAllSessions(endedAt = 7_000, failed = false)
        val history = DesktopTrafficStatsStore(file).load().associateBy { it.engineId }
        assertEquals(2_000L, history.getValue("SINGBOX").endedAt)
        assertEquals(DesktopSessionStatus.FAILED, history.getValue("SINGBOX").status)
        assertEquals(7_000L, history.getValue("PROXY").endedAt)
        assertEquals(DesktopSessionStatus.DISCONNECTED, history.getValue("PROXY").status)
    }

    private fun observation(phase: DesktopTrafficSessionPhase) =
        DesktopTrafficSessionObservation("singbox", "SINGBOX", phase)
}
