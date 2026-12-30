package ru.ozero.app.logging

import android.util.Log
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Isolated
import ru.ozero.commonvpn.TunnelController
import ru.ozero.commonvpn.TunnelState
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.PersistentLoggers
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Isolated
class TunnelStateLogOverflowTest {
    @Test
    fun `failed session remains available after its log is evicted`() {
        val previous = PersistentLoggers.instance
        val lines = mutableListOf<String>()
        val buffer = LogBuffer(capacity = 2)
        val reader = LogcatReader(buffer)
        try {
            mockkObject(LogFileStore)
            every { LogFileStore.current() } returns null
            mockkStatic(Log::class)
            every { Log.i(any(), any()) } answers {
                lines += "04-27 10:32:18.421  1234  5678 I ${firstArg<String>()}: ${secondArg<String>()}"
                0
            }
            every { Log.e(any(), any()) } answers {
                lines += "04-27 10:32:18.421  1234  5678 E ${firstArg<String>()}: ${secondArg<String>()}"
                0
            }
            PersistentLoggers.instance = UnifiedLogger
            val controller = TunnelController()
            controller.onProbing()
            controller.onConnecting(EngineId.BYEDPI)
            controller.onEngineStarted(EngineId.BYEDPI, 1080)
            controller.onEngineDied(EngineId.BYEDPI, "connection lost")
            repeat(2) { PersistentLoggers.info("Session", "later-$it") }

            assertTrue(lines.any { it.contains("connection lost") })
            val process = mockk<java.lang.Process>()
            val readLines = LogcatReader::class.java.getDeclaredMethod(
                "readProcessLines",
                java.lang.Process::class.java,
                List::class.java,
                Long::class.javaPrimitiveType,
            ).apply { isAccessible = true }
            for (line in lines) {
                every { process.inputStream } returns line.byteInputStream()
                assertEquals(1, readLines.invoke(reader, process, mutableListOf<LogEntry>(), 0L))
            }
            assertEquals(listOf("later-0", "later-1"), buffer.entries.value.map { it.message })
            assertEquals(TunnelState.Failed(EngineId.BYEDPI, "connection lost"), controller.state.value)
        } finally {
            PersistentLoggers.instance = previous
            try {
                unmockkStatic(Log::class)
            } finally {
                try {
                    unmockkObject(LogFileStore)
                } finally {
                    reader.shutdown()
                }
            }
        }
    }
}
