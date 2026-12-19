package ru.ozero.desktop

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import ru.ozero.desktop.InstalledLinuxVpnLifecycleSmoke.CommandResult
import ru.ozero.desktop.InstalledLinuxVpnLifecycleSmoke.RealRunDependencies
import ru.ozero.desktop.vpn.core.DesktopVpnController

@EnabledOnOs(OS.LINUX)
class InstalledLinuxSmokeCommandTest {
    @Test
    fun `authorization probes are noninteractive and timeouts are killed and reaped`() {
        for (result in listOf(0, 126, null)) {
            val process = ScriptedProcess(result)
            val commands = mutableListOf<ProcessBuilder>()
            val dependencies = RealRunDependencies {
                commands += it
                process
            }
            assertEquals(result == 0, dependencies.pkexecAuthorizationAvailable())
            val command = commands.single()
            assertEquals(listOf("/usr/bin/pkexec", "--disable-internal-agent", "/usr/bin/true"), command.command())
            assertTrue(command.redirectErrorStream())
            assertEquals(ProcessBuilder.Redirect.DISCARD, command.redirectOutput())
            assertEquals(result == null, process.killed)
            assertEquals(if (result == null) listOf(5L, 2L) else listOf(5L), process.waits)
        }
        assertFalse(RealRunDependencies { throw IOException() }.pkexecAuthorizationAvailable())
    }

    @Test
    fun `route inspection retains command exit status and refuses incomplete output`() {
        val dependencies = RealRunDependencies { command ->
            assertEquals(listOf("/usr/sbin/ip", "-6", "route", "get", "2001:db8::7"), command.command())
            assertTrue(command.redirectErrorStream())
            ScriptedProcess(2, "unreachable")
        }
        assertEquals(CommandResult(2, "unreachable"), dependencies.ip("-6", "route", "get", "2001:db8::7"))
        val failure = assertThrows(IllegalStateException::class.java) {
            RealRunDependencies { ScriptedProcess(null) }.ip("link")
        }
        assertEquals("Isolated ip inspection did not finish", failure.message)
    }

    @Test
    fun `unused installed session closes all local resources and releases its broker slot`() {
        val dependencies = RealRunDependencies { command ->
            assertEquals(listOf("/usr/sbin/ip", "-o", "link", "show"), command.command())
            ScriptedProcess(0, "1: lo: UP\n2: ozero0: UP")
        }
        for (authorized in listOf(true, false)) {
            val session = dependencies.openSession(emptyList(), authorized)
            try {
                assertEquals(DesktopVpnController.State.STOPPED, session.snapshot().state)
                assertEquals("OZERO_INSTALLED_VPN_DIRECT_MARKER", session.directProbeRequest())
                assertEquals("ozero0", session.activeTunnelInterface())
                session.disconnect()
                session.awaitDisconnected()
                assertFalse(session.awaitHelperExit())
            } finally {
                try {
                    assertTrue(session.stopAndClose())
                } finally {
                    session.closeResources()
                }
            }
        }
    }

    @Test
    fun `staged cancellation executable and temporary directory are removed after factory failure`() {
        val commands = mutableListOf<List<String>>()
        val helper = Path.of("/fixture/helper")
        val directory = "/tmp/ozero-pkexec-smoke.fixture"
        val failure = assertThrows(IOException::class.java) {
            DesktopLinuxPackageSmoke.verifyInstalledPkexecCommandCancellationDoesNotRelaunchHelper(
                helper,
                1000,
                launch = { command ->
                    commands += command.command()
                    if (command.command()[2] == "install") {
                        val script = Path.of(command.command()[9])
                        assertEquals("#!/bin/sh\nexec /bin/sleep 30\n", Files.readString(script))
                    }
                    ScriptedProcess(0, "$directory\n")
                },
                clientFactory = { pkexec, suppliedHelper, _, _, _ ->
                    assertEquals(Path.of(directory, "pkexec"), pkexec)
                    assertEquals(helper, suppliedHelper)
                    throw IOException("factory unavailable")
                },
            )
        }
        assertEquals("factory unavailable", failure.message)
        assertEquals(listOf("mktemp", "install", "chmod", "rm"), commands.map { it[2] })
        val source = Path.of(commands[1][9])
        assertEquals(
            listOf("sudo", "-n", "install", "-o", "root", "-g", "root", "-m", "0755", "$source", "$directory/pkexec"),
            commands[1],
        )
        assertEquals(listOf("sudo", "-n", "chmod", "0755", directory), commands[2])
        assertEquals(listOf("sudo", "-n", "rm", "-rf", "--", directory), commands.last())
        assertFalse(Files.exists(source.parent))
    }

