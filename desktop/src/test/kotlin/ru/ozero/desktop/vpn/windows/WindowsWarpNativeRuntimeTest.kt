package ru.ozero.desktop.vpn.windows

import com.sun.jna.LastErrorException
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.WinCrypt
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

class WindowsWarpNativeRuntimeTest {
    @TempDir
    lateinit var root: Path
    private val tunnel = "ozero123456789"
    private val provider = WindowsAmneziaWarpSessionProvider()

    @Test
    fun `pipe ownership refuses invalid adapter names before querying service identity`() {
        listOf("", "ozero", "ozero1234567890", "ozero12345678/").forEach { name ->
            assertThrows(IllegalArgumentException::class.java) {
                WindowsAmneziaWarpServiceProcessInspector.ownsPipe(name, 42)
            }
        }
    }

    @Test
    fun `machine protection validates returned buffer and erases both plaintext copies on every outcome`() {
        val encrypted = Memory(3).apply { write(0, byteArrayOf(5, 6, 7), 0, 3) }
        for (case in listOf("success", "failed", "null", "empty", "large", "free failed", "call threw")) {
            val api = FakeWindowsLibrary()
            val profile = byteArrayOf(1, 2, 3)
            lateinit var input: Pointer
            val freed = mutableListOf<Any?>()
            api.onInt = { name, args ->
                assertEquals("CryptProtectData", name)
                val blob = args.first() as WinCrypt.DATA_BLOB
                input = blob.pbData
                assertArrayEquals(profile, input.getByteArray(0, blob.cbData))
                assertEquals(tunnel, args[1].toString())
                assertEquals(listOf(null, null, null, 5), args.slice(2..5))
                (args.last() as WinCrypt.DATA_BLOB).apply {
                    pbData = if (case == "null") null else encrypted
                    cbData = when (case) {
                        "empty" -> 0
                        "large" -> 131073
                        else -> 3
                    }
                    write()
                }
                if (case == "call threw") throw IOException("native call failed after allocation")
                if (case == "failed") 0 else 1
            }
            api.onPointer = { _, args ->
                freed += args.single()
                if (case == "free failed") error("failed release")
                null
            }
            fun protect() = provider.protectProfile(profile, tunnel, { api }, { api })

            if (case == "success" || case == "free failed") {
                assertArrayEquals(byteArrayOf(5, 6, 7), protect())
            } else {
                assertThrows(IOException::class.java) { protect() }
            }
            assertArrayEquals(ByteArray(3), profile)
            assertArrayEquals(ByteArray(3), input.getByteArray(0, 3))
            assertEquals(if (case == "null") emptyList<Any?>() else listOf(encrypted), freed)
            val expected = if (case == "null") listOf("CryptProtectData") else listOf("CryptProtectData", "LocalFree")
            assertEquals(expected, api.calls)
        }
    }

    @Test
    fun `unavailable DPAPI still clears the input bytes`() {
        val profile = byteArrayOf(7, 8)
        assertThrows(UnsatisfiedLinkError::class.java) {
            provider.protectProfile(profile, tunnel, { throw UnsatisfiedLinkError() }, { error("Unexpected load") })
        }
        assertArrayEquals(ByteArray(2), profile)
    }

    @Test
    fun `unavailable reparse and mismatched native attributes stop deletion before the native call`() {
        val directory = Files.createDirectory(root.resolve(tunnel))
        val executable = Files.writeString(directory.resolve("amneziawg.exe"), "retained")
        for (attributes in listOf(-1, 0x400, 0x10)) {
            val cleaner = WindowsWarpRuntimeTreeCleaner(
                root, directory, {}, {},
                attributesFor = { attributes },
                deleteNative = { _, _ -> error("Untrusted target") },
            )
            val failure = assertThrows(IllegalArgumentException::class.java) { cleaner.delete() }
            val diagnostic = if (attributes == 0x10) "unexpected filesystem type" else "unavailable or reparse"
            assertTrue(failure.message.orEmpty().contains(diagnostic))
            assertEquals("retained", Files.readString(executable))
        }
    }

    @Test
    fun `cleanup retains readonly errors then deletes files before their parent directory`() {
        val directory = Files.createDirectory(root.resolve(tunnel))
        val config = Files.writeString(directory.resolve("$tunnel.conf.dpapi"), "inert")
        val attempts = mutableListOf<Pair<String, Path>>()
        var readonly = true
        val cleaner = WindowsWarpRuntimeTreeCleaner(
            root, directory, {}, {},
            attributesFor = {
                when {
                    it == directory -> 0x10
                    readonly -> 1
                    else -> 0
                }
            },
            deleteNative = { function, path ->
                attempts += function to path
                if (readonly) throw LastErrorException(5)
                Files.delete(path)
                1
            },
        )

        val failure = assertThrows(WindowsWarpRuntimeDeletionFailure::class.java) { cleaner.delete() }
        assertTrue(failure.isReadOnly)
        assertEquals(WindowsWarpRuntimeFileRole.ENCRYPTED_CONFIG, failure.role)
        assertEquals(5, failure.errorCode)
        readonly = false
        cleaner.delete()
        assertFalse(Files.exists(directory))
        assertEquals(
            listOf("DeleteFileW" to config, "DeleteFileW" to config, "RemoveDirectoryW" to directory),
            attempts,
        )
    }

    @Test
    fun `a failed native return preserves the thread last error`() {
        val directory = Files.createDirectory(root.resolve(tunnel))
        val previous = Native.getLastError()
        try {
            val cleaner = WindowsWarpRuntimeTreeCleaner(
                root, directory, {}, {},
                attributesFor = { 0x10 },
                deleteNative = { _, _ ->
                    Native.setLastError(5)
                    0
                },
            )
            val failure = assertThrows(WindowsWarpRuntimeDeletionFailure::class.java) { cleaner.delete() }
            assertEquals(5, failure.errorCode)
            assertEquals(WindowsWarpRuntimeFileRole.DIRECTORY, failure.role)
            assertFalse(failure.isReadOnly)
        } finally {
            Native.setLastError(previous)
        }
    }
}
