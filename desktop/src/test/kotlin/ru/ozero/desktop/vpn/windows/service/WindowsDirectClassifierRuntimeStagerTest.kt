package ru.ozero.desktop.vpn.windows.service

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class WindowsDirectClassifierRuntimeStagerTest {
    private val caller = WindowsPipeCaller("S-1-5-21-100", 1, 123, true)

    @Test
    fun `only two verified bundled files enter a caller read-only protected directory`(@TempDir root: Path) {
        val events = mutableListOf<String>()
        val id = UUID.randomUUID()
        val stager = stager(root, events)
        val runtime = stager.stage(caller, id)
        assertEquals(root.resolve(id.toString()).resolve("sing-box.exe"), runtime.executable)
        assertEquals("exe", Files.readString(runtime.executable))
        assertEquals("dll", Files.readString(runtime.directory.resolve("libcronet.dll")))
        assertEquals(
            listOf("root", "protect:S-1-5-21-100", "verify-dir", "verify-exe", "verify-dll", "verify-dir"),
            events,
        )
        runtime.close()
        runtime.close()
        assertFalse(Files.exists(runtime.directory))
    }

    @Test
    fun `failed verification removes partial runtime or retains cleanup for retry`(@TempDir root: Path) {
        val events = mutableListOf<String>()
        var deletes = 0
        val stager = stager(root, events, verify = { _, _ -> false }, delete = { directory ->
            deletes++
            if (deletes == 1) throw IOException("cleanup pending")
            deleteTree(directory)
        })
        val id = UUID.randomUUID()
        val failure = assertThrows(WindowsDirectRuntimeStartFailure::class.java) { stager.stage(caller, id) }
        assertTrue(Files.isDirectory(root.resolve(id.toString())))
        failure.retained.close()
        assertFalse(Files.exists(root.resolve(id.toString())))
        assertEquals(2, deletes)
    }

    @Test
    fun `recovery refuses active and unexpected entries before retrying cleanup`(@TempDir root: Path) {
        val events = mutableListOf<String>()
        var active = true
        val stager = stager(root, events, inUse = { active })
        val runtime = stager.stage(caller, UUID.randomUUID())
        assertThrows(IllegalStateException::class.java) { stager.recover() }
        assertTrue(Files.exists(runtime.directory))
        active = false
        stager.recover()
        assertFalse(Files.exists(runtime.directory))
        val unexpected = Files.createDirectory(root.resolve("unexpected"))
        assertThrows(IllegalArgumentException::class.java) { stager.recover() }
        assertTrue(Files.exists(unexpected))
    }

    @Test
    fun `new runtime objects use system owned creation before protection and verification`(@TempDir root: Path) {
        val events = mutableListOf<String>()
        val stager = WindowsDirectClassifierRuntimeStager(
            prepareRoot = { root },
            createDirectory = { path ->
                events += "create-directory"
                Files.createDirectory(path)
            },
            createFile = { path ->
                events += "create-${path.fileName}"
                Files.newOutputStream(path, java.nio.file.StandardOpenOption.CREATE_NEW)
            },
            protectSession = { _, _ -> events += "protect" },
            verifyDirectory = { events += "verify-directory" },
            openResource = { "payload".byteInputStream() },
            verifyFile = { path, _ ->
                events += "verify-${path.fileName}"
                true
            },
            deleteTree = ::deleteTree,
        )
        val runtime = stager.stage(caller, UUID.randomUUID())
        assertEquals(
            listOf(
                "create-directory", "protect", "verify-directory", "create-sing-box.exe",
                "verify-sing-box.exe", "create-libcronet.dll", "verify-libcronet.dll", "verify-directory",
            ),
            events,
        )
        runtime.close()
    }

    @Test
    fun `existing session directory is never overwritten or removed`(@TempDir root: Path) {
        val id = UUID.randomUUID()
        val existing = Files.createDirectory(root.resolve(id.toString()))
        val marker = Files.writeString(existing.resolve("foreign"), "keep")
        val events = mutableListOf<String>()
        val stager = stager(root, events)
        assertThrows(java.nio.file.FileAlreadyExistsException::class.java) { stager.stage(caller, id) }
        assertEquals("keep", Files.readString(marker))
        assertEquals(listOf("root"), events)
    }

    private fun stager(
        root: Path,
        events: MutableList<String>,
        verify: (Path, ByteArray) -> Boolean = { path, digest ->
            MessageDigest.isEqual(digest, MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)))
        },
        delete: (Path) -> Unit = ::deleteTree,
        inUse: (Path) -> Boolean = { false },
    ) = WindowsDirectClassifierRuntimeStager(
        prepareRoot = {
            events += "root"
            root
        },
        protectSession = { _, sid -> events += "protect:$sid" },
        verifyDirectory = { events += "verify-dir" },
        openResource = { resource ->
            if (resource.endsWith("sing-box.exe")) "exe".byteInputStream() else "dll".byteInputStream()
        },
        verifyFile = { path, digest ->
            events += if (path.fileName.toString().endsWith(".exe")) "verify-exe" else "verify-dll"
            verify(path, digest)
        },
        deleteTree = delete,
        runtimeInUse = inUse,
    )

    private fun deleteTree(path: Path) {
        Files.walk(path).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
    }
}
