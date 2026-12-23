package ru.ozero.desktop.engines.singbox

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopSingboxUnavailableTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `missing executable and blank configuration never create private files`() {
        val os = System.getProperty("os.name").lowercase()
        assumeTrue(os.contains("linux") || os.contains("windows"))
        val executable = root.resolve("sing-box")
        val privateDirectory = root.resolve("private")
        val process = DesktopSingboxProcess(executable)

        assertFalse(process.availability().canStart)
        assertTrue(process.start("{}", privateDirectory) is DesktopSingboxProcess.State.Failed)
        assertFalse(Files.exists(privateDirectory))

        Files.createFile(executable)
        if (os.contains("linux")) assertTrue(executable.toFile().setExecutable(true))
        assertTrue(process.availability().canStart)
        assertTrue(process.start(" ", privateDirectory) is DesktopSingboxProcess.State.Failed)
        assertFalse(Files.exists(privateDirectory))
        assertNull(process.exitSignal())
        process.stop()
    }

    @Test
    fun `closing bundled runtime removes nested files and tolerates repeated close`() {
        val directory = Files.createDirectories(root.resolve("runtime/nested")).parent
        val executable = Files.writeString(directory.resolve("sing-box"), "placeholder")
        Files.writeString(directory.resolve("nested/library"), "placeholder")
        val runtime = BundledSingboxRuntime(executable, directory)
        runtime.close()
        assertFalse(Files.exists(directory))
        runtime.close()
        assertFalse(Files.exists(directory))
    }
}
