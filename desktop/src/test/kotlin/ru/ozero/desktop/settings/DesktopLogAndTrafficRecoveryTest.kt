package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopLogAndTrafficRecoveryTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `failure logs handle blank components and redact malformed and hostless URLs`() {
        val store = DesktopLogStore(directory.resolve("desktop.log"))
        store.append(DesktopLogStore.Level.INFO, "\n", "   ")
        val error = IOException("https://[bad/private-a file:///private-b https://node.example/private-c")
        store.appendCaughtFailure("test", "request", error)
        val lines = store.readRecent()
        assertTrue(lines.first().endsWith("INFO [Desktop] (empty)"))
        val last = lines.last()
        assertTrue("<redacted-uri> <redacted-uri> https srv#" in last)
        assertFalse("private-" in last)
        assertFalse("node.example" in last)
    }

    @Test
    fun `failure traversal deduplicates cycles and limits deep stacks without extra cause records`() {
        val store = DesktopLogStore(directory.resolve("desktop.log"))
        val root = IOException("root")
        val shared = IOException("shared", root)
        root.initCause(shared)
        root.addSuppressed(shared)
        root.stackTrace = emptyArray()
        shared.stackTrace = emptyArray()
        store.appendFailure("test", "cycle", root)
        assertEquals(3, store.readRecent().size)
        store.clear()

        val stack = Array(30) { StackTraceElement("test.Frame", "run", "File.kt", it) }
        val top = IOException("first").apply { stackTrace = stack }
        repeat(4) { index -> top.addSuppressed(IOException("child-$index").apply { stackTrace = stack }) }
        store.appendFailure("test", "bounded", top)
        val lines = store.readRecent()
        assertEquals(81, lines.size)
        assertTrue(lines.any { "child-2" in it })
        assertFalse(lines.any { "child-3" in it })
        assertTrue(lines.last().endsWith("File.kt:3)"))
    }

    @Test
    fun `failed interrupted-session recovery retries once the history file becomes writable`() {
        val file = directory.resolve("history.json")
        val id = DesktopTrafficStatsStore(file) { 10L }.startSession("warp")
        val saved = directory.resolve("original")
        var attempt = 0
        val reopened = DesktopTrafficStatsStore(file) {
            if (++attempt == 1) {
                Files.move(file, saved)
                Files.createDirectory(file)
            }
            50L
        }
        assertThrows(IOException::class.java) { reopened.load() }
        Files.delete(file)
        Files.move(saved, file)
        val recovered = reopened.load().single()
        assertEquals(id, recovered.id)
        assertEquals(DesktopSessionStatus.FAILED, recovered.status)
        assertEquals(40L, recovered.durationMs)
        assertEquals(2, attempt)
        assertEquals(recovered, DesktopTrafficStatsStore(file).load().single())
    }

    @Test
    fun `negative timestamps cannot close a running session and upload-only changes survive checkpointing`() {
        val store = DesktopTrafficStatsStore(directory.resolve("history.json"))
        val recorder = DesktopTrafficSessionRecorder(store, checkpointIntervalMs = 10L)
        val active = DesktopTrafficSessionObservation("vpn", "warp", DesktopTrafficSessionPhase.ACTIVE, 10, 5)
        assertThrows(IllegalArgumentException::class.java) { recorder.observe(listOf(active), -1) }
        assertTrue(store.load().isEmpty())
        recorder.observe(listOf(active), 0)
        recorder.observe(emptyList(), 10)
        recorder.observe(listOf(active), 11)
        recorder.observe(listOf(active.copy(sentBytes = 9)), 12)
        assertThrows(IllegalArgumentException::class.java) { recorder.finishAllSessions(-1, false) }
        assertEquals(DesktopSessionStatus.RUNNING, store.load().single().status)
        recorder.finishAllSessions(15, false)
        val session = store.load().single()
        assertEquals(10L, session.rxBytes)
        assertEquals(9L, session.txBytes)
        assertEquals(15L, session.durationMs)
    }

    @Test
    fun `nonadvancing timestamps and reset transmit counters never inflate a speed sample`() {
        val history = DesktopSpeedHistory()
        history.record(1000, 100, 100)
        assertTrue(history.record(1000, 2000, 2000).samples.isEmpty())
        assertTrue(history.record(900, 0, 0).samples.isEmpty())
        assertEquals(100.0, history.record(2000, 200, 200).rxBps)
        val reset = history.record(3000, 250, 1)
        assertEquals(0.0, reset.txBps)
        assertEquals(1, reset.samples.size)
        val next = history.record(4000, 260, 3)
        assertEquals(10.0, next.rxBps)
        assertEquals(2.0, next.txBps)
    }
}
