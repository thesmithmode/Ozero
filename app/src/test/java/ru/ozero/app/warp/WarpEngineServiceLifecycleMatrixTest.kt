package ru.ozero.app.warp

import kotlin.test.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.enginewarp.WarpEngineServiceActions

class WarpEngineServiceLifecycleMatrixTest {
    @Test
    fun `start action enters foreground and keeps service non sticky`() {
        val fixture = Fixture(startResult = true)

        assertEquals(NOT_STICKY, fixture.lifecycle.onStartCommand(WarpEngineServiceActions.START_SESSION, 31))

        assertEquals(listOf("start"), fixture.events)
    }

    @Test
    fun `foreground rejection stops service without scheduling native cleanup`() {
        val fixture = Fixture(startResult = false)

        assertEquals(NOT_STICKY, fixture.lifecycle.onStartCommand(WarpEngineServiceActions.START_SESSION, 32))

        assertEquals(listOf("start", "stop:null"), fixture.events)
    }

    @Test
    fun `foreground exception is treated as rejection and still stops service`() {
        val fixture = Fixture(startFailure = IllegalStateException("notification denied"))

        fixture.lifecycle.onStartCommand(WarpEngineServiceActions.START_SESSION, 33)

        assertEquals(listOf("start", "stop:null"), fixture.events)
    }

    @Test
    fun `stop action schedules cleanup detaches foreground and stops this start`() {
        val fixture = Fixture()

        assertEquals(NOT_STICKY, fixture.lifecycle.onStartCommand(WarpEngineServiceActions.STOP_SESSION, 34))

        assertEquals(listOf("shutdown", "leave", "stop:34"), fixture.events)
    }

    @Test
    fun `null and unknown actions stop only the matching start`() {
        listOf(null, "ru.ozero.warp.UNKNOWN").forEachIndexed { index, action ->
            val fixture = Fixture()
            fixture.lifecycle.onStartCommand(action, 40 + index)
            assertEquals(listOf("stop:${40 + index}"), fixture.events)
        }
    }

    @Test
    fun `client disconnect requests cleanup detaches foreground and stops service`() {
        val fixture = Fixture()

        fixture.lifecycle.onClientDisconnected()

        assertEquals(listOf("shutdown", "leave", "stop:null"), fixture.events)
    }

    @Test
    fun `service destroy requests cleanup and detaches without issuing another stop`() {
        val fixture = Fixture()

        fixture.lifecycle.onServiceDestroyed()

        assertEquals(listOf("shutdown", "leave"), fixture.events)
    }

    private class Fixture(
        private val startResult: Boolean = true,
        private val startFailure: Throwable? = null,
    ) {
        val events = mutableListOf<String>()
        val lifecycle = WarpEngineServiceLifecycle(
            startSession = {
                events += "start"
                startFailure?.let { throw it }
                startResult
            },
            requestShutdown = { events += "shutdown" },
            leaveForeground = { events += "leave" },
            stopSelf = { events += "stop:$it" },
            notSticky = NOT_STICKY,
        )
    }

    private companion object {
        const val NOT_STICKY = 2
    }
}
