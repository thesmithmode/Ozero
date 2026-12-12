package ru.ozero.enginesingbox

import java.io.File
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SingboxRuntimeCheckpointStorePersistenceTest {
    @TempDir
    lateinit var directory: File

    @Test
    fun `missing and empty checkpoint files read as no persisted entries`() {
        assertEquals(emptyList(), SingboxRuntimeCheckpointStore.read(directory, 42))

        File(directory, "runtime-checkpoints.log").writeBytes(byteArrayOf())

        assertEquals(emptyList(), SingboxRuntimeCheckpointStore.read(directory, 42))
    }

    @Test
    fun `corrupt journal content is ignored when it has no process record prefix`() {
        File(directory, "runtime-checkpoints.log").writeBytes(
            byteArrayOf(0xff.toByte(), 0x0a, 'x'.code.toByte(), '|'.code.toByte()),
        )

        assertEquals(emptyList(), SingboxRuntimeCheckpointStore.read(directory, 42))
    }

    @Test
    fun `record defaults timestamp and persists checkpoint in readable format`() {
        val beforeWrite = System.currentTimeMillis()
        SingboxRuntimeCheckpointStore.record(directory, "startup ready", pid = 42)
        val afterWrite = System.currentTimeMillis()

        val checkpoint = SingboxRuntimeCheckpointStore.read(directory, 42).single()
        val fields = checkpoint.split('|', limit = 3)

        assertEquals(3, fields.size)
        assertEquals("42", fields[0])
        assertTrue(fields[1].toLong() in beforeWrite..afterWrite)
        assertEquals("startup ready", fields[2])
    }

    @Test
    fun `read filters checkpoint records by process id`() {
        SingboxRuntimeCheckpointStore.record(directory, "first", timestamp = 1, pid = 42)
        SingboxRuntimeCheckpointStore.record(directory, "other process", timestamp = 2, pid = 99)
        SingboxRuntimeCheckpointStore.record(directory, "second", timestamp = 3, pid = 42)

        assertEquals(
            listOf("42|1|first", "42|3|second"),
            SingboxRuntimeCheckpointStore.read(directory, 42),
        )
    }

    @Test
    fun `record sanitizes multiline secret and caps persisted message length`() {
        SingboxRuntimeCheckpointStore.record(
            directory = directory,
            message = "ready\n token=secret ${"x".repeat(1_100)}",
            timestamp = 7,
            pid = 42,
        )

        val checkpoint = SingboxRuntimeCheckpointStore.read(directory, 42).single()
        assertEquals("42|7|" + ("ready token=<redacted-token> " + "x".repeat(1_100)).take(1_000), checkpoint)
        assertTrue(checkpoint.length <= 1_020)
        assertTrue('\n' !in checkpoint)
    }

    @Test
    fun `rotation starts only after the byte limit and replaces the temporary file`() {
        val journal = File(directory, "runtime-checkpoints.log")
        val replacement = File(directory, "runtime-checkpoints.log.tmp")
        val line = "42|1|ready\n"
        val prefix = "9|0|"
        journal.writeText(prefix + "x".repeat(64 * 1024 - prefix.length - 1 - line.length) + "\n")
        replacement.writeText("unused")

        SingboxRuntimeCheckpointStore.record(directory, "ready", timestamp = 1, pid = 42)

        assertEquals(65_536L, journal.length())
        assertEquals("unused", replacement.readText())

        SingboxRuntimeCheckpointStore.record(directory, "done", timestamp = 2, pid = 42)

        assertTrue(!replacement.exists())
        assertEquals(listOf("42|1|ready", "42|2|done"), SingboxRuntimeCheckpointStore.read(directory, 42))
    }

    @Test
    fun `oversized journal rotates to the most recent 64 checkpoints`() {
        repeat(66) { index ->
            SingboxRuntimeCheckpointStore.record(
                directory = directory,
                message = "checkpoint-$index ${"x".repeat(1_000)}",
                timestamp = index.toLong(),
                pid = 42,
            )
        }

        val checkpoints = SingboxRuntimeCheckpointStore.read(directory, 42)
        val file = File(directory, "runtime-checkpoints.log")

        assertEquals(64, checkpoints.size)
        assertTrue(checkpoints.first().contains("checkpoint-2"))
        assertTrue(checkpoints.last().contains("checkpoint-65"))
        assertTrue(file.length() < 64 * 1024L)
        assertTrue(checkpoints.all { it.length <= 1_020 })
    }
}
