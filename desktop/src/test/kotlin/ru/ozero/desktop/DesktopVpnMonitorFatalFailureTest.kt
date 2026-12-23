package ru.ozero.desktop

import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

class DesktopVpnMonitorFatalFailureTest {
    @Test
    fun `fatal monitor errors propagate without retry or conversion to degraded polling`() {
        val failure = AssertionError("fixture fatal error")
        var attempts = 0
        val native = flow<Unit> {
            attempts++
            throw failure
        }
        val caught = runCatching {
            runBlocking { DesktopVpnNetworkChanges.withSafetyPolling(native, emptyFlow()).toList() }
        }.exceptionOrNull()
        assertSame(failure, caught)
        assertEquals(1, attempts)
    }
}
