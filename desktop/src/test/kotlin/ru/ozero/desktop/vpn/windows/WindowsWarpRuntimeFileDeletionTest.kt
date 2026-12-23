package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

class WindowsWarpRuntimeFileDeletionTest {
    @Test
    fun `service reappearing during retry prevents further runtime deletion`() {
        var checks = 0
        var deletes = 0
        var now = 0L
        val target = WindowsWarpRuntimeDeleteTarget(
            WindowsWarpRuntimeFileRole.EXECUTABLE,
            isDirectory = false,
            isReadOnly = false,
        )
        val serviceFailure = IllegalStateException("service registered again")
        val failure = assertThrows(IllegalStateException::class.java) {
            WindowsWarpRuntimeFileDeletion.delete(
                assertTunnelUnregistered = {
                    checks++
                    if (checks == 2) throw serviceFailure
                },
                inspect = { target },
                delete = {
                    deletes++
                    WindowsWarpRuntimeDeleteResult(false, WindowsWarpRuntimeFileDeletion.ERROR_SHARING_VIOLATION)
                },
                nowNanos = { now },
                sleepNanos = { now += it },
            )
        }
        assertTrue(failure === serviceFailure)
        assertEquals(2, checks)
        assertEquals(1, deletes)
    }

    @Test
    fun `sharing failure retries under repeated service absence checks then succeeds`() {
        var now = 0L
        var serviceChecks = 0
        var attempts = 0
        val target = WindowsWarpRuntimeDeleteTarget(
            WindowsWarpRuntimeFileRole.EXECUTABLE,
            isDirectory = false,
            isReadOnly = false,
        )

        WindowsWarpRuntimeFileDeletion.delete(
            assertTunnelUnregistered = { serviceChecks++ },
            inspect = { target },
            delete = {
                attempts++
                when (attempts) {
                    1, 2 -> WindowsWarpRuntimeDeleteResult(
                        false,
                        WindowsWarpRuntimeFileDeletion.ERROR_SHARING_VIOLATION,
                    )
                    else -> WindowsWarpRuntimeDeleteResult(true)
                }
            },
            nowNanos = { now },
            sleepNanos = { now += it },
        )

        assertEquals(3, attempts)
        assertEquals(3, serviceChecks)
    }

    @Test
    fun `readonly access denial and unrelated errors fail without retry`() {
        var attempts = 0
        val readonlyFile = WindowsWarpRuntimeDeleteTarget(
            WindowsWarpRuntimeFileRole.SUPPORT_DLL,
            isDirectory = false,
            isReadOnly = true,
        )
        val readonlyFailure = assertThrows(java.io.IOException::class.java) {
            WindowsWarpRuntimeFileDeletion.delete(
                assertTunnelUnregistered = {},
                inspect = { readonlyFile },
                delete = {
                    attempts++
                    WindowsWarpRuntimeDeleteResult(false, WindowsWarpRuntimeFileDeletion.ERROR_ACCESS_DENIED)
                },
                nowNanos = { 0L },
                sleepNanos = {},
            )
        }
        assertTrue(readonlyFailure.message.orEmpty().contains("role=SUPPORT_DLL"))
        assertTrue(readonlyFailure.message.orEmpty().contains("readonly=true"))
        assertEquals(1, attempts)

        val otherFailure = assertThrows(java.io.IOException::class.java) {
            WindowsWarpRuntimeFileDeletion.delete(
                assertTunnelUnregistered = {},
                inspect = { readonlyFile.copy(isReadOnly = false) },
                delete = {
                    attempts++
                    WindowsWarpRuntimeDeleteResult(false, 87)
                },
                nowNanos = { 0L },
                sleepNanos = {},
            )
        }
        assertTrue(otherFailure.message.orEmpty().contains("win32Error=87"))
        assertEquals(2, attempts)
    }

    @Test
    fun `access denied fails immediately as a persistent file denial`() {
        var attempts = 0
        val target = WindowsWarpRuntimeDeleteTarget(
            WindowsWarpRuntimeFileRole.SUPPORT_DLL,
            isDirectory = false,
            isReadOnly = false,
        )
        val failure = assertThrows(java.io.IOException::class.java) {
            WindowsWarpRuntimeFileDeletion.delete(
                assertTunnelUnregistered = {},
                inspect = { target },
                delete = {
                    attempts++
                    WindowsWarpRuntimeDeleteResult(false, WindowsWarpRuntimeFileDeletion.ERROR_ACCESS_DENIED)
                },
                nowNanos = { 0L },
                sleepNanos = {},
            )
        }

        assertEquals(1, attempts)
        assertTrue(failure.message.orEmpty().contains("role=SUPPORT_DLL"))
        assertTrue(failure.message.orEmpty().contains("win32Error=5"))
        assertTrue(failure is WindowsWarpRuntimeDeletionFailure)
        if (failure is WindowsWarpRuntimeDeletionFailure) {
            assertEquals(WindowsWarpRuntimeFileRole.SUPPORT_DLL, failure.role)
            assertEquals(5, failure.errorCode)
            assertEquals(false, failure.isReadOnly)
        }
    }

