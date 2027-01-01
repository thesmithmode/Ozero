package ru.ozero.app.logging

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.RandomAccessFile
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LogRotationRecoveryTest {
    @TempDir lateinit var dir: File

    @BeforeEach
    fun reset() = LogFileStore.resetForTest()

    @Test
    fun `blocked rotation retains records and succeeds after lock and archive obstruction clear`() {
        val context = mockk<Context>()
        every { context.filesDir } returns dir
        val target = requireNotNull(LogFileStore.init(context))
        val archive = requireNotNull(LogFileStore.prev())
        RandomAccessFile(target, "rw").use {
            it.setLength(LogFileStore.MAX_BYTES)
            it.seek(LogFileStore.MAX_BYTES - 1)
            it.writeByte('\n'.code)
        }
        val lock = File(target.parentFile, ".ozero.log.lock")
        RandomAccessFile(lock, "rw").use { holder ->
            holder.channel.lock().use {
                UnifiedLogger.writeRawSync("first")
                assertTrue(target.length() > LogFileStore.MAX_BYTES)
                assertFalse(archive.exists())
            }
        }

        assertTrue(archive.mkdir())
        val obstruction = File(archive, "occupied").apply { writeText("keep") }
        UnifiedLogger.writeRawSync("second")
        assertEquals("keep", obstruction.readText())
        assertTrue(target.length() > LogFileStore.MAX_BYTES)
        assertTrue(obstruction.delete())
        assertTrue(archive.delete())

        LogFileStore.rotateIfTooLarge(target)
        UnifiedLogger.writeRawSync("third")
        assertEquals("first\nsecond\nthird\n", UnifiedLogger.readTail(19))
        assertEquals("third\n", target.readText())
    }
}
