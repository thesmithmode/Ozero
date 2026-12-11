package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Pointer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsNetworkServiceControlCallbacksTest {
    @Test
    fun `stop and shutdown request stop disconnect active pipe and report pending`() {
        listOf(1, 5).forEach { control ->
            val pipe = Pointer(0x1234)
            val events = mutableListOf<String>()
            val callbacks = WindowsServiceControlCallbacks(
                requestStop = { events += "stop" },
                activePipe = { pipe },
                disconnectPipe = { events += "disconnect:${Pointer.nativeValue(it)}" },
                reportStopPending = { events += "pending" },
            )

            assertEquals(0, callbacks.handle(control))
            assertEquals(listOf("stop", "disconnect:4660", "pending"), events)
        }
    }

    @Test
    fun `unrelated control leaves service state untouched`() {
        val callbacks = WindowsServiceControlCallbacks(
            requestStop = { error("unexpected stop request") },
            activePipe = { error("unexpected active-pipe query") },
            disconnectPipe = { error("unexpected pipe disconnect") },
            reportStopPending = { error("unexpected status update") },
        )

        assertEquals(0, callbacks.handle(2))
    }

    @Test
    fun `stop without active pipe still requests stop and reports pending`() {
        val events = mutableListOf<String>()
        val callbacks = WindowsServiceControlCallbacks(
            requestStop = { events += "stop" },
            activePipe = { null },
            disconnectPipe = { events += "disconnect" },
            reportStopPending = { events += "pending" },
        )

        assertEquals(0, callbacks.handle(1))
        assertEquals(listOf("stop", "pending"), events)
    }

    @Test
    fun `handler registration stores nonzero handle only after successful registration`() {
        val expected = Pointer(0x4321)
        var registered: Pointer? = null

        val result = WindowsServiceHandlerRegistration.register(
            registerHandler = { expected },
            onRegistered = { registered = it },
        )

        assertTrue(result)
        assertSame(expected, registered)
    }

    @Test
    fun `handler registration rejects absent and zero-valued handles`() {
        listOf(null, Pointer(0L)).forEach { handle ->
            var called = false
            val result = WindowsServiceHandlerRegistration.register(
                registerHandler = { handle },
                onRegistered = { called = true },
            )

            assertFalse(result)
            assertFalse(called)
        }
    }
}
