package ru.ozero.desktop.vpn.windows.service

import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.forwarder.HevRuntimeIdentity
import ru.ozero.desktop.vpn.forwarder.HevRuntimePlatform

class WindowsPacketWintunStagingTest {
    @Test
    fun `locked DLL deletion retries only the owned file until it is available`(@TempDir root: Path) {
        val dll = root.resolve("wintun.dll")
        var attempts = 0
        var pauses = 0
        deletePacketWintunWithRetry(dll, pause = { pauses++ }) {
            attempts++
            if (attempts < 3) throw AccessDeniedException(dll.toString())
        }
        assertEquals(3, attempts)
        assertEquals(2, pauses)
    }

    @Test
    fun `permanent DLL lock remains retryable and other denied paths fail immediately`(@TempDir root: Path) {
        val dll = root.resolve("wintun.dll")
        val locked = AccessDeniedException(dll.toString())
        var attempts = 0
        val staged = WindowsStagedWintun(dll) {
            deletePacketWintunWithRetry(dll, pause = {}) {
                attempts++
                if (attempts <= 20) throw locked
            }
        }
        assertSame(locked, assertThrows(AccessDeniedException::class.java) { staged.close() })
        assertEquals(20, attempts)
        staged.close()
        assertEquals(21, attempts)

        val other = AccessDeniedException(root.resolve("other").toString())
        var otherAttempts = 0
        val otherFailure = assertThrows(AccessDeniedException::class.java) {
            deletePacketWintunWithRetry(dll, pause = { error("must not wait") }) {
                otherAttempts++
                throw other
            }
        }
        assertSame(other, otherFailure)
        assertEquals(1, otherAttempts)
    }

    @Test
    fun `interrupted retry retains the access failure and interrupt status`(@TempDir root: Path) {
        val dll = root.resolve("wintun.dll")
        val locked = AccessDeniedException(dll.toString())
        val interrupted = InterruptedException("interrupted")
        try {
            val failure = assertThrows(AccessDeniedException::class.java) {
                deletePacketWintunWithRetry(dll, pause = { throw interrupted }) { throw locked }
            }
            assertSame(locked, failure)
            assertSame(interrupted, failure.suppressed.single())
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `only pinned Wintun is staged under protected lease directory and close removes it`(@TempDir root: Path) {
        val bytes = byteArrayOf(1, 2, 3)
        val id = UUID.randomUUID()
        val acl = mutableListOf<Path>()
        val backend = backend(root, bytes, sha256(bytes), restrict = { acl.add(it) })
        val staged = backend.stagePacketWintun(id)
        assertTrue(acl.single() == root.resolve(id.toString()))
        assertArrayEquals(bytes, Files.readAllBytes(staged.dll))
        staged.close()
        staged.close()
        assertFalse(Files.exists(root.resolve(id.toString())))
    }

    @Test
    fun `bad digest or failed ACL cannot produce a loadable DLL`(@TempDir root: Path) {
        val bytes = byteArrayOf(1, 2, 3)
        val id = UUID.randomUUID()
        val wrongDigest = backend(root, bytes, sha256(byteArrayOf(4)))
        assertThrows(IOException::class.java) { wrongDigest.stagePacketWintun(id) }
        assertFalse(Files.exists(root.resolve(id.toString())))
        val denied = backend(root, bytes, sha256(bytes), restrict = { error("ACL") })
        assertThrows(IllegalStateException::class.java) { denied.stagePacketWintun(id) }
        assertFalse(Files.exists(root.resolve(id.toString())))
    }

    @Test
    fun `failed staging cleanup remains owned for retry`(@TempDir root: Path) {
        val bytes = byteArrayOf(1)
        val id = UUID.randomUUID()
        var deletionAttempts = 0
        val backend = backend(
            root, bytes, sha256(bytes), restrict = { error("ACL") },
            delete = {
                deletionAttempts++
                if (deletionAttempts == 1) throw IOException("locked")
                Files.delete(it)
            },
        )
        val failure = assertThrows(WindowsPacketStartFailure::class.java) { backend.stagePacketWintun(id) }
        assertTrue(Files.isDirectory(root.resolve(id.toString())))
        failure.retained.close()
        assertFalse(Files.exists(root.resolve(id.toString())))
    }

    private fun backend(
        root: Path,
        bytes: ByteArray,
        digest: String,
        restrict: (Path) -> Unit = {},
        delete: ((Path) -> Unit)? = null,
    ) = WindowsHevTunnelServiceBackend(
        isWindowsHost = { true },
        runtimeRootProvider = { root },
        runtimeProvider = { HevRuntimeIdentity("fixture", HevRuntimePlatform.WINDOWS_X86_64, digest, digest) },
        restrictAcl = restrict,
        securePath = {},
        resourceReader = { _, _ -> bytes },
        treeDeleter = delete,
    )

    private fun sha256(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
