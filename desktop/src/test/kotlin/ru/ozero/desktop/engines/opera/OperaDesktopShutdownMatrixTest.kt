package ru.ozero.desktop.engines.opera

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class OperaDesktopShutdownMatrixTest {
    @ParameterizedTest
    @ValueSource(strings = ["exited", "graceful", "forced", "resistant"])
    fun `system runtime escalates shutdown only after graceful wait expires`(phase: String) {
        val runtime = OperaDesktopRuntime.system()
        val events = mutableListOf<String>()
        val child = object : Process() {
            private var alive = phase != "exited"
            override fun getOutputStream() = ByteArrayOutputStream()
            override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
            override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
            override fun waitFor(): Int = error("Unexpected unlimited wait")
            override fun exitValue() = if (alive) throw IllegalThreadStateException() else 0
            override fun isAlive() = alive

            override fun destroy() {
                events += "stop"
                if (phase == "graceful") alive = false
            }

            override fun destroyForcibly(): Process {
                events += "force"
                if (phase == "forced") alive = false
                return this
            }

            override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
                events += "wait " + unit.toMillis(timeout)
                return !alive
            }
        }

        if (phase == "resistant") {
            val failure = assertThrows(IllegalStateException::class.java) { runtime.stopProcess(child) }
            assertEquals("Opera process did not stop", failure.message)
        } else {
            runtime.stopProcess(child)
            runtime.stopProcess(child)
        }

        val expected = when (phase) {
            "exited" -> emptyList()
            "graceful" -> listOf("stop", "wait 500")
            else -> listOf("stop", "wait 500", "force", "wait 2000")
        }
        assertEquals(expected, events)
        assertEquals(phase == "resistant", child.isAlive)
    }

    @Test
    fun `system runtime checks executable availability before creating any workspace`(@TempDir root: Path) {
        val binary = root.resolve("missing")
        val workspace = root.resolve("work")
        val engine = OperaDesktopEngine(binary, workspace)
        val runtime = OperaDesktopRuntime.system()
        val os = System.getProperty("os.name").lowercase()
        val x64 = System.getProperty("os.arch").lowercase() in listOf("amd64", "x86_64", "x64")
        assertEquals(os.contains("windows"), runtime.isWindows())
        assertEquals(x64 && (os.contains("linux") || os.contains("windows")), runtime.isSupportedPlatform())
        val failure = assertThrows(IllegalStateException::class.java) { engine.start("{}") }
        assertTrue(failure.message.orEmpty().contains("binary is missing"))
        assertFalse(Files.exists(workspace))
    }
}
