package ru.ozero.app.logging

import android.content.Context
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import kotlinx.coroutines.CancellationException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.ByteArrayInputStream
import java.io.IOException
import java.lang.ProcessBuilder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LogcatReaderTest {

    @TempDir
    lateinit var tmp: File

    @BeforeEach
    fun setUp() {
        LogFileStore.resetForTest()
    }

    @Test
    fun successfulSystemClearAlsoDiscardsBufferedMessages() {
        val process = mockk<java.lang.Process>()
        every { process.waitFor() } returns 0
        mockkConstructor(ProcessBuilder::class)
        every { anyConstructed<ProcessBuilder>().start() } returns process
        val buffer = LogBuffer()
        buffer.append(entry("before-clear"))
        val reader = LogcatReader(buffer)

        try {
            reader.clearAll()
            io.mockk.verify(exactly = 1) { process.waitFor() }
            assertTrue(buffer.entries.value.isEmpty())
        } finally {
            reader.shutdown()
        }
    }

    @Test
    fun `clearAll clears buffer even when logcat reset command fails`() {
        val buffer = LogBuffer()
        buffer.append(entry("before-clear"))
        val reader = LogcatReader(buffer)

        reader.clearAll()

        assertEquals(0, buffer.size())
    }

    @Test
    fun `backoffMs grows exponentially and caps at max delay`() {
        val reader = LogcatReader(LogBuffer())
        val method = LogcatReader::class.java.getDeclaredMethod("backoffMs", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }

        assertEquals(250L, method.invoke(reader, 0))
        assertEquals(8_000L, method.invoke(reader, 10))
        assertEquals(8_000L, method.invoke(reader, 99))
    }

    @Test
    fun `diagnostic helper creates logcat reader entry`() {
        BootFileLogger.init(mockContext(tmp))
        val reader = LogcatReader(LogBuffer())
        val method = LogcatReader::class.java.getDeclaredMethod(
            "diagnostic",
            LogLevel::class.java,
            String::class.java,
        ).apply { isAccessible = true }

        val entry = method.invoke(reader, LogLevel.WARN, "offline") as LogEntry

        assertEquals(LogLevel.WARN, entry.level)
        assertEquals("LogcatReader", entry.tag)
        assertEquals("offline", entry.message)
        assertTrue(entry.timestampMs > 0L)
    }

    @Test
    fun `start appends parsed logcat lines and raw log sync output`() {
        BootFileLogger.init(mockContext(tmp))
        mockkConstructor(ProcessBuilder::class)
        val process = mockk<java.lang.Process>()
        every { process.inputStream } returns ByteArrayInputStream(
            "04-27 10:32:18.421  1234  5678 I OzeroVpn: startVpn\n".toByteArray(),
        )
        justRun { process.destroy() }
        every { anyConstructed<ProcessBuilder>().start() } returns process

        val buffer = LogBuffer()
        val reader = LogcatReader(buffer)
        val sanitizedRawLine = "LOGCAT 04-27 10:32:18.421 1234 5678 I OzeroVpn: startVpn"

        reader.start()
        waitFor { buffer.entries.value.any { it.tag == "OzeroVpn" && it.message == "startVpn" } }
        waitFor { BootFileLogger.read().contains(sanitizedRawLine) }
        reader.stop()
        reader.shutdown()

        val entries = buffer.entries.value
        assertTrue(entries.any { it.tag == "LogcatReader" && it.message.startsWith("LogcatReader started pid=") })
        assertTrue(entries.any { it.tag == "OzeroVpn" && it.message == "startVpn" && it.level == LogLevel.INFO })
        assertTrue(BootFileLogger.read().contains(sanitizedRawLine))
    }

    @Test
    fun `start emits warning when process returns zero parsable lines`() {
        mockkConstructor(ProcessBuilder::class)
        val process = mockk<java.lang.Process>()
        every { process.inputStream } returns ByteArrayInputStream("not a logcat line\n".toByteArray())
        justRun { process.destroy() }
        every { anyConstructed<ProcessBuilder>().start() } returns process

        val buffer = LogBuffer()
        val reader = LogcatReader(buffer)

        reader.start()
        waitFor {
            buffer.entries.value.any {
                it.level == LogLevel.WARN &&
                    it.message.startsWith("logcat exited with 0 lines")
            }
        }
        reader.stop()
        reader.shutdown()

        val entries = buffer.entries.value
        assertTrue(entries.any { it.tag == "LogcatReader" && it.level == LogLevel.INFO })
        assertTrue(entries.any { it.level == LogLevel.WARN && it.message.startsWith("logcat exited with 0 lines") })
    }

    @Test
    fun `start reports spawn failure before any lines are read`() {
        mockkConstructor(ProcessBuilder::class)
        every { anyConstructed<ProcessBuilder>().start() } throws IOException("missing logcat")

        val buffer = LogBuffer()
        val reader = LogcatReader(buffer)

        reader.start()
        waitFor {
            buffer.entries.value.any { it.level == LogLevel.ERROR && it.message.startsWith("logcat spawn failed:") }
        }
        reader.stop()
        reader.shutdown()

        val entries = buffer.entries.value
        assertTrue(entries.any { it.level == LogLevel.ERROR && it.message.startsWith("logcat spawn failed:") })
    }

    @Test
    fun readErrorBeforeFirstLineWarnsAndDestroysChild() {
        val entries = readFailure(IOException("stream closed"))
        assertTrue(entries.any { it.level == LogLevel.WARN && it.message == "logcat read error: stream closed" })
    }

    @Test
    fun cancellationDestroysChildWithoutReportingReadFailure() {
        val entries = readFailure(CancellationException())
        assertEquals(1, entries.size)
        assertTrue(entries.single().message.startsWith("LogcatReader started pid="))
    }

    @Test
    fun outOfMemoryClearsPreviousEntriesAndDisablesReader() {
        val entries = readFailure(OutOfMemoryError())
        assertTrue(entries.isEmpty())
    }

    @Test
    fun `reader flushes a full batch and a timed partial batch before end of stream`() {
        BootFileLogger.init(mockContext(tmp))
        val buffer = LogBuffer()
        val reader = LogcatReader(buffer)
        val readLines = LogcatReader::class.java.getDeclaredMethod(
            "readProcessLines",
            java.lang.Process::class.java,
            List::class.java,
            Long::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val child = mockk<java.lang.Process>()
        val pending = mutableListOf<LogEntry>()
        val lines = (1..65).map { "04-27 10:32:18.421  1234  5678 I OzeroVpn: event-$it" }
        every { child.inputStream } returnsMany listOf(
            lines.take(64).joinToString("\n").byteInputStream(),
            lines.last().byteInputStream(),
        )

        try {
            assertEquals(64, readLines.invoke(reader, child, pending, Long.MAX_VALUE))
            assertTrue(pending.isEmpty())
            assertEquals(64, buffer.size())
            assertEquals(1, readLines.invoke(reader, child, pending, 0L))
            assertTrue(pending.isEmpty())
            assertEquals((1..65).map { "event-$it" }, buffer.entries.value.map { it.message })
        } finally {
            reader.shutdown()
        }
    }

    @Test
    fun `reader retries after successful output without duplicate startup diagnostics and stops mid stream`() {
        BootFileLogger.init(mockContext(tmp))
        val buffer = LogBuffer()
        val reader = LogcatReader(buffer)
        val attempts = AtomicInteger()
        val finalCleanup = CountDownLatch(1)
        val first = mockk<java.lang.Process>()
        val empty = mockk<java.lang.Process>()
        val failed = mockk<java.lang.Process>()
        val last = mockk<java.lang.Process>()
        val line = "04-27 10:32:18.421  1234  5678 I OzeroVpn: first"
        every { first.inputStream } returns line.byteInputStream()
        every { empty.inputStream } returns "".byteInputStream()
        every { failed.inputStream } throws IOException("unavailable")
        every { last.inputStream } answers {
            reader.shutdown()
            line.byteInputStream()
        }
        justRun { first.destroy() }
        justRun { empty.destroy() }
        justRun { failed.destroy() }
        every { last.destroy() } answers { finalCleanup.countDown() }
        mockkConstructor(ProcessBuilder::class)
        every { anyConstructed<ProcessBuilder>().start() } answers {
            when (attempts.incrementAndGet()) {
                1 -> first
                2 -> empty
                3 -> failed
                4 -> throw IOException("offline")
                else -> last
            }
        }

        try {
            reader.stop()
            reader.start()
            reader.start()
            assertTrue(finalCleanup.await(10, TimeUnit.SECONDS))
            assertEquals(5, attempts.get())
            val entries = buffer.entries.value
            assertEquals(listOf("LogcatReader", "OzeroVpn"), entries.map { it.tag })
            assertEquals("first", entries.last().message)
        } finally {
            reader.shutdown()
        }
    }

    private fun readFailure(failure: Throwable): List<LogEntry> {
        val destroyed = CountDownLatch(1)
        val child = mockk<java.lang.Process>()
        every { child.inputStream } throws failure
        every { child.destroy() } answers { destroyed.countDown() }
        mockkConstructor(ProcessBuilder::class)
        every { anyConstructed<ProcessBuilder>().start() } returns child
        val buffer = LogBuffer()
        val reader = LogcatReader(buffer)
        try {
            reader.start()
            assertTrue(destroyed.await(5, TimeUnit.SECONDS), "logcat child was not released")
            return buffer.entries.value
        } finally {
            reader.shutdown()
        }
    }

    @AfterEach
    fun cleanupMocks() {
        runCatching { unmockkConstructor(ProcessBuilder::class) }
        LogFileStore.resetForTest()
    }

    private fun mockContext(filesDir: File): Context {
        val ctx = io.mockk.mockk<Context>(relaxed = true)
        io.mockk.every { ctx.filesDir } returns filesDir
        io.mockk.every { ctx.getExternalFilesDir(null) } returns null
        return ctx
    }

    private fun entry(tag: String): LogEntry =
        LogEntry(
            timestampMs = 0L,
            level = LogLevel.INFO,
            tag = tag,
            pid = 1,
            message = "seed",
        )

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(10)
        }
        error("condition was not met")
    }
}
