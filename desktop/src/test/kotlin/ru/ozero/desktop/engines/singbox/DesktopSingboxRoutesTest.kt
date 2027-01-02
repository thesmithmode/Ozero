package ru.ozero.desktop.engines.singbox

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.DesktopSingboxRoutes.Observation
import ru.ozero.enginescore.RouteLogBuffer
import ru.ozero.enginescore.RouteNetwork
import ru.ozero.enginescore.RouteOutbound
import ru.ozero.enginescore.SingboxRoutes
import ru.ozero.enginescore.formatRouteLogEvent

class DesktopSingboxRoutesTest {
    private val config = """{"log":{"output":"private.log"},"outbounds":[
        {"tag":"private","type":"vless","detour":"internal"},
        {"tag":"internal","type":"socks"},
        {"tag":"direct","type":"direct"},
        {"tag":"server","type":"hysteria2"}
    ]}"""
    private val buffer = RouteLogBuffer()
    private val observer = DesktopSingboxRoutes(SingboxRoutes(config), buffer)
    private val inbound = "inbound/socks[local]: inbound connection to secret.example:443"
    private val outbound = "outbound/vless[private]: outbound connection to secret.example:443"
    private val upstream = "outbound/socks[internal]: outbound connection to 192.0.2.1:443"
    private val direct = "outbound/direct[direct]: outbound connection to secret.example:443"
    private val finished = "connection: connection download finished"

    @Test
    fun `observations distinguish correlated completion from closure and error without publishing either`() {
        val stages = mutableListOf<Observation>()
        val failures = mutableListOf<Pair<RouteNetwork, RouteOutbound>>()
        DesktopSingboxRoutes(SingboxRoutes(config), buffer) { network, hop ->
            failures.add(network to hop)
        }.use { routes ->
            routes.start()
            fun accept(line: String) = routes.acceptWithObservation(line, stages::add)
            fun begin(id: Int) {
                accept("INFO[0000] [$id 0ms] $inbound")
                accept("INFO[0000] [$id 1ms] $direct")
            }
            begin(1)
            accept("TRACE[0000] [1 2ms] connection: connection download closed")
            assertEquals(listOf(Observation.SOCKS_INBOUND, Observation.CONFIGURED_HOP_COMPLETE), stages)
            assertTrue(buffer.events.value.isEmpty())
            accept("DEBUG[0000] [1 3ms] connection: connection download closed")
            accept("DEBUG[0000] [1 4ms] $finished")
            begin(2)
            accept("ERROR[0000] [2 2ms] connection: connection refused")
            assertEquals(listOf(RouteNetwork.TCP to RouteOutbound.DIRECT), failures)
            assertTrue(buffer.events.value.isEmpty())
            begin(3)
            accept("DEBUG[0000] [3 2ms] $finished")
            assertEquals(
                listOf(
                    Observation.SOCKS_INBOUND, Observation.CONFIGURED_HOP_COMPLETE,
                    Observation.DOWNLOAD_FINISHED_SEEN,
                    Observation.SOCKS_INBOUND, Observation.CONFIGURED_HOP_COMPLETE, Observation.ROUTE_ERROR_CORRELATED,
                    Observation.SOCKS_INBOUND, Observation.CONFIGURED_HOP_COMPLETE,
                    Observation.DOWNLOAD_FINISHED_SEEN, Observation.DOWNLOAD_CORRELATED,
                ),
                stages,
            )
            assertEquals(listOf("#1 TCP DIRECT DIRECT"), buffer.events.value.map(::formatRouteLogEvent))
        }
    }

    @Test
    fun `only correlated failure ends an observed attempt without publishing a route`() {
        val failures = mutableListOf<Pair<RouteNetwork, RouteOutbound>>()
        DesktopSingboxRoutes(SingboxRoutes(config), buffer) { network, hop ->
            failures.add(network to hop)
        }.use { routes ->
            routes.start()
            routes.accept("INFO[0000] [1 0ms] $inbound")
            routes.accept("INFO[0000] [1 1ms] $direct")
            routes.accept("INFO[0000] [2 0ms] $inbound")
            routes.accept("ERROR[0000] [2 1ms] connection: connection refused")
            routes.accept("ERROR[0000] [3 1ms] connection: connection refused")
            assertTrue(failures.isEmpty())
            routes.accept("ERROR[0000] [1 2ms] connection: connection refused")
            routes.accept("ERROR[0000] [1 3ms] connection: connection refused")
            routes.accept("DEBUG[0000] [1 4ms] $finished")
            assertEquals(listOf(RouteNetwork.TCP to RouteOutbound.DIRECT), failures)
            assertTrue(buffer.events.value.isEmpty())
        }
    }