    @Test
    fun `sharing failures remain bounded by the retry attempt limit`() {
        var now = 0L
        var attempts = 0
        val target = WindowsWarpRuntimeDeleteTarget(
            WindowsWarpRuntimeFileRole.SUPPORT_DLL,
            isDirectory = false,
            isReadOnly = false,
        )
        val failure = assertThrows(java.io.IOException::class.java) {
            WindowsWarpRuntimeFileDeletion.delete(
                assertTunnelUnregistered = {},
                inspect = { target },
                delete = {
                    attempts++
                    WindowsWarpRuntimeDeleteResult(false, WindowsWarpRuntimeFileDeletion.ERROR_SHARING_VIOLATION)
                },
                nowNanos = { now },
                sleepNanos = { now += it },
            )
        }

        assertEquals(6, attempts)
        assertTrue(failure.message.orEmpty().contains("role=SUPPORT_DLL"))
        assertTrue(failure.message.orEmpty().contains("win32Error=32"))
    }

    @Test
    fun `access denied retries stop when the monotonic budget expires`() {
        var now = 0L
        var attempts = 0
        val failure = assertThrows(java.io.IOException::class.java) {
            WindowsWarpRuntimeFileDeletion.delete(
                assertTunnelUnregistered = {},
                inspect = {
                    WindowsWarpRuntimeDeleteTarget(
                        WindowsWarpRuntimeFileRole.EXECUTABLE,
                        isDirectory = false,
                        isReadOnly = false,
                    )
                },
                delete = {
                    attempts++
                    now += TimeUnit.MILLISECONDS.toNanos(1_600)
                    WindowsWarpRuntimeDeleteResult(false, WindowsWarpRuntimeFileDeletion.ERROR_ACCESS_DENIED)
                },
                nowNanos = { now },
                sleepNanos = {},
            )
        }

        assertEquals(1, attempts)
        assertTrue(failure.message.orEmpty().contains("role=EXECUTABLE"))
    }

    @Test
    fun `runtime file roles are allowlisted`() {
        assertEquals(
            WindowsWarpRuntimeFileRole.EXECUTABLE,
            WindowsWarpRuntimeFileDeletion.role("amneziawg.exe", isDirectory = false),
        )
        assertEquals(
            WindowsWarpRuntimeFileRole.SUPPORT_DLL,
            WindowsWarpRuntimeFileDeletion.role("wintun.dll", isDirectory = false),
        )
        assertEquals(
            WindowsWarpRuntimeFileRole.ENCRYPTED_CONFIG,
            WindowsWarpRuntimeFileDeletion.role("ozero123456789.conf.dpapi", isDirectory = false),
        )
        assertEquals(
            WindowsWarpRuntimeFileRole.DIRECTORY,
            WindowsWarpRuntimeFileDeletion.role("ozero123456789", isDirectory = true),
        )
        assertEquals(
            WindowsWarpRuntimeFileRole.OTHER,
            WindowsWarpRuntimeFileDeletion.role("unrecognized.bin", isDirectory = false),
        )
    }

    @Test
    fun `interrupted retry sleep restores the interrupt flag and aborts cleanup`() {
        val thread = Thread.currentThread()
        val wasInterrupted = Thread.interrupted()
        try {
            thread.interrupt()
            val failure = assertThrows(java.io.IOException::class.java) {
                WindowsWarpRuntimeFileDeletion.delete(
                    assertTunnelUnregistered = {},
                    inspect = {
                        WindowsWarpRuntimeDeleteTarget(
                            WindowsWarpRuntimeFileRole.EXECUTABLE,
                            isDirectory = false,
                            isReadOnly = false,
                        )
                    },
                    delete = {
                        WindowsWarpRuntimeDeleteResult(
                            deleted = false,
                            errorCode = WindowsWarpRuntimeFileDeletion.ERROR_SHARING_VIOLATION,
                        )
                    },
                )
            }
            assertTrue(failure.message.orEmpty().contains("retry was interrupted"))
            assertTrue(thread.isInterrupted)
        } finally {
            Thread.interrupted()
            if (wasInterrupted) thread.interrupt()
        }
    }
}
