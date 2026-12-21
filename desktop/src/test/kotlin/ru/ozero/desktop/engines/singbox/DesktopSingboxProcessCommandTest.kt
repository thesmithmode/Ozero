package ru.ozero.desktop.engines.singbox

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopSingboxProcessCommandTest {
    @Test
    fun `validation uses private working directory and preserves the Linux library search path`(
        @TempDir root: Path,
    ) {
        val binaryDirectory = Files.createDirectory(root.resolve("bin"))
        val executable = Files.writeString(binaryDirectory.resolve("sing-box"), "binary")
        executable.toFile().setExecutable(true)
        val privateDirectory = Files.createDirectory(root.resolve("private"))
        var inspected = false
        val runtime = DesktopSingboxProcess(executable, processStarter = { builder ->
            inspected = true
            val command = builder.command()
            val checkIndex = command.indexOf("check")
            assertTrue(checkIndex > 0)
            assertEquals(executable.toAbsolutePath().normalize().toString(), command[checkIndex - 1])
            assertEquals("-c", command[checkIndex + 1])
            val config = Path.of(command[checkIndex + 2])
            assertEquals(privateDirectory.toAbsolutePath().normalize(), config.parent)
            assertEquals("{}", Files.readString(config))
            assertEquals(privateDirectory.toAbsolutePath().normalize().toFile(), builder.directory())
            assertTrue(builder.redirectErrorStream())
            if (System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
                val previous = System.getenv("LD_LIBRARY_PATH").orEmpty().split(File.pathSeparatorChar)
                    .filter(String::isNotBlank)
                val expected = (listOf(binaryDirectory.toAbsolutePath().normalize().toString()) + previous)
                    .distinct().joinToString(File.pathSeparator)
                assertEquals(expected, builder.environment()["LD_LIBRARY_PATH"])
                assertEquals(listOf("/usr/bin/setpriv", "--pdeathsig=TERM", "--"), command.take(3))
            }
            throw IllegalStateException("simulated launch failure")
        })

        val result = runtime.start("{}", privateDirectory)

        assertTrue(inspected)
        assertTrue(result is DesktopSingboxProcess.State.Failed)
        assertFalse(Files.list(privateDirectory).use { it.findAny().isPresent })
    }
}
