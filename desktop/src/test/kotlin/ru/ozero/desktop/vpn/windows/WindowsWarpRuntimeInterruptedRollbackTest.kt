package ru.ozero.desktop.vpn.windows

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CancellationException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class WindowsWarpRuntimeInterruptedRollbackTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `install rollback stops on service reappearance and a new sweep only visits surviving files`() {
        val session = Files.createDirectory(root.resolve("ozero123456789"))
        val marker = Files.writeString(root.resolve("other-session"), "untouched")
        val binary = Files.writeString(session.resolve("amneziawg.exe"), "fixture")
        val config = Files.writeString(session.resolve("ozero123456789.conf.dpapi"), "fixture")
        val dll = Files.writeString(session.resolve("wintun.dll"), "fixture")
        var registered = true
        var interrupted = false
        val observed = mutableListOf<WindowsWarpRuntimeFileRole>()
        val conflict = IllegalStateException("service registered again")
        val cleaner = WindowsWarpRuntimeTreeCleaner(
            runtimeRoot = root,
            tunnelDirectory = session,
            assertTunnelUnregistered = { if (registered) throw conflict },
            requireSecureDirectory = { throw AssertionError("Native inspection is not part of this fixture") },
            inspectOverride = { path ->
                val directory = Files.isDirectory(path)
                WindowsWarpRuntimeDeleteTarget(
                    WindowsWarpRuntimeFileDeletion.role(path.fileName.toString(), directory),
                    directory,
                    false,
                )
            },
            deleteOverride = { path, target ->
                observed += target.role
                Files.delete(path)
                if (!interrupted) {
                    interrupted = true
                    registered = true
                }
                WindowsWarpRuntimeDeleteResult(true)
            },
        )

        val failure = IOException("installation interrupted")
        val original = assertThrows(IOException::class.java) {
            WindowsAmneziaWarpInstallFailureCleanup.rethrow(
                failure = failure,
                installAttempted = true,
                recover = { registered = false },
                deleteRuntime = cleaner::delete,
            )
        }
        assertSame(failure, original)
        assertSame(conflict, original.suppressed.single())
        assertFalse(Files.exists(dll))
        assertTrue(Files.exists(binary))
        assertTrue(Files.exists(config))
        assertSame(conflict, assertThrows(IllegalStateException::class.java) { cleaner.delete() })
        assertEquals(listOf(WindowsWarpRuntimeFileRole.SUPPORT_DLL), observed)

        registered = false
        cleaner.delete()
        assertFalse(Files.exists(session))
        assertEquals("untouched", Files.readString(marker))
        assertEquals(
            listOf(
                WindowsWarpRuntimeFileRole.SUPPORT_DLL,
                WindowsWarpRuntimeFileRole.ENCRYPTED_CONFIG,
                WindowsWarpRuntimeFileRole.EXECUTABLE,
                WindowsWarpRuntimeFileRole.DIRECTORY,
            ),
            observed,
        )
    }

    @Test
    fun `shared retry budget truncates delay and a changed file role is inspected again`() {
        val transient = WindowsWarpRuntimeFileDeletion.ERROR_LOCK_VIOLATION
        val initial = WindowsWarpRuntimeDeleteTarget(WindowsWarpRuntimeFileRole.EXECUTABLE, false, false)
        val changed = WindowsWarpRuntimeDeleteTarget(WindowsWarpRuntimeFileRole.ENCRYPTED_CONFIG, false, true)
        val delays = mutableListOf<Long>()
        val inspected = mutableListOf<WindowsWarpRuntimeDeleteTarget>()
        var checks = 0
        val failure = assertThrows(WindowsWarpRuntimeDeletionFailure::class.java) {
            WindowsWarpRuntimeFileDeletion.delete(
                assertTunnelUnregistered = { checks++ },
                inspect = { if (delays.isEmpty()) initial else changed },
                delete = { target ->
                    inspected += target
                    WindowsWarpRuntimeDeleteResult(false, transient)
                },
                retryStartedAtNanos = 100L,
                nowNanos = { 1_500_000_000L },
                sleepNanos = delays::add,
            )
        }
        assertEquals(listOf(100L), delays)
        assertEquals(listOf(initial, changed), inspected)
        assertEquals(2, checks)
        assertTrue(failure.isReadOnly)
        assertEquals(changed.role, failure.role)
        assertEquals(transient, failure.errorCode)
    }

    @Test
    fun `disappearance after sharing conflict needs no second delete and cancellation never resumes a stale sweep`() {
        for (cancel in listOf(false, true)) {
            var inspections = 0
            var deletes = 0
            var waits = 0
            val stopped = CancellationException("shutdown")
            fun sweep() = WindowsWarpRuntimeFileDeletion.delete(
                assertTunnelUnregistered = {},
                inspect = {
                    if (inspections++ == 0) {
                        WindowsWarpRuntimeDeleteTarget(WindowsWarpRuntimeFileDeletion.role(null, false), false, false)
                    } else {
                        null
                    }
                },
                delete = { target ->
                    assertEquals(WindowsWarpRuntimeFileRole.OTHER, target.role)
                    deletes++
                    WindowsWarpRuntimeDeleteResult(false, WindowsWarpRuntimeFileDeletion.ERROR_SHARING_VIOLATION)
                },
                nowNanos = { 0L },
                sleepNanos = {
                    waits++
                    if (cancel) throw stopped
                },
            )
            if (cancel) {
                assertSame(stopped, assertThrows(CancellationException::class.java) { sweep() })
                assertEquals(1, inspections)
            } else {
                sweep()
                assertEquals(2, inspections)
            }
            assertEquals(1, waits)
            assertEquals(1, deletes)
        }
    }

    @Test
    fun `failed recovery preserves staged material even when installation was cancelled`() {
        val staged = Files.writeString(root.resolve("profile.conf.dpapi"), "fixture")
        val cancel = CancellationException("cancelled")
        val pending = IOException("service still stopping")
        val result = assertThrows(IOException::class.java) {
            WindowsAmneziaWarpInstallFailureCleanup.rethrow(
                failure = cancel,
                installAttempted = true,
                recover = { throw pending },
                deleteRuntime = { Files.delete(staged) },
            )
        }
        assertSame(cancel, result.cause)
        assertSame(pending, cancel.suppressed.single())
        assertEquals("fixture", Files.readString(staged))
    }
}
