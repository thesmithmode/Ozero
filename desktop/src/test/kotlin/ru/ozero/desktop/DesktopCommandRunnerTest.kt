package ru.ozero.desktop

import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

internal class DesktopCommandRunnerTest : MainOrchestrationFixture() {
    private class Exit(val code: Int) : RuntimeException()

    @Test
    fun `each command calls only its designated handler`() {
        val events = mutableListOf<String>()
        val runner = DesktopCommandRunner(
            stage = { events += it },
            byeDpi = { events += "bye" },
            linuxFirstLaunch = { events += "first-profile" },
            linuxPackage = { events += "package" },
            linuxVpn = { events += "vpn" },
            windowsPackage = { it("windows") },
            service = { events += "service" },
            health = { _, _ -> error("unexpected health probe") },
            exit = { throw Exit(it) },
        )
        runner.run(DesktopCliCommand.LINUX_FIRST_LAUNCH_SMOKE)
        runner.run(DesktopCliCommand.LINUX_BYE_DPI_UI_SMOKE)
        runner.run(DesktopCliCommand.LINUX_INSTALLED_VPN_SMOKE)
        runner.run(DesktopCliCommand.WINDOWS_PACKAGE_SMOKE)
        runner.run(DesktopCliCommand.WINDOWS_NETWORK_SERVICE)
        val exit = assertThrows(Exit::class.java) { runner.run(DesktopCliCommand.LINUX_PACKAGE_SMOKE) }
        assertEquals(0, exit.code)
        assertEquals(listOf("first-profile", "bye", "vpn", "windows", "service", "package"), events)
    }

    @Test
    fun `successful health probe correlates stages and records completion once`() {
        val events = mutableListOf<String>()
        var request = ""
        val runner = DesktopCommandRunner(
            stage = { events += it },
            health = { id, report ->
                request = "request=$id clientPid=${ProcessHandle.current().pid()}"
                report("connected")
            },
            exit = { throw Exit(it) },
        )
        runner.run(DesktopCliCommand.WINDOWS_NETWORK_SERVICE_HEALTHCHECK)
        assertEquals(
            listOf(
                "health-rpc-entered",
                "health-rpc-entered $request",
                "$request client:connected",
                "health-rpc-returned",
                "health-rpc-returned $request",
            ),
            events,
        )
    }

    @Test
    fun `failed probes emit only a stable category and exit nonzero`() {
        val cases = listOf(
            IOException("private") to "IO",
            SecurityException("private") to "SECURITY",
            IllegalArgumentException("private") to "INVALID_ARGUMENT",
            IllegalStateException("private") to "INVALID_STATE",
            RuntimeException("private") to "OTHER",
        )
        for ((failure, category) in cases) {
            val events = mutableListOf<String>()
            val runner = DesktopCommandRunner(
                stage = { events += it },
                health = { _, _ -> throw failure },
                exit = { throw Exit(it) },
            )
            val exit = assertThrows(Exit::class.java) {
                runner.run(DesktopCliCommand.WINDOWS_NETWORK_SERVICE_HEALTHCHECK)
            }
            assertEquals(1, exit.code)
            assertTrue(events.last().endsWith("client:health-check-failed category=$category"))
            assertTrue(events.none { "private" in it || "returned" in it })
        }
    }

    @Test
    fun `package diagnostics fall back to Unknown for anonymous exceptions`() {
        for (error in listOf(IOException(), object : RuntimeException() {})) {
            val events = mutableListOf<String>()
            val runner = DesktopCommandRunner(
                stage = { events += it },
                windowsPackage = { throw error },
                exit = { throw Exit(it) },
            )
            val exit = assertThrows(Exit::class.java) { runner.run(DesktopCliCommand.WINDOWS_PACKAGE_SMOKE) }
            assertEquals(1, exit.code)
            val type = if (error is IOException) "IOException" else "Unknown"
            assertEquals(listOf("package:failed type=$type"), events)
        }
    }

    @Test
    fun `Linux VPN failures with and without details terminate unsuccessfully`() {
        for (failure in listOf(IOException(), IOException("first\nsecond"))) {
            val runner = DesktopCommandRunner(linuxVpn = { throw failure }, exit = { throw Exit(it) })
            val exit = assertThrows(Exit::class.java) { runner.run(DesktopCliCommand.LINUX_INSTALLED_VPN_SMOKE) }
            assertEquals(1, exit.code)
        }
    }

    @Test
    fun `installed handover exits after its own handler succeeds or fails`() {
        for (fail in listOf(false, true)) {
            var invoked = 0
            val runner = DesktopCommandRunner(
                linuxVpn = { error("unexpected lifecycle handler") },
                linuxHandover = {
                    invoked++
                    if (fail) throw IOException("private")
                },
                exit = { throw Exit(it) },
            )
            val exit = assertThrows(Exit::class.java) {
                runner.run(DesktopCliCommand.LINUX_INSTALLED_VPN_HANDOVER_SMOKE)
            }
            assertEquals(if (fail) 1 else 0, exit.code)
            assertEquals(1, invoked)
        }
    }

    @Test
    fun `installed gfVPN smoke reports its result through the exit code`() {
        for (success in listOf(false, true)) {
            var invoked = 0
            val runner = DesktopCommandRunner(
                linuxGfVpn = {
                    invoked++
                    success
                },
                exit = { throw Exit(it) },
            )
            val exit = assertThrows(Exit::class.java) {
                runner.run(DesktopCliCommand.LINUX_INSTALLED_GFVPN_SMOKE)
            }
            assertEquals(if (success) 0 else 1, exit.code)
            assertEquals(1, invoked)
        }
    }
}
