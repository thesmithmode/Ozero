package ru.ozero.desktop.vpn.windows

import com.sun.jna.Memory
import com.sun.jna.platform.win32.WinCrypt
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class WindowsWarpServiceInstallationTest {
    @TempDir
    lateinit var root: Path

    private val tunnel = "ozero123456789"
    private val runtime get() = root.resolve("Ozero/WarpRuntime/$tunnel")
    private val tool get() = root.resolve("System32/icacls.exe")
    private val config = "[Interface]\nPrivateKey = fixture\n\n[Peer]"
    private val resources = mutableMapOf(
        "amneziawg.exe" to "fixture program".toByteArray(),
        "wintun.dll" to "fixture driver".toByteArray(),
    )
    private val ciphertext = byteArrayOf(7, 9, 2)
    private val protectedMemory = Memory(ciphertext.size.toLong())
    private val commands = mutableListOf<List<String>>()
    private val events = mutableListOf<String>()
    private var registered: String? = null
    private var failRecovery = false
    private var reregister = false
    private var exitCode = 0
    private var windows = true
    private var timeout = false
    private var environment = setOf("SystemRoot", "ProgramData")
    private var rootAttributes = 16
    private val native = FakeWindowsLibrary()
    private val provider = WindowsAmneziaWarpSessionProvider(
        WindowsWarpServiceHost(
            isWindows = { windows },
            environment = { if (it in environment) root.toString() else null },
            attributes = {
                when {
                    it == root -> rootAttributes
                    Files.isDirectory(it) -> 16
                    else -> 0
                }
            },
            openResource = { path -> resources[path.substringAfterLast('/')]?.inputStream() },
            launch = ::launch,
            delete = { operation, path ->
                assertTrue(path.startsWith(runtime))
                assertEquals(if (Files.isDirectory(path)) "RemoveDirectoryW" else "DeleteFileW", operation)
                events += operation
                Files.delete(path)
                1
            },
            crypt = { native },
            kernel = { native },
            query = { if (registered == it) "registered" else null },
            recover = { name ->
                assertEquals(tunnel, name)
                assertTrue(Files.exists(runtime.resolve("amneziawg.exe")))
                events += "recover"
                if (failRecovery) throw IOException("service still active")
                if (reregister) registered = WindowsAmneziaWarpServiceIdentity.names(name).last()
                if (exitCode == 0) recoverInstalledRuntime(name)
            },
        ),
    )

    @BeforeEach
    fun prepare() {
        Files.createDirectories(tool.parent)
        Files.createFile(tool)
        val manifest = javaClass.getResourceAsStream("/warp/windows-source-manifest.json")!!.use {
            JSONObject(it.readBytes().toString(Charsets.UTF_8))
        }
        fun hash(name: String) = MessageDigest.getInstance("SHA-256").digest(resources.getValue(name))
            .joinToString("") { "%02x".format(it) }
        manifest.put("amneziawg_exe_sha256", hash("amneziawg.exe"))
        manifest.put("wintun_dll_sha256", hash("wintun.dll"))
        resources["source-manifest.json"] = manifest.toString().toByteArray()
        native.onInt = { name, args ->
            assertEquals("CryptProtectData", name)
            assertEquals(tunnel, args[1].toString())
            assertEquals(5, args[5])
            val input = args.first() as WinCrypt.DATA_BLOB
            val profile = input.pbData.getByteArray(0, input.cbData).toString(Charsets.UTF_8)
            assertEquals("[Interface]\nPrivateKey = fixture\nTable = off\n\n[Peer]", profile)
            protectedMemory.write(0, ciphertext, 0, ciphertext.size)
            (args.last() as WinCrypt.DATA_BLOB).apply {
                cbData = ciphertext.size
                pbData = protectedMemory
                write()
            }
            1
        }
        native.onPointer = { name, args ->
            assertEquals("LocalFree", name)
            assertEquals(protectedMemory, args.single())
            null
        }
    }

    private fun recoverInstalledRuntime(name: String) {
        val alias = WindowsAmneziaWarpServiceIdentity.names(name).first()
        val program = runtime.resolve("amneziawg.exe")
        var installed = true
        val operations = WindowsWarpRecoveryOperations(
            query = { if (installed && it == alias) "\"$program\" /service" else null },
            prepareDirectory = { assertEquals(runtime, it) },
            capture = { service, executable ->
                assertEquals(alias, service)
                assertEquals(program, executable)
                events += "capture"
                null
            },
            uninstall = { executable, tunnelName ->
                assertEquals(tunnel, tunnelName)
                assertEquals(program, executable)
                events += "uninstall"
                installed = false
            },
            deleteRuntime = { directory ->
                assertFalse(installed)
                assertEquals(runtime, directory)
                events += "cleanup"
                Files.list(directory).use { paths -> paths.forEach(Files::delete) }
                Files.delete(directory)
            },
        )
        provider.recoverRuntime(name, runtime.parent, operations)
        provider.recoverRuntime(name, runtime.parent, operations)
    }

    private fun launch(builder: ProcessBuilder): Process {
        val command = builder.command().toList()
        commands += command
        assertTrue(builder.redirectErrorStream())
        if (command.first() == tool.toString()) return Command(0, false)
        assertEquals(runtime.toFile(), builder.directory())
        assertEquals(ProcessBuilder.Redirect.DISCARD, builder.redirectOutput())
        val configFile = runtime.resolve("$tunnel.conf.dpapi")
        val executable = runtime.resolve("amneziawg.exe")
        assertEquals(listOf(executable.toString(), "/installtunnelservice", "$configFile"), command)
        assertArrayEquals(ciphertext, Files.readAllBytes(configFile))
        events += "install"
        return Command(exitCode, timeout)
    }

    @Test
    fun `install applies ACLs before launching verified runtime and retries failed session recovery`() {
        val session = provider.installServiceTunnel(config, tunnel)
        val directories = listOf(runtime.parent.parent, runtime.parent, runtime)
        val expected = directories.flatMap { directory ->
            provider.runtimeAclCommandArguments().map { listOf(tool.toString(), directory.toString()) + it }
        }
        assertEquals(expected, commands.dropLast(1))
        assertEquals(listOf("CryptProtectData", "LocalFree"), native.calls)
        assertArrayEquals(resources.getValue("wintun.dll"), Files.readAllBytes(runtime.resolve("wintun.dll")))
        assertEquals(3L, Files.list(runtime).use { it.count() })
        failRecovery = true
        assertThrows(IOException::class.java) { session.close() }
        failRecovery = false
        session.close()
        session.close()
        assertEquals(listOf("install", "recover", "recover", "capture", "uninstall", "cleanup"), events)
        assertFalse(Files.exists(runtime))
    }

    @Test
    fun `failed command and timeout recover before deleting staged files`() {
        exitCode = 17
        for (timedOut in listOf(false, true)) {
            timeout = timedOut
            events.clear()
            val failure = assertThrows(IOException::class.java) { provider.installServiceTunnel(config, tunnel) }
            val outcome = if (timedOut) "timed out" else "failed"
            assertEquals("AmneziaWG Windows service command $outcome.", failure.message)
            val startup = if (timeout) listOf("install", "terminate") else listOf("install")
            assertEquals(startup + "recover" + List(3) { "DeleteFileW" } + "RemoveDirectoryW", events)
            assertFalse(Files.exists(runtime))
        }
    }

    @Test
    fun `registration returning during rollback prevents deleting the installed executable`() {
        exitCode = 17
        reregister = true
        val failure = assertThrows(IOException::class.java) { provider.installServiceTunnel(config, tunnel) }
        assertEquals("AmneziaWG Windows service command failed.", failure.message)
        assertTrue(failure.suppressed.single().message.orEmpty().contains("must be unregistered"))
        assertEquals(listOf("install", "recover"), events)
        assertTrue(Files.exists(runtime.resolve("amneziawg.exe")))
    }

    @Test
    fun `failed service recovery leaves encrypted runtime intact`() {
        exitCode = 17
        failRecovery = true
        val failure = assertThrows(IOException::class.java) { provider.installServiceTunnel(config, tunnel) }
        assertEquals("service still active", failure.cause?.suppressed?.single()?.message)
        assertEquals(listOf("install", "recover"), events)
        assertArrayEquals(ciphertext, Files.readAllBytes(runtime.resolve("$tunnel.conf.dpapi")))
    }

    @Test
    fun `missing empty oversized or altered resources roll back without invoking service or profile protection`() {
        for ((file, replacement) in listOf(
            "amneziawg.exe" to null,
            "amneziawg.exe" to byteArrayOf(),
            "source-manifest.json" to ByteArray(16385),
            "wintun.dll" to byteArrayOf(1),
            "amneziawg.exe" to byteArrayOf(2),
        )) {
            val original = resources.remove(file)!!
            if (replacement != null) resources[file] = replacement
            events.clear()
            assertThrows(IOException::class.java) { provider.installServiceTunnel(config, tunnel) }
            assertEquals(listOf("RemoveDirectoryW"), events)
            assertFalse(Files.exists(runtime))
            resources[file] = original
        }
        assertTrue(native.calls.isEmpty())
    }

    @Test
    fun `either registered service alias blocks installation before creating a tunnel directory`() {
        for (alias in WindowsAmneziaWarpServiceIdentity.names(tunnel)) {
            registered = alias
            val failure = assertThrows(IllegalArgumentException::class.java) {
                provider.installServiceTunnel(config, tunnel)
            }
            assertTrue(failure.message.orEmpty().contains("already registered"))
            assertFalse(Files.exists(runtime))
        }
        assertTrue(events.isEmpty())
    }

    @Test
    fun `recovery checks platform name and directory before contacting SCM`() {
        windows = false
        assertThrows(IllegalStateException::class.java) { provider.recoverServiceTunnel(tunnel) }
        windows = true
        assertThrows(IllegalArgumentException::class.java) { provider.recoverServiceTunnel("../$tunnel") }

        environment = emptySet()
        assertThrows(IOException::class.java) { provider.recoverServiceTunnel(tunnel) }
        environment = setOf("SystemRoot", "ProgramData")
        val app = Files.createFile(root.resolve("Ozero"))
        assertThrows(IllegalArgumentException::class.java) { provider.recoverServiceTunnel(tunnel) }
        assertTrue(Files.isRegularFile(app))
        assertTrue(commands.isEmpty())
        assertTrue(events.isEmpty())
    }

    @Test
    fun `unavailable roots reparse attributes and missing ACL tools fail before commands`() {
        for (attributes in listOf(-1, 0x410)) {
            rootAttributes = attributes
            assertThrows(IllegalArgumentException::class.java) { provider.installServiceTunnel(config, tunnel) }
        }
        rootAttributes = 16
        for (variables in listOf(emptySet(), setOf("ProgramData"), setOf("ProgramData", "SystemRoot"))) {
            environment = variables
            Files.deleteIfExists(tool)
            assertThrows(IOException::class.java) { provider.installServiceTunnel(config, tunnel) }
        }
        assertTrue(commands.isEmpty())
        assertFalse(Files.exists(runtime))
    }

    private inner class Command(private val code: Int, private val timedOut: Boolean) : Process() {
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            assertEquals(60L, unit.toSeconds(timeout))
            return !timedOut
        }

        override fun getInputStream() = byteArrayOf().inputStream()
        override fun getErrorStream() = byteArrayOf().inputStream()
        override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()
        override fun waitFor(): Int = error("Unbounded wait")
        override fun exitValue() = code
        override fun destroy() = error("Unexpected graceful stop")
        override fun destroyForcibly(): Process = apply { events += "terminate" }
    }
}
