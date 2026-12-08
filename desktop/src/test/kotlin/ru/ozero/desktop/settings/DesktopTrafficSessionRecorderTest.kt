package ru.ozero.desktop.settings

import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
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

        recorder.observe(listOf(observation(DesktopTrafficSessionPhase.ACTIVE)), now = 2_000L)
        assertTrue(recorder.observe(listOf(observation(DesktopTrafficSessionPhase.FAILED)), now = 5_000L))

        val session = store.load().single()
        assertEquals(3_000L, session.durationMs)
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

    private fun observation(phase: DesktopTrafficSessionPhase) =
        DesktopTrafficSessionObservation("singbox", "SINGBOX", phase)
}
