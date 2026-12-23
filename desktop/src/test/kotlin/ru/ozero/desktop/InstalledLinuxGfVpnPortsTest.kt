package ru.ozero.desktop

import java.io.IOException
import java.util.concurrent.CompletableFuture
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.ProxyEngineSession

class InstalledLinuxGfVpnPortsTest {
    private class Lab {
        val events = mutableListOf<String>()
        val configs = mutableListOf<String>()
        var peerUp = false
        var listening = false
        var hitCount = 0
        var exitSignal = true
        var keepListening = false
        var failStart = false
        var failRuntimeClose = false
        var failPeerStop = false

        val peer = object : InstalledLinuxGfVpnSmoke.PeerPort {
            override val id = "test-id"
            override val port = 1234
            override fun start() {
                events.add("peer-start")
                check(!peerUp)
                peerUp = true
            }
            override fun stop() {
                events.add("peer-stop")
                peerUp = false
                check(!failPeerStop) { "Peer stop failed" }
            }
        }
        val endpoint = object : InstalledLinuxGfVpnSmoke.EndpointPort {
            override val marker = "marker"
            override fun hitCount() = this@Lab.hitCount
        }
        val runtime = object : InstalledLinuxGfVpnSmoke.RuntimePort {
            override fun start(config: String): ProxyEngineSession {
                events.add("engine-start")
                configs.add(config)
                check(!failStart) { "Start failed" }
                listening = true
                return ProxyEngineSession(
                    host = "127.0.0.1",
                    port = 4321,
                    onExit = if (exitSignal) CompletableFuture.completedFuture(0) else null,
                ) {
                    events.add("engine-stop")
                    if (!keepListening) listening = false
                }
            }
            override fun close() {
                events.add("runtime-close")
                check(!failRuntimeClose) { "Close failed" }
            }
        }
        val ports = InstalledLinuxGfVpnSmoke.RealPorts(
            peer = peer,
            endpoint = endpoint,
            runtime = runtime,
            markerPort = 9876,
            isListening = { port ->
                assertEquals(4321, port)
                listening
            },
            request = { session, port ->
                assertEquals(4321, session.port)
                assertEquals(9876, port)
                check(listening)
                if (!peerUp) throw IOException("Peer down")
                hitCount++
                endpoint.marker
            },
        )
    }

    @Test
    fun realPortsRunTwoCyclesAndRecoverPeer() {
        val lab = Lab()
        InstalledLinuxGfVpnScenario(lab.ports) {}.runScenarios()
        assertEquals(3, lab.hitCount)
        assertFalse(lab.peerUp)
        assertFalse(lab.listening)
        assertEquals(2, lab.configs.size)
        for (config in lab.configs) {
            val json = JSONObject(config)
            assertEquals("auto", json.getString("selection"))
            assertEquals(
                "vless://test-id@127.0.0.1:1234?type=tcp&security=none",
                json.getJSONArray("links").getString(0),
            )
            assertEquals(1, json.getJSONArray("links").length())
        }
        assertEquals(
            listOf(
                "peer-start", "engine-start", "peer-stop", "peer-start", "engine-stop",
                "engine-start", "engine-stop", "runtime-close", "peer-stop",
            ),
            lab.events,
        )
    }

    @Test
    fun failedStopKeepsOwnershipUntilExitAndListenerAreConfirmed() {
        val noExit = Lab().apply { exitSignal = false }
        noExit.ports.startEngine()
        assertThrows(IllegalStateException::class.java) { noExit.ports.stopEngine() }
        assertThrows(IllegalStateException::class.java) { noExit.ports.startEngine() }

        val listener = Lab().apply { keepListening = true }
        listener.ports.startEngine()
        assertThrows(IllegalStateException::class.java) { listener.ports.stopEngine() }
        assertTrue(listener.listening)
        assertThrows(IllegalStateException::class.java) { listener.ports.startEngine() }
        listener.listening = false
        listener.ports.stopEngine()
        listener.ports.startEngine()
        listener.keepListening = false
        listener.ports.stopEngine()
    }

    @Test
    fun startupAndRuntimeCloseFailuresStillStopPeer() {
        val lab = Lab().apply { failStart = true }
        assertThrows(IllegalStateException::class.java) { InstalledLinuxGfVpnScenario(lab.ports) {}.runScenarios() }
        assertEquals(listOf("peer-start", "engine-start", "runtime-close", "peer-stop"), lab.events)
        assertFalse(lab.peerUp)

        val close = Lab().apply { failRuntimeClose = true }
        close.ports.startPeer()
        assertThrows(IllegalStateException::class.java) { close.ports.close() }
        assertFalse(close.peerUp)
        assertEquals(listOf("peer-start", "runtime-close", "peer-stop"), close.events)
    }

    @Test
    fun portsRejectRequestsAndStopsWithoutAnOwnedSession() {
        val lab = Lab()
        assertThrows(IllegalStateException::class.java) { lab.ports.request() }
        assertThrows(IllegalStateException::class.java) { lab.ports.stopEngine() }
        lab.ports.startEngine()
        assertThrows(IllegalStateException::class.java) { lab.ports.startEngine() }
        lab.ports.stopEngine()
        assertThrows(IllegalStateException::class.java) { lab.ports.request() }
    }

    @Test
    fun runtimeCloseFailureRemainsPrimaryWhenPeerStopAlsoFails() {
        val lab = Lab().apply {
            failRuntimeClose = true
            failPeerStop = true
        }
        val failure = assertThrows(IllegalStateException::class.java) { lab.ports.close() }
        assertEquals("Close failed", failure.message)
        assertEquals("Peer stop failed", failure.suppressed.single().message)
        assertEquals(listOf("runtime-close", "peer-stop"), lab.events)
    }
}
