package ru.ozero.singboxprocess

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.RouteLogs
import ru.ozero.enginescore.RouteNetwork
import ru.ozero.enginescore.RoutePath
import ru.ozero.enginescore.SingboxRoutes
import ru.ozero.enginescore.formatRouteLogEvent
import ru.ozero.singboxprocess.fake.CommandClientHandler
import ru.ozero.singboxprocess.fake.CommandClientOptions
import ru.ozero.singboxprocess.fake.ConnectionEventIterator
import ru.ozero.singboxprocess.fake.FakeConnection
import ru.ozero.singboxprocess.fake.FakeEvent
import ru.ozero.singboxprocess.fake.FakeEvents
import ru.ozero.singboxprocess.fake.Libbox

class RouteObservationTest {
    @Test
    fun `traffic tracking adds no controller listener and preserves config`() {
        val config = enableRouteObservation("""{"outbounds":[{"type":"direct","tag":"direct"}]}""")
        val root = JSONObject(config)
        assertEquals("direct", root.getJSONArray("outbounds").getJSONObject(0).getString("type"))
        assertFalse(root.getJSONObject("experimental").getJSONObject("clash_api").has("external_controller"))
    }

    @Test
    fun `invalid experimental section stays invalid for native validation`() {
        val config = """{"outbounds":[],"experimental":"invalid"}"""
        assertEquals(config, enableRouteObservation(config))
    }

    @Test
    fun `unsupported observation falls back only to a validated original config`() {
        val original = """{"outbounds":[]}"""
        val checked = mutableListOf<String>()
        val result = validatedObservationConfig(original, true) { candidate ->
            checked += candidate
            require(candidate == original) { "unsupported" }
        }
        assertEquals(original, result)
        assertEquals(original, checked.last())
        assertEquals(2, checked.size)
        assertThrows(IllegalArgumentException::class.java) {
            validatedObservationConfig(original, true) { throw IllegalArgumentException("invalid") }
        }
    }

    @Test
    fun `only known network and outbound types produce events`() {
        assertEquals(RouteNetwork.TCP to RoutePath.DIRECT, classifyRoute("tcp", "direct"))
        assertEquals(RouteNetwork.UDP to RoutePath.PROXY, classifyRoute("udp", "hysteria2"))
        // Tracker chain contains groups, not outbound detours.
        assertEquals(RouteNetwork.TCP to RoutePath.PROXY, classifyRoute("tcp", "vless"))
        assertNull(classifyRoute("raw", "direct"))
        assertNull(classifyRoute("tcp", "unknown"))
    }

    private fun startObservation(): RouteObservation {
        RouteLogs.buffer.reset()
        Libbox.connected = CountDownLatch(1)
        val catalog = SingboxRoutes(
            """{"outbounds":[
                {"tag":"direct","type":"direct"},
                {"tag":"hysteria2","type":"hysteria2"},
                {"tag":"private","type":"vless","detour":"internal"},
                {"tag":"internal","type":"socks"}
            ]}""",
        )
        val observation = RouteObservation(catalog) { name ->
            when (name) {
                "io.nekohasekai.libbox.CommandClientHandler" -> CommandClientHandler::class.java
                "io.nekohasekai.libbox.CommandClientOptions" -> CommandClientOptions::class.java
                "io.nekohasekai.libbox.ConnectionEventIterator" -> ConnectionEventIterator::class.java
                "io.nekohasekai.libbox.Libbox" -> Libbox::class.java
                else -> error("unexpected class")
            }
        }
        observation.start()
        assertTrue(Libbox.connected.await(5, TimeUnit.SECONDS))
        return observation
    }

