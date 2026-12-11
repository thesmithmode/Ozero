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
        assertTrue(checkpoints.all { it.length() <= 1_020 })
    }
}
