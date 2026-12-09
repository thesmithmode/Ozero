package ru.ozero.desktop.vpn.windows

import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsAmneziaWarpLifecycleCleanupTest {
    @Test
    fun `service process wait stops after exit timeout and never waits past shared deadline`() {
        var now = 0L
        var secondWaits = 0
        val first = WindowsAmneziaWarpProcessExitHandle { timeoutMillis ->
            assertEquals(5_000, timeoutMillis)
            false
        }
        val second = WindowsAmneziaWarpProcessExitHandle {
            secondWaits++
            true
        }

        assertFalse(
            WindowsAmneziaWarpProcessWait.awaitAll(
                listOf(first, second),
                timeoutMillis = 5_000,
                nowNanos = { now },
            ),
        )
        assertEquals(0, secondWaits)

        val deadlinePassedDuringFirstWait = listOf(
            WindowsAmneziaWarpProcessExitHandle { timeoutMillis ->
                assertEquals(5_000, timeoutMillis)
                now += TimeUnit.SECONDS.toNanos(6)
                true
            },
            second,
        )
        assertFalse(
            WindowsAmneziaWarpProcessWait.awaitAll(
                deadlinePassedDuringFirstWait,
                timeoutMillis = 5_000,
                nowNanos = { now },
            ),
        )
        assertEquals(0, secondWaits)
    }

    @Test
    fun `runtime cleanup treats missing targets as complete without another delete`() {
        var inspections = 0
        var deleteAttempts = 0
        var registrationChecks = 0
        WindowsWarpRuntimeFileDeletion.delete(
            assertTunnelUnregistered = { registrationChecks++ },
            inspect = {
                inspections++
                WindowsWarpRuntimeDeleteTarget(
                    WindowsWarpRuntimeFileRole.EXECUTABLE,
                    isDirectory = false,
                    isReadOnly = false,
                )
            },
            delete = {
                deleteAttempts++
                WindowsWarpRuntimeDeleteResult(
                    deleted = false,
                    errorCode = WindowsWarpRuntimeFileDeletion.ERROR_FILE_NOT_FOUND,
                )
            },
            nowNanos = { 0L },
            sleepNanos = {},
        )

        assertEquals(1, inspections)
        assertEquals(1, deleteAttempts)
        assertEquals(1, registrationChecks)

        WindowsWarpRuntimeFileDeletion.delete(
            assertTunnelUnregistered = { registrationChecks++ },
            inspect = { null },
            delete = { error("An absent target must not be deleted") },
            nowNanos = { 0L },
            sleepNanos = {},
        )
        assertEquals(2, registrationChecks)
    }

    @Test
    fun `runtime cleanup refuses transient retries for directories and readonly files`() {
        val targets = listOf(
            WindowsWarpRuntimeDeleteTarget(
                WindowsWarpRuntimeFileRole.DIRECTORY,
                isDirectory = true,
                isReadOnly = false,
            ),
            WindowsWarpRuntimeDeleteTarget(
                WindowsWarpRuntimeFileRole.SUPPORT_DLL,
                isDirectory = false,
                isReadOnly = true,
            ),
        )

        targets.forEach { target ->
            var attempts = 0
            var sleeps = 0
            assertThrows(WindowsWarpRuntimeDeletionFailure::class.java) {
                WindowsWarpRuntimeFileDeletion.delete(
                    assertTunnelUnregistered = {},
                    inspect = { target },
                    delete = {
                        attempts++
                        WindowsWarpRuntimeDeleteResult(
                            deleted = false,
                            errorCode = WindowsWarpRuntimeFileDeletion.ERROR_SHARING_VIOLATION,
                        )
                    },
                    nowNanos = { 0L },
                    sleepNanos = { sleeps++ },
                )
            }
            assertEquals(1, attempts)
            assertEquals(0, sleeps)
        }
    }
}
