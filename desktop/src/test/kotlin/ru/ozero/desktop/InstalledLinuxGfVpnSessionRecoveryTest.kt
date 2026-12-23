package ru.ozero.desktop

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.ProxyEngineSession

class InstalledLinuxGfVpnSessionRecoveryTest {
    private class Lab {
        val events = mutableListOf<String>()
        val exit = CompletableFuture<Int>()
        var failClose = false
        var listening = true
        var failStart = false

        val ports = InstalledLinuxGfVpnSmoke.RealPorts(
            peer = object : InstalledLinuxGfVpnSmoke.PeerPort {
                override val id = "fixture"
                override val port = 1234
                override fun start() {
                    events += "peer-start"
                }
                override fun stop() {
                    events += "peer-stop"
                }
            },
            endpoint = object : InstalledLinuxGfVpnSmoke.EndpointPort {
                override val marker = "marker"
                override fun hitCount() = 0
            },
            runtime = object : InstalledLinuxGfVpnSmoke.RuntimePort {
                override fun start(config: String): ProxyEngineSession {
                    events += "start"
                    check(!failStart) { "Start failed" }
                    return ProxyEngineSession("127.0.0.1", 4321, onExit = exit) {
                        events += "close"
                        check(!failClose) { "Close failed" }
                    }
                }
                override fun close() {
                    events += "runtime-close"
                }
            },
            markerPort = 9876,
            isListening = {
                events += "listener"
                listening
            },
            request = { _, _ ->
                events += "request"
                "marker"
            },
        )
    }

    @Test
    fun `failed start leaves no owned session and allows retry`() {
        val lab = Lab().apply { failStart = true }
        assertThrows(IllegalStateException::class.java) { lab.ports.startEngine() }
        assertThrows(IllegalStateException::class.java) { lab.ports.request() }
        lab.failStart = false
        lab.ports.startEngine()
        assertEquals("marker", lab.ports.request())
        lab.exit.complete(0)
        lab.listening = false
        lab.ports.stopEngine()
        assertThrows(IllegalStateException::class.java) { lab.ports.request() }
        assertEquals(listOf("start", "start", "request", "close", "listener"), lab.events)
    }

    @Test
    fun `failed close retains ownership until a successful retry`() {
        val lab = Lab().apply {
            failClose = true
            listening = false
            exit.complete(0)
        }
        lab.ports.startEngine()
        assertThrows(IllegalStateException::class.java) { lab.ports.stopEngine() }
        assertThrows(IllegalStateException::class.java) { lab.ports.startEngine() }
        assertEquals(listOf("start", "close"), lab.events)
        lab.failClose = false
        lab.ports.stopEngine()
        assertEquals(listOf("start", "close", "close", "listener"), lab.events)
    }

    @Test
    fun `exceptional exit cannot be mistaken for confirmed shutdown`() {
        val lab = Lab()
        val cause = IllegalStateException("Exit failed")
        lab.exit.completeExceptionally(cause)
        lab.ports.startEngine()
        val failure = assertThrows(ExecutionException::class.java) { lab.ports.stopEngine() }
        assertSame(cause, failure.cause)
        assertThrows(IllegalStateException::class.java) { lab.ports.startEngine() }
        assertFalse("listener" in lab.events)
        lab.ports.close()
        assertEquals(listOf("runtime-close", "peer-stop"), lab.events.takeLast(2))
    }
}