    @Test
    fun `clear and reset reject pending attempts while new attempts complete`() {
        fun begin(id: Int) {
            observer.accept("INFO[0000] [$id 0ms] $inbound")
            observer.accept("INFO[0000] [$id 1ms] $direct")
        }
        fun finish(id: Int) = observer.accept("DEBUG[0000] [$id 2ms] $finished")
        observer.start()
        begin(1)
        buffer.clear()
        finish(1)
        assertTrue(buffer.events.value.isEmpty())
        begin(2)
        finish(2)
        assertEquals(listOf("#1 TCP DIRECT DIRECT"), buffer.events.value.map(::formatRouteLogEvent))
        begin(3)
        buffer.reset()
        finish(3)
        assertTrue(buffer.events.value.isEmpty())
        begin(4)
        finish(4)
        assertEquals(listOf("#1 TCP DIRECT DIRECT"), buffer.events.value.map(::formatRouteLogEvent))
        begin(5)
        observer.close()
        finish(5)
        assertEquals(1, buffer.events.value.size)
    }

    @Test
    fun `only completed connections with observed hops produce one typed event each`() {
        observer.start()
        observer.accept("INFO[0000] [123 0ms] $inbound")
        observer.accept("INFO[0000] [123 1ms] $outbound")
        observer.accept("INFO[0000] [123 1ms] $upstream")
        observer.accept("INFO[0000] [123 2ms] $outbound")
        observer.accept("INFO[0000] [456 0ms] $inbound")
        observer.accept("INFO[0000] [456 1ms] $direct")
        observer.accept("DEBUG[0001] [123 1.0s] connection: connection upload finished")
        assertTrue(buffer.events.value.isEmpty())
        observer.accept("DEBUG[0001] [456 1.2s] $finished")
        observer.accept("DEBUG[0001] [456 1.3s] $finished")
        observer.accept("DEBUG[0061] [123 1m1s] $finished")
        observer.accept("INFO[0062] [789 0ms] inbound/socks[local]: inbound packet connection")
        observer.accept("INFO[0062] [789 0ms] outbound/hysteria2[server]: outbound packet connection to 192.0.2.1:443")
        observer.accept("DEBUG[0062] [789 10ms] connection: packet download finished")
        assertEquals(
            listOf("#1 TCP DIRECT DIRECT", "#2 TCP CHAIN VLESS → SOCKS", "#3 UDP PROXY HYSTERIA2"),
            buffer.events.value.map(::formatRouteLogEvent),
        )
    }

    @Test
    fun `no attribution on startup failure missing evidence mismatched hops or late completion`() {
        fun attempt(id: Int) {
            observer.accept("INFO[0000] [$id 0ms] $inbound")
            observer.accept("INFO[0000] [$id 0ms] $direct")
        }
        attempt(1)
        observer.start()
        attempt(2)
        observer.accept("ERROR[0000] [2 1ms] connection: connection refused")
        attempt(3)
        observer.accept("INFO[0000] [3 1ms] $outbound")
        observer.accept("INFO[0000] [4 0ms] $inbound")
        observer.accept("INFO[0000] [4 0ms] $outbound")
        observer.accept("INFO[0000] [5 0ms] $direct")
        observer.accept("INFO[0000] [6 0ms] $inbound")
        for (id in 1..7) observer.accept("DEBUG[0000] [$id 10ms] $finished")
        attempt(8)
        observer.close()
        observer.accept("DEBUG[0000] [8 10ms] $finished")
        attempt(9)
        observer.accept("DEBUG[0000] [9 10ms] $finished")
        assertTrue(buffer.events.value.isEmpty())
    }

    @Test
    fun `traffic metadata never creates persistent diagnostics or a reality failure`() {
        val runtime = JSONObject(singboxConfigWithPrivateLogging(config, observeRoutes = true))
        assertEquals(setOf("level"), runtime.getJSONObject("log").keySet())
        assertEquals("debug", runtime.getJSONObject("log").getString("level"))
        val lines = listOf(
            "\u001b[36mINFO\u001b[0m[0000] [\u001b[38;5;64m1\u001b[0m 0ms] $inbound",
            "INFO[0000] [1 0ms] $direct",
            "DEBUG[0000] [1 1ms] $finished",
            "DEBUG[0000] [1 1ms] outbound/vless[private]: reality verification failed",
            "INFO[0000] [2 0ms] inbound/socks[private]: inbound connection to error-certificate.example:443",
            "DEBUG[0000] [2 1ms] connection: connection download closed: i/o timeout",
        )
        val logged = mutableListOf<String>()
        val rejected = mutableListOf<Boolean>()
        observer.start()
        val reader = drainSingboxOutput(
            input = lines.joinToString("\n").byteInputStream(),
            onLine = { line ->
                observer.accept(line)
                rejected += isSingboxRealityRejection(line)
            },
            record = { logged += it },
        )
        reader.join(2_000)
        assertFalse(reader.isAlive)
        assertTrue(logged.isEmpty())
        assertFalse(rejected.any { it })
        assertEquals("#1 TCP DIRECT DIRECT", formatRouteLogEvent(buffer.events.value.single()))
    }
}
