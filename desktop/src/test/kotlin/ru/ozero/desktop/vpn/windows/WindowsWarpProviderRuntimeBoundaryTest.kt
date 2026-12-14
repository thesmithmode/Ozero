package ru.ozero.desktop.vpn.windows

import com.sun.jna.Function
import com.sun.jna.Pointer
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

class WindowsWarpProviderRuntimeBoundaryTest {
    @TempDir
    lateinit var root: Path
    private val provider = WindowsAmneziaWarpSessionProvider()
    private val tunnelName = "ozero123456789"

    @Test
    fun `packaged runtime size and digest checks reject missing truncated or changed content`() {
        // Use a class resource available on every JVM, without relying on installed AmneziaWG artifacts.
        val name = "/" + javaClass.name.replace('.', '/') + ".class"
        val bytes = checkNotNull(javaClass.getResourceAsStream(name)).use { it.readBytes() }
        val accepted = invoke("readResource", name, bytes.size) as ByteArray
        assertArrayEquals(bytes, accepted)
        val missing = assertThrows(IOException::class.java) { invoke("readResource", "/not-a-warp-runtime", 5) }
        assertTrue(missing.message.orEmpty().contains("missing"))
        val tooLarge = assertThrows(IOException::class.java) { invoke("readResource", name, bytes.size - 1) }
        assertTrue(tooLarge.message.orEmpty().contains("invalid size"))
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        invoke("verifySha256", accepted, digest, "fixture")
        accepted[0] = (accepted[0].toInt() xor 1).toByte()
        val failure = assertThrows(IOException::class.java) { invoke("verifySha256", accepted, digest, "fixture") }
        assertEquals("fixture SHA-256 did not match its pinned build manifest.", failure.message)
    }

    @Test
    fun `cleanup refuses malformed names unexpected parents and non directory roots before native calls`() {
        val invalid = Files.createDirectory(root.resolve("unrelated"))
        val nested = Files.createDirectory(invalid.resolve(tunnelName))
        val marker = Files.writeString(nested.resolve("marker"), "unrelated")
        assertThrows(IllegalArgumentException::class.java) { invoke("deleteTree", invalid, root) }
        assertThrows(IllegalArgumentException::class.java) { invoke("deleteTree", nested, root) }
        assertThrows(IllegalArgumentException::class.java) { invoke("requireSecureDirectory", marker) }
        assertEquals("unrelated", Files.readString(marker))
        invoke("deleteTree", root.resolve(tunnelName), root)
        invoke("secureServiceDirectory", root.resolve("missing"), false)
        assertFalse(Files.exists(root.resolve("missing")))
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `directory checks refuse symlinks before calling Win32`() {
        val alias = Files.createSymbolicLink(root.resolve(tunnelName), root)
        assertThrows(IllegalArgumentException::class.java) { invoke("requireSecureDirectory", alias) }
        assertTrue(Files.isSymbolicLink(alias))
    }

    @Test
    fun `machine protection refuses empty profile without invoking DPAPI`() {
        assertThrows(IllegalArgumentException::class.java) { invoke("protectForMachine", byteArrayOf(), tunnelName) }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `machine protection clears caller bytes and returns separate encrypted content`() {
        val profile = "[Interface]\nAddress=192.0.2.1/32".toByteArray()
        val input = profile.copyOf()
        val encrypted = invoke("protectForMachine", input, tunnelName) as ByteArray
        try {
            assertTrue(input.all { it == 0.toByte() })
            assertTrue(encrypted.isNotEmpty())
            assertFalse(encrypted.contentEquals(profile))
        } finally {
            encrypted.fill(0)
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `process wait wrapper distinguishes timeout from signal and closes an owned event once`() {
        val kernel = WindowsSystemLibraries.kernel32
        val event = checkNotNull(
            kernel.getFunction("CreateEventW", Function.ALT_CONVENTION)
                .invokePointer(arrayOf(Pointer.NULL, 1, 0, Pointer.NULL))
        )
        val handle = WindowsAmneziaWarpProcessHandle(event)
        handle.use {
            assertFalse(it.awaitExit(0))
            assertTrue(kernel.getFunction("SetEvent", Function.ALT_CONVENTION).invokeInt(arrayOf(event)) != 0)
            assertTrue(it.awaitExit(50))
        }
        handle.close()
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `native runtime cleanup removes owned temporary files and leaves neighboring data untouched`() {
        val directory = Files.createDirectory(root.resolve(tunnelName))
        val other = Files.writeString(root.resolve("unrelated"), "keep")
        val nested = Files.createDirectory(directory.resolve("nested"))
        Files.writeString(nested.resolve("fixture.conf.dpapi"), "inert")
        Files.writeString(directory.resolve("wintun.dll"), "inert")
        var checks = 0
        WindowsWarpRuntimeTreeCleaner(
            runtimeRoot = root,
            tunnelDirectory = directory,
            assertTunnelUnregistered = { checks++ },
            requireSecureDirectory = { invoke("requireSecureDirectory", it) },
        ).delete()
        assertTrue(checks >= 5)
        assertFalse(Files.exists(directory))
        assertEquals("keep", Files.readString(other))
    }

    @Test
    fun `command runner checks exit status without exposing child arguments`() {
        val windows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
        val java = Path.of(System.getProperty("java.home"), "bin", if (windows) "java.exe" else "java")
        invoke("runCommand", java, root, arrayOf("-version"))
        val failure = assertThrows(IOException::class.java) {
            invoke("runCommand", java, root, arrayOf("--invalid-warp-fixture-option"))
        }
        assertEquals("AmneziaWG Windows service command failed.", failure.message)
        val output = invoke("runCaptured", java, listOf("-version")) as String
        assertTrue(output.contains(System.getProperty("java.version")))
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `readonly configuration reports its role and can be removed after a retry`() {
        val directory = Files.createDirectory(root.resolve(tunnelName))
        val profile = Files.writeString(directory.resolve("fixture.conf.dpapi"), "inert")
        val cleaner = WindowsWarpRuntimeTreeCleaner(
            runtimeRoot = root,
            tunnelDirectory = directory,
            assertTunnelUnregistered = {},
            requireSecureDirectory = { invoke("requireSecureDirectory", it) },
        )
        Files.setAttribute(profile, "dos:readonly", true)
        try {
            val failure = assertThrows(WindowsWarpRuntimeDeletionFailure::class.java) { cleaner.delete() }
            assertEquals(WindowsWarpRuntimeFileRole.ENCRYPTED_CONFIG, failure.role)
            assertTrue(failure.isReadOnly)
            assertEquals(WindowsWarpRuntimeFileDeletion.ERROR_ACCESS_DENIED, failure.errorCode)
            assertEquals("inert", Files.readString(profile))
        } finally {
            if (Files.exists(profile)) Files.setAttribute(profile, "dos:readonly", false)
        }
        cleaner.delete()
        assertFalse(Files.exists(directory))
    }

    private fun invoke(name: String, vararg args: Any): Any? {
        val method = provider.javaClass.declaredMethods.single { it.name == name }
        method.isAccessible = true
        return try {
            method.invoke(provider, *args)
        } catch (error: InvocationTargetException) {
            throw error.targetException
        }
    }
}
