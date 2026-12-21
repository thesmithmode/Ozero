package ru.ozero.desktop.vpn.windows

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class WindowsWarpServiceRootFailureTest {
    @TempDir
    lateinit var root: Path

    private val tunnel = "ozero123456789"

    private fun provider(
        environment: (String) -> String?,
        attributes: (Path) -> Int,
    ): WindowsAmneziaWarpSessionProvider = WindowsAmneziaWarpSessionProvider(
        WindowsWarpServiceHost(
            isWindows = { true },
            recover = { error("Unexpected recovery") },
            environment = environment,
            attributes = attributes,
            delete = { _, _ -> error("Unexpected deletion") },
            launch = { error("Unexpected process") },
            openResource = { error("Unexpected resource") },
            crypt = { error("Unexpected DPAPI") },
            kernel = { error("Unexpected kernel call") },
            query = { error("Unexpected service query") },
        ),
    )

    @Test
    fun `missing ProgramData fails before filesystem inspection`() {
        val provider = provider(environment = { null }, attributes = { error("Unexpected attributes") })

        val failure = assertThrows(IOException::class.java) { provider.recoverServiceTunnel(tunnel) }

        assertEquals("ProgramData is unavailable.", failure.message)
    }

    @Test
    fun `unavailable or reparse ProgramData prevents service recovery`() {
        for (attributes in listOf(-1, 0x400, 0x410)) {
            val inspected = mutableListOf<Path>()
            val provider = provider(
                environment = { if (it == "ProgramData") root.toString() else null },
                attributes = { path ->
                    inspected.add(path)
                    attributes
                },
            )

            val failure = assertThrows(IllegalArgumentException::class.java) { provider.recoverServiceTunnel(tunnel) }

            assertTrue(failure.message.orEmpty().contains("reparse point or is unavailable"))
            assertEquals(listOf(root.toAbsolutePath().normalize()), inspected)
        }
    }

    @Test
    fun `missing SystemRoot prevents access to an existing service directory`() {
        Files.createDirectory(root.resolve("Ozero"))
        val inspected = mutableListOf<Path>()
        val provider = provider(
            environment = { if (it == "ProgramData") root.toString() else null },
            attributes = { path ->
                inspected.add(path)
                0x10
            },
        )

        val failure = assertThrows(IOException::class.java) { provider.recoverServiceTunnel(tunnel) }

        assertEquals("SystemRoot is unavailable.", failure.message)
        val appRoot = root.resolve("Ozero")
        assertEquals(listOf(root, appRoot, appRoot).map { it.toAbsolutePath().normalize() }, inspected)
        assertTrue(Files.isDirectory(root.resolve("Ozero")))
    }
}
