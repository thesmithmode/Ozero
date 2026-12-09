package ru.ozero.desktop.settings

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

    private fun observation(phase: DesktopTrafficSessionPhase) =
        DesktopTrafficSessionObservation("singbox", "SINGBOX", phase)
}