    @Test
    fun `pending attempts count once on a reply and never after failure or reset`() {
        val observation = startObservation()
        val handler = Libbox.client.handler
        val attempt = FakeConnection("tcp", "vless", "private", downlinkTotal = 0)
        try {
            handler.writeConnectionEvents(
                FakeEvents(
                    listOf(
                        FakeEvent(0, attempt, "ok"),
                        FakeEvent(0, attempt, "failed"),
                        FakeEvent(0, attempt, "mismatch"),
                        FakeEvent(2, FakeConnection("tcp", "direct"), "mismatch"),
                        FakeEvent(0, attempt, "stale"),
                        FakeEvent(0, attempt, "short"),
                        FakeEvent(0, FakeConnection("udp", "direct", downlinkTotal = 0, closedAt = 2), "old"),
                        FakeEvent(1, null, "old", downlinkDelta = 1),
                        FakeEvent(1, null, "ok", downlinkDelta = 0),
                        FakeEvent(2, attempt, "failed"),
                        FakeEvent(1, null, "failed", downlinkDelta = 42),
                        FakeEvent(1, null, "missing", downlinkDelta = 42),
                    ),
                ),
            )
            assertTrue(RouteLogs.buffer.events.value.isEmpty())
            handler.writeConnectionEvents(
                FakeEvents(
                    listOf(
                        FakeEvent(1, null, "ok", downlinkDelta = 1),
                        FakeEvent(1, null, "ok", downlinkDelta = 2),
                        FakeEvent(2, FakeConnection("tcp", "vless", "private"), "ok"),
                        FakeEvent(2, FakeConnection("tcp", "vless", "private"), "short"),
                    ),
                ),
            )
            handler.writeConnectionEvents(FakeEvents(listOf(FakeEvent(1, null, "stale", 42)), reset = true))
            assertEquals(
                listOf("#1 TCP CHAIN VLESS → SOCKS", "#2 TCP CHAIN VLESS → SOCKS"),
                RouteLogs.buffer.events.value.map(::formatRouteLogEvent),
            )
        } finally {
            observation.close()
        }
    }

    @Test
    fun `client records only known new connections and clears on close`() {
        val observation = startObservation()
        val client = Libbox.client
        try {
            assertEquals(4, Libbox.lastCommand)
            client.handler.writeConnectionEvents(
                FakeEvents(
                    listOf(
                        FakeEvent(0, FakeConnection("tcp", "direct")),
                        FakeEvent(0, FakeConnection("udp", "hysteria2")),
                        FakeEvent(1, FakeConnection("tcp", "direct")),
                        FakeEvent(0, null),
                        FakeEvent(0, FakeConnection("unknown", "direct")),
                        FakeEvent(0, FakeConnection("tcp", "unknown")),
                        FakeEvent(0, FakeConnection(null, "direct")),
                        FakeEvent(0, FakeConnection("tcp", null)),
                        null,
                    ),
                ),
            )
            val events = RouteLogs.buffer.events.value
            assertEquals(2, events.size)
            assertEquals(RouteNetwork.TCP, events[0].network)
            assertEquals(RoutePath.DIRECT, events[0].path)
            assertEquals(RouteNetwork.UDP, events[1].network)
            assertEquals(RoutePath.PROXY, events[1].path)
        } finally {
            observation.close()
        }
        assertTrue(client.disconnected)
        assertTrue(RouteLogs.buffer.events.value.isEmpty())
        client.handler.writeConnectionEvents(FakeEvents(listOf(FakeEvent(0, FakeConnection("tcp", "direct")))))
        assertTrue(RouteLogs.buffer.events.value.isEmpty())
    }

    @Test
    fun `observation is optional and existing settings are preserved`() {
        val noOutbounds = """{"log":{}}"""
        assertEquals(noOutbounds, enableRouteObservation(noOutbounds))
        val config = """{"outbounds":[],"experimental":{"clash_api":{"mode":"rule"}}}"""
        val updated = JSONObject(enableRouteObservation(config))
        assertEquals("rule", updated.getJSONObject("experimental").getJSONObject("clash_api").getString("mode"))
        assertEquals(config, validatedObservationConfig(config, false) { assertEquals(config, it) })
        assertThrows(IllegalArgumentException::class.java) {
            validatedObservationConfig(config, false) { throw IllegalArgumentException("invalid") }
        }
        val malformed = "not-json"
        assertEquals(malformed, validatedObservationConfig(malformed, true) { assertEquals(malformed, it) })
    }

    @Test
    fun `each supported outbound type is classified case insensitively`() {
        val supported = listOf(
            "vless", "vmess", "trojan", "shadowsocks", "hysteria2", "tuic", "anytls", "socks", "http", "wireguard",
        )
        supported.forEach { outbound ->
            assertEquals(RouteNetwork.TCP to RoutePath.PROXY, classifyRoute("TCP", outbound.uppercase()))
        }
        assertEquals(RouteNetwork.UDP to RoutePath.DIRECT, classifyRoute("UDP", "DIRECT"))
    }
}