    @Test
    fun `failed privileged cleanup preserves the original error and removes local staging`() {
        val commands = mutableListOf<List<String>>()
        val failure = assertThrows(IOException::class.java) {
            DesktopLinuxPackageSmoke.verifyInstalledPkexecCommandCancellationDoesNotRelaunchHelper(
                Path.of("/fixture/helper"),
                1000,
                launch = { builder ->
                    val command = builder.command()
                    commands += command
                    when (command[2]) {
                        "mktemp" -> ScriptedProcess(0, "/tmp/ozero-pkexec-smoke.fixture")
                        "install" -> throw IOException("installation failed")
                        "rm" -> ScriptedProcess(1, "cleanup failed")
                        else -> error("unexpected command")
                    }
                },
                clientFactory = { _, _, _, _, _ -> error("Unexpected factory") },
            )
        }
        assertEquals("installation failed", failure.message)
        assertEquals(
            "Privileged package smoke command failed: sudo: cleanup failed",
            failure.suppressed.single().message,
        )
        assertEquals(listOf("mktemp", "install", "rm"), commands.map { it[2] })
        assertFalse(Files.exists(Path.of(commands[1][9]).parent))
    }

    @Test
    fun `failed or untrusted directory creation never proceeds to install or cleanup`() {
        val cases = listOf(
            0 to "/other/directory",
            0 to "/tmp/ozero-pkexec-smoke.fixture/nested",
            0 to "/tmp/ozero-pkexec-smoke.",
            0 to "/tmp/ozero-pkexec-smoke.fixture\nwarning",
            1 to "/other/directory",
            null to "/other/directory",
        )
        for ((result, output) in cases) {
            val process = ScriptedProcess(result, output)
            val commands = mutableListOf<List<String>>()
            val failure = assertThrows(IllegalStateException::class.java) {
                DesktopLinuxPackageSmoke.verifyInstalledPkexecCommandCancellationDoesNotRelaunchHelper(
                    Path.of("/fixture/helper"),
                    1000,
                    launch = {
                        commands += it.command()
                        process
                    },
                    clientFactory = { _, _, _, _, _ -> error("Unexpected factory") },
                )
            }
            val expected = when (result) {
                0 -> "outside its temporary location"
                1 -> "command failed"
                else -> "command timed out"
            }
            assertTrue(failure.message.orEmpty().contains(expected))
            assertEquals(
                listOf("sudo", "-n", "mktemp", "-d", "--", "/tmp/ozero-pkexec-smoke.XXXXXX"),
                commands.single(),
            )
            assertEquals(result == null, process.killed)
        }
    }

    @Test
    fun `readiness timeout requires a captured and reaped child within the exit budget`() {
        val pending = ScriptedProcess(null)
        for (child in listOf(null, pending)) {
            val failure = assertThrows(IllegalStateException::class.java) {
                WarpReadinessDiagnostics.verifyBrokerExit(child)
            }
            assertTrue(failure.message.orEmpty().contains("remained alive"))
        }
        assertEquals(listOf(2L), pending.waits)
        val exited = ScriptedProcess(126)
        WarpReadinessDiagnostics.verifyBrokerExit(exited)
        assertEquals(listOf(2L), exited.waits)
    }

    private class ScriptedProcess(private val code: Int?, output: String = "") : Process() {
        private val input = output.byteInputStream()
        val waits = mutableListOf<Long>()
        var killed = false
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun getInputStream() = input
        override fun getErrorStream() = "".byteInputStream()
        override fun waitFor(): Int = error("Unexpected unbounded wait")
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            waits += unit.toSeconds(timeout)
            return code != null || killed
        }
        override fun exitValue() = checkNotNull(code)
        override fun destroy() = error("Expected forced termination")
        override fun destroyForcibly(): Process = apply { killed = true }
    }
}
