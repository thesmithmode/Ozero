package ru.ozero.desktop.vpn.windows

import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

class WindowsWarpCleanupRevalidationMatrixTest {
    @ParameterizedTest(name = "initial error={0}, change={1}, remaining ns={2}")
    @MethodSource("cases")
    fun `transient deletion retry rechecks registration and file identity within the shared budget`(
        error: Int,
        change: String,
        remaining: Long,
    ) {
        val target = WindowsWarpRuntimeDeleteTarget(WindowsWarpRuntimeFileRole.EXECUTABLE, false, false)
        val changed = when (change) {
            "readonly" -> target.copy(role = WindowsWarpRuntimeFileRole.SUPPORT_DLL, isReadOnly = true)
            "directory" -> WindowsWarpRuntimeDeleteTarget(WindowsWarpRuntimeFileRole.DIRECTORY, true, false)
            "disappeared" -> null
            else -> target
        }
        val registrationError = IOException("registration changed")
        var registrations = 0
        var inspections = 0
        val attempts = mutableListOf<WindowsWarpRuntimeDeleteTarget>()
        val delays = mutableListOf<Long>()
        fun remove() = WindowsWarpRuntimeFileDeletion.delete(
            assertTunnelUnregistered = {
                if (++registrations > 1 && change == "registered") throw registrationError
            },
            inspect = { if (++inspections == 1) target else changed },
            delete = {
                attempts += it
                val result = when {
                    attempts.size == 1 -> error
                    change == "missing-file" -> 2
                    change == "missing-path" -> 3
                    else -> error
                }
                WindowsWarpRuntimeDeleteResult(false, result)
            },
            retryStartedAtNanos = 0,
            nowNanos = { 1_500_000_000L - remaining },
            sleepNanos = { delays += it },
        )

        when (change) {
            "registered" -> assertSame(registrationError, assertThrows(IOException::class.java) { remove() })
            "directory", "readonly" -> {
                val failure = assertThrows(WindowsWarpRuntimeDeletionFailure::class.java) { remove() }
                assertEquals(changed?.role, failure.role)
                assertEquals(changed?.isReadOnly, failure.isReadOnly)
                assertEquals(error, failure.errorCode)
            }
            else -> remove()
        }

        assertEquals(listOf(minOf(remaining, 100_000_000L)), delays)
        assertEquals(2, registrations)
        assertEquals(if (change == "registered") 1 else 2, inspections)
        assertEquals(if (change == "registered") listOf(target) else listOfNotNull(target, changed), attempts)
    }

    companion object {
        @JvmStatic
        fun cases() = listOf(32, 33).flatMap { error ->
            val changes = listOf("registered", "directory", "readonly", "disappeared", "missing-file", "missing-path")
            changes.flatMap { change ->
                listOf(1L, 100_000_000L, 500_000_000L).map { remaining -> Arguments.of(error, change, remaining) }
            }
        }
    }
}
