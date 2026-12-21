package ru.ozero.desktop

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS

@EnabledOnOs(OS.LINUX)
class DesktopLinuxPackageSmokePrivilegedCommandTest {
    private class CommandProcess(
        private val code: Int,
        output: String = "",
        private val completed: Boolean = true,
    ) : Process() {
        private val stdout = ByteArrayInputStream(output.toByteArray())
        var destroyed = false
        override fun getInputStream() = stdout
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun waitFor() = code
        override fun waitFor(timeout: Long, unit: TimeUnit) = completed
        override fun exitValue() = code
        override fun destroy() {
            destroyed = true
        }
        override fun destroyForcibly(): Process {
            destroyed = true
            return this
        }
    }

    @Test
    fun `rejects an unexpected privileged directory before installing anything`() {
        val commands = mutableListOf<List<String>>()
        val failure = assertThrows(IllegalStateException::class.java) {
            DesktopLinuxPackageSmoke.verifyInstalledPkexecCommandCancellationDoesNotRelaunchHelper(
                Path.of("/fake/helper"), 1000,
                launch = { builder ->
                    commands += builder.command().toList()
                    CommandProcess(0, "/outside/ozero-pkexec-smoke.ABC123\n")
                },
            )
        }
        assertTrue(failure.message.orEmpty().contains("outside its temporary location"))
        assertEquals(1, commands.size)
        assertEquals(listOf("sudo", "-n", "mktemp"), commands.single().take(3))
    }

    @Test
    fun `failed installation still removes the allocated privileged directory`() {
        val commands = mutableListOf<List<String>>()
        val failure = assertThrows(IllegalStateException::class.java) {
            DesktopLinuxPackageSmoke.verifyInstalledPkexecCommandCancellationDoesNotRelaunchHelper(
                Path.of("/fake/helper"), 1000,
                launch = { builder ->
                    val command = builder.command().toList()
                    commands += command
                    when (command[2]) {
                        "mktemp" -> CommandProcess(0, "/tmp/ozero-pkexec-smoke.ABC123\n")
                        "install" -> CommandProcess(1, "permission denied")
                        "rm" -> CommandProcess(0)
                        else -> error("Unexpected command")
                    }
                },
            )
        }
        assertTrue(failure.message.orEmpty().contains("permission denied"))
        assertEquals(listOf("mktemp", "install", "rm"), commands.map { it[2] })
        assertEquals("/tmp/ozero-pkexec-smoke.ABC123", commands.last().last())
    }

    @Test
    fun `a timed out privileged command is forcibly stopped`() {
        val process = CommandProcess(0, completed = false)
        val failure = assertThrows(IllegalStateException::class.java) {
            DesktopLinuxPackageSmoke.verifyInstalledPkexecCommandCancellationDoesNotRelaunchHelper(
                Path.of("/fake/helper"), 1000, launch = { process },
            )
        }
        assertTrue(failure.message.orEmpty().contains("timed out"))
        assertTrue(process.destroyed)
        assertFalse(failure.message.orEmpty().contains("permission denied"))
    }
}
