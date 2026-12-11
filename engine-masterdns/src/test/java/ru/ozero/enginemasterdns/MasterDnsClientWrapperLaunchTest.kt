package ru.ozero.enginemasterdns

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.nio.file.Path

class MasterDnsClientWrapperLaunchTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `launch passes paths as individual arguments and merges stderr`() {
        val binary = File(tempDir.toFile(), "fake masterdns client").apply {
            writeText(
                "#!/bin/sh\n" +
                    "printf 'stdout-line\\n'\n" +
                    "printf 'stderr-line\\n' >&2\n" +
                    "printf 'arg:%s\\n' \"\$@\"\n",
            )
            setExecutable(true)
        }
        val wrapper = MasterDnsClientWrapper(null) { binary }

        val process = wrapper.startClient(
            configPath = "/tmp/config with spaces.toml",
            resolversPath = "/tmp/resolvers.txt",
            logPath = "/tmp/client log.txt",
        )
        val output = process.inputStream.bufferedReader().use { it.readText() }

        assertEquals(0, process.waitFor())
        assertTrue(output.contains("stdout-line"))
        assertTrue(output.contains("stderr-line"))
        assertTrue(output.contains("arg:/tmp/config with spaces.toml"))
        assertTrue(output.contains("arg:/tmp/client log.txt"))
    }

    @Test
    fun `launch reports missing native executable as an IO failure`() {
        val wrapper = MasterDnsClientWrapper(null) {
            File(tempDir.toFile(), "missing-native-client")
        }

        assertThrows(IOException::class.java) {
            wrapper.startClient("config.toml", "resolvers.txt", null)
        }
    }
}
