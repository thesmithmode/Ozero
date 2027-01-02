package ru.ozero.desktop.engines.urnetwork

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

class UrnetworkCostObservationTest {
    @TempDir
    lateinit var directory: Path

    private val ethernet = NetworkCostInterface("eth0", 1, active = true, loopback = false)

    private fun shellProbe(body: String): LinuxNetworkCost {
        val client = Files.createTempFile(directory, "cost-client-", ".sh")
        Files.writeString(client, "#!/bin/sh\n$body\n")
        Files.setPosixFilePermissions(client, setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE))
        return LinuxNetworkCost(interfaces = { listOf(ethernet) }, physical = { true }, busctl = client.toString())
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `real subprocess reads device then metered property in stable locale`() {
        val client = shellProbe(
            """
            test "${'$'}LC_ALL" = C || exit 7
            case "$2" in
              call) printf 'o "/org/freedesktop/NetworkManager/Devices/27"\n' ;;
              get-property) test "$4" = /org/freedesktop/NetworkManager/Devices/27 || exit 8; printf 'u 4\n' ;;
              *) exit 9 ;;
            esac
            """.trimIndent(),
        )
        assertTrue(client.unmetered())
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `failed command or oversized device response cannot report unrestricted`() {
        val failed = shellProbe("exit 17")
        assertThrows(IllegalStateException::class.java) { failed.unmetered() }
        val oversized = shellProbe("printf '%s' '" + "x".repeat(16_385) + "'")
        assertThrows(IllegalStateException::class.java) { oversized.unmetered() }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `a stalled network-cost command is rejected by the observation deadline`() {
        val client = shellProbe("exec /bin/sleep 30")
        val error = assertThrows(IllegalStateException::class.java) { client.unmetered() }
        assertEquals("Network cost command failed or timed out", error.message)
    }

    @Test
    fun `unusable interface names and malformed device responses never read a metered property`() {
        for (name in listOf("", ".", "..", "sixteen-charname", "enp0s3/1")) {
            val client = LinuxNetworkCost(
                interfaces = { listOf(ethernet.copy(name = name)) },
                physical = { true },
                command = { error("invalid interface must not invoke busctl") },
            )
            assertFalse(client.unmetered(), name)
        }
        for (reply in listOf("", "u 4", "o \"/org/freedesktop/NetworkManager/Devices/not-a-number\"")) {
            val calls = mutableListOf<String>()
            val client = LinuxNetworkCost(
                interfaces = { listOf(ethernet) },
                physical = { true },
                command = {
                    calls += it[2]
                    reply
                },
            )
            assertFalse(client.unmetered(), reply)
            assertEquals(listOf("call"), calls)
        }
    }

    @Test
    fun `missing Windows interface index has no associated cost`() {
        val client = WindowsNetworkCost(
            interfaces = { listOf(ethernet.copy(index = 0)) },
            costs = { error("no native adapter was found") },
        )
        assertFalse(client.unmetered())
    }
}
