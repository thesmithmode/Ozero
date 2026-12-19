package ru.ozero.desktop.vpn.windows.service

import java.io.IOException
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.util.Optional
import java.util.UUID
import java.util.concurrent.CompletableFuture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class WindowsHevTunnelServiceBackendRecoveryTest {
    @TempDir
    lateinit var root: Path

    private val runtime get() = root.resolve("Ozero/HevRuntime")
    private val commands = mutableListOf<List<String>>()
    private val children = mutableListOf<ProcessHandle>()
    private val terminated = mutableListOf<String>()
    private var aclResult = WindowsCommandResult(true, true, 0, "")

    private fun backend(
        windows: Boolean = true,
        environment: (String) -> String? = { root.toString() },
        attributes: (Path) -> Int = { 0 },
    ) = WindowsHevTunnelServiceBackend(
        isWindowsHost = { windows },
        environment = environment,
        directoryAttributes = attributes,
        processes = { children.stream() },
        executeAcl = { command ->
            commands += command
            aclResult
        },
    )

    @Test
    fun `recovery checks platform and environment without creating missing runtime directories`() {
        assertThrows(IllegalStateException::class.java) {
            backend(windows = false).recoverBeforeNetworkRestoration()
        }
        assertThrows(IOException::class.java) {
            backend(environment = { null }).recoverBeforeNetworkRestoration()
        }
        backend().recoverBeforeNetworkRestoration()
        assertFalse(Files.exists(runtime.parent))
        assertTrue(commands.isEmpty())
        Files.createDirectory(runtime.parent)
        val missing = assertThrows(IOException::class.java) {
            backend(environment = { if (it == "ProgramData") root.toString() else null })
                .recoverBeforeNetworkRestoration()
        }
        assertEquals("SystemRoot is unavailable.", missing.message)
        assertFalse(Files.exists(runtime))
        assertTrue(commands.isEmpty())
    }

    @Test
    fun `recovery secures both directories and terminates only matching children before removal`() {
        val lease = newLease()
        val executable = Files.createFile(lease.resolve("hev-socks5-tunnel.exe"))
        val other = newLease()
        Files.createFile(other.resolve("hev.yaml"))
        val command = executable.toString().uppercase()
        children += child(null)
        children += child(executable.toString() + ".other")
        children += child(command)
        backend().recoverBeforeNetworkRestoration()
        assertEquals(listOf(command), terminated)
        assertFalse(Files.exists(lease))
        assertFalse(Files.exists(other))
        assertTrue(Files.isDirectory(runtime))
        val tool = root.resolve("System32/icacls.exe").toString()
        val expected = listOf(runtime.parent, runtime).flatMap { path ->
            val prefix = listOf(tool, path.toString())
            listOf(
                prefix + "/reset",
                prefix + listOf("/inheritance:r", "/grant:r", "*S-1-5-18:(OI)(CI)F", "*S-1-5-32-544:(OI)(CI)F"),
                prefix + "/verify",
            )
        }
        assertEquals(expected, commands)
    }

    @Test
    fun `failed orphan termination preserves the lease for a later recovery attempt`() {
        val lease = newLease()
        val executable = Files.createFile(lease.resolve("hev-socks5-tunnel.exe"))
        children += child(executable.toString(), exitFails = true)
        val failure = assertThrows(IOException::class.java) { backend().recoverBeforeNetworkRestoration() }
        assertTrue(failure.message.orEmpty().contains("before route restoration"))
        assertEquals(listOf(executable.toString()), terminated)
        assertTrue(Files.exists(executable))
        children.clear()
        backend().recoverBeforeNetworkRestoration()
        assertFalse(Files.exists(lease))
    }

    @Test
    fun `malformed lease entries and directory executables are left untouched`() {
        Files.createDirectories(runtime)
        val unexpected = Files.createDirectory(runtime.resolve("other"))
        assertRejected(unexpected)
        Files.delete(unexpected)
        val file = Files.createFile(runtime.resolve(UUID.randomUUID().toString()))
        assertRejected(file)
        Files.delete(file)
        val executable = Files.createDirectory(newLease().resolve("hev-socks5-tunnel.exe"))
        assertRejected(executable)
        assertTrue(terminated.isEmpty())
    }

    @Test
    fun `unsafe file attributes and ACL failures stop recovery before process enumeration`() {
        val lease = newLease()
        children += child(lease.resolve("hev-socks5-tunnel.exe").toString())
        for (invalid in listOf(-1, 0x400)) {
            assertThrows(IllegalArgumentException::class.java) {
                backend(attributes = { if (it == lease) invalid else 0 }).recoverBeforeNetworkRestoration()
            }
            assertTrue(Files.isDirectory(lease))
        }
        val errors = listOf(
            WindowsCommandResult(false, false, null, "") to "remained alive",
            WindowsCommandResult(false, true, null, "") to "timed out",
            WindowsCommandResult(true, false, 0, "") to "remained alive",
            WindowsCommandResult(true, true, 1, "denied") to "denied",
            WindowsCommandResult(true, true, null, "unknown status") to "unknown status",
        )
        for ((result, reason) in errors) {
            commands.clear()
            aclResult = result
            val failure = assertThrows(IllegalStateException::class.java) {
                backend().recoverBeforeNetworkRestoration()
            }
            assertTrue(failure.message.orEmpty().contains(reason))
            assertEquals("/reset", commands.single().last())
            assertTrue(Files.isDirectory(lease))
        }
        assertTrue(terminated.isEmpty())
    }

    @Test
    fun `orphan recovery refuses linked executables and linked lease directories`() {
        val outside = Files.createDirectory(root.resolve("outside"))
        val target = Files.writeString(outside.resolve("program"), "untouched")
        val lease = newLease()
        val executable = Files.createSymbolicLink(lease.resolve("hev-socks5-tunnel.exe"), target)
        assertRejected(executable)
        Files.delete(executable)
        Files.delete(lease)
        Files.createSymbolicLink(lease, outside)
        assertRejected(lease)
        assertTrue(terminated.isEmpty())
        assertEquals("untouched", Files.readString(target))
    }

    private fun newLease(): Path = Files.createDirectories(runtime.resolve(UUID.randomUUID().toString()))

    private fun assertRejected(path: Path) {
        assertThrows(IllegalArgumentException::class.java) { backend().recoverBeforeNetworkRestoration() }
        assertTrue(Files.exists(path))
    }

    private fun child(command: String?, exitFails: Boolean = false): ProcessHandle {
        val info = proxy(ProcessHandle.Info::class.java) { method ->
            check(method == "command")
            Optional.ofNullable(command)
        }
        return proxy(ProcessHandle::class.java) { method ->
            when (method) {
                "info" -> info
                "destroyForcibly" -> {
                    terminated += checkNotNull(command)
                    true
                }
                "onExit" -> if (exitFails) {
                    CompletableFuture.failedFuture<ProcessHandle>(IOException("exit failed"))
                } else {
                    CompletableFuture.completedFuture(null)
                }
                else -> error("Unexpected process operation: $method")
            }
        }
    }

    private fun <T> proxy(type: Class<T>, call: (String) -> Any): T =
        type.cast(Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ -> call(method.name) })
}
