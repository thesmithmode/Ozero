package ru.ozero.desktop.vpn.windows

import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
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

    @Test
    fun `runtime cleanup retries transient file failures and revalidates service state on every attempt`() {
        var registrationChecks = 0
        var inspections = 0
        var deleteAttempts = 0
        val sleeps = mutableListOf<Long>()
        WindowsWarpRuntimeFileDeletion.delete(
            assertTunnelUnregistered = { registrationChecks++ },
            inspect = {
                inspections++
                WindowsWarpRuntimeDeleteTarget(
                    WindowsWarpRuntimeFileRole.ENCRYPTED_CONFIG,
                    isDirectory = false,
                    isReadOnly = false,
                )
            },
            delete = {
                deleteAttempts++
                if (deleteAttempts < 3) {
                    WindowsWarpRuntimeDeleteResult(
                        deleted = false,
                        errorCode = WindowsWarpRuntimeFileDeletion.ERROR_SHARING_VIOLATION,
                    )
                } else {
                    WindowsWarpRuntimeDeleteResult(deleted = true)
                }
            },
            nowNanos = { 0L },
            sleepNanos = { sleeps += it },
        )

        assertEquals(3, registrationChecks)
        assertEquals(3, inspections)
        assertEquals(3, deleteAttempts)
        assertEquals(listOf(TimeUnit.MILLISECONDS.toNanos(100), TimeUnit.MILLISECONDS.toNanos(100)), sleeps)
    }

    @Test
    fun `runtime cleanup stops transient file retries when the shared retry budget expires`() {
        var nowNanos = 0L
        var deleteAttempts = 0
        var registrationChecks = 0
        assertThrows(WindowsWarpRuntimeDeletionFailure::class.java) {
            WindowsWarpRuntimeFileDeletion.delete(
                assertTunnelUnregistered = { registrationChecks++ },
                inspect = {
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
                        errorCode = WindowsWarpRuntimeFileDeletion.ERROR_LOCK_VIOLATION,
                    )
                },
                nowNanos = { nowNanos },
                sleepNanos = { nowNanos += TimeUnit.MILLISECONDS.toNanos(1_600) },
            )
        }

        assertEquals(2, deleteAttempts)
        assertEquals(2, registrationChecks)
    }

    @Test
    fun `runtime cleanup does not retry permanent file failures`() {
        var deleteAttempts = 0
        val failure = assertThrows(WindowsWarpRuntimeDeletionFailure::class.java) {
            WindowsWarpRuntimeFileDeletion.delete(
                assertTunnelUnregistered = {},
                inspect = {
                    WindowsWarpRuntimeDeleteTarget(
                        WindowsWarpRuntimeFileRole.SUPPORT_DLL,
                        isDirectory = false,
                        isReadOnly = false,
                    )
                },
                delete = {
                    deleteAttempts++
                    WindowsWarpRuntimeDeleteResult(
                        deleted = false,
                        errorCode = WindowsWarpRuntimeFileDeletion.ERROR_ACCESS_DENIED,
                    )
                },
                nowNanos = { 0L },
                sleepNanos = { error("Permanent failures must not be retried") },
            )
        }

        assertEquals(1, deleteAttempts)
        assertEquals(WindowsWarpRuntimeFileRole.SUPPORT_DLL, failure.role)
        assertEquals(WindowsWarpRuntimeFileDeletion.ERROR_ACCESS_DENIED, failure.errorCode)
    }

    @Test
    fun `runtime cleanup stops before another delete when service registration reappears`() {
        var registrationChecks = 0
        var inspections = 0
        var deleteAttempts = 0

        assertThrows(IllegalStateException::class.java) {
            WindowsWarpRuntimeFileDeletion.delete(
                assertTunnelUnregistered = {
                    registrationChecks++
                    check(registrationChecks == 1) { "Tunnel service was registered during cleanup" }
                },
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
                        errorCode = WindowsWarpRuntimeFileDeletion.ERROR_SHARING_VIOLATION,
                    )
                },
                nowNanos = { 0L },
                sleepNanos = {},
            )
        }

        assertEquals(2, registrationChecks)
        assertEquals(1, inspections)
        assertEquals(1, deleteAttempts)
    }

    @Test
    fun `runtime cleanup caps repeated transient file failures at the attempt limit`() {
        var registrationChecks = 0
        var deleteAttempts = 0
        var sleeps = 0
        val failure = assertThrows(WindowsWarpRuntimeDeletionFailure::class.java) {
            WindowsWarpRuntimeFileDeletion.delete(
                assertTunnelUnregistered = { registrationChecks++ },
                inspect = {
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
                        errorCode = WindowsWarpRuntimeFileDeletion.ERROR_SHARING_VIOLATION,
                    )
                },
                nowNanos = { 0L },
                sleepNanos = { sleeps++ },
            )
        }

        assertEquals(6, registrationChecks)
        assertEquals(6, deleteAttempts)
        assertEquals(5, sleeps)
        assertEquals(WindowsWarpRuntimeFileDeletion.ERROR_SHARING_VIOLATION, failure.errorCode)
    }
}
