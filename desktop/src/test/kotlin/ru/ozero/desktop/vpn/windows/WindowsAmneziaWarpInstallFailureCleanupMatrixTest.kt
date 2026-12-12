package ru.ozero.desktop.vpn.windows

import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsAmneziaWarpInstallFailureCleanupMatrixTest {
    @Test
    fun `failure before install skips service recovery and removes staged runtime`() {
        val order = mutableListOf<String>()
        val original = IOException("staging failed")

        assertSame(
            original,
            assertThrows(IOException::class.java) {
                WindowsAmneziaWarpInstallFailureCleanup.rethrow(
                    original,
                    installAttempted = false,
                    recover = { order += "recover" },
                    deleteRuntime = { order += "delete" },
                )
            },
        )

        assertEquals(listOf("delete"), order)
    }

    @Test
    fun `install failure recovers service before deleting staged runtime`() {
        val order = mutableListOf<String>()
        val original = IllegalArgumentException("install rejected")

        assertSame(
            original,
            assertThrows(IllegalArgumentException::class.java) {
                WindowsAmneziaWarpInstallFailureCleanup.rethrow(
                    original,
                    installAttempted = true,
                    recover = { order += "recover" },
                    deleteRuntime = { order += "delete" },
                )
            },
        )

        assertEquals(listOf("recover", "delete"), order)
    }

    @Test
    fun `recovery failure preserves pending cleanup and suppresses recovery and staged deletion failures`() {
        val original = IllegalStateException("install failed")
        val recoveryFailure = IOException("service remains registered")
        val deletionFailure = IOException("staged files remain")
        var deletionAttempts = 0

        val wrapped = assertThrows(IOException::class.java) {
            WindowsAmneziaWarpInstallFailureCleanup.rethrow(
                original,
                installAttempted = true,
                recover = { throw recoveryFailure },
                deleteRuntime = {
                    deletionAttempts++
                    throw deletionFailure
                },
            )
        }

        assertEquals("AmneziaWG installation failed and service cleanup remains pending.", wrapped.message)
        assertSame(original, wrapped.cause)
        assertEquals(listOf(recoveryFailure), original.suppressed.toList())
        assertEquals(0, deletionAttempts)
    }

    @Test
    fun `non argument runtime failure is wrapped and staged deletion failure is suppressed`() {
        val original = IllegalStateException("unexpected")
        val deletionFailure = IOException("delete denied")

        val wrapped = assertThrows(IOException::class.java) {
            WindowsAmneziaWarpInstallFailureCleanup.rethrow(
                original,
                installAttempted = false,
                recover = { error("Recovery must not run before installation") },
                deleteRuntime = { throw deletionFailure },
            )
        }

        assertEquals("The official AmneziaWG Windows tunnel service could not be started.", wrapped.message)
        assertSame(original, wrapped.cause)
        assertEquals(listOf(deletionFailure), original.suppressed.toList())
    }
}
