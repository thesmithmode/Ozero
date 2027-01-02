package ru.ozero.desktop.engines.singbox

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.RouteLogBuffer
import ru.ozero.enginescore.RouteOutbound
import ru.ozero.enginescore.SingboxRoutes

class AnyTlsResponseTest {
    private val buffer = RouteLogBuffer()
    private val catalog = SingboxRoutes("""{"outbounds":[{"type":"anytls","tag":"proxy"}]}""")
    private val routes = DesktopSingboxRoutes(catalog, buffer)

    @Test
    fun `only the stream that delivered a response confirms a closed AnyTLS route`() {
        val received = routes.trackResponse(40123)
        routes.start()
        stream(1, 40123)
        stream(2, 40124)
        assertTrue(buffer.events.value.isEmpty())
        received(true)
        assertEquals(RouteOutbound.ANYTLS, buffer.events.value.single().outbound)
        routes.accept("DEBUG[0000] [1 5ms] connection: connection download finished")
        assertEquals(RouteOutbound.ANYTLS, buffer.events.value.single().outbound)
    }

    @Test
    fun `slow private pipe matches response once even if read completed first`() {
        val received = routes.trackResponse(40123)
        routes.start()
        received(true)
        stream(1, 40124)
        assertTrue(buffer.events.value.isEmpty())
        stream(2, 40123)
        stream(3, 40123)
        assertEquals(RouteOutbound.ANYTLS, buffer.events.value.single().outbound)
    }

    @Test
    fun `empty response failed stream and stale generation never publish`() {
        val empty = routes.trackResponse(40123)
        val failed = routes.trackResponse(40124)
        val stale = routes.trackResponse(40125)
        routes.start()
        stream(1, 40123)
        empty(false)
        stream(2, 40124)
        routes.accept("ERROR[0000] [2 5ms] connection: reset")
        failed(true)
        buffer.clear()
        stream(3, 40125)
        stale(true)
        assertTrue(buffer.events.value.isEmpty())
    }

    @Test
    fun `ambiguous source port cannot confirm a different stream`() {
        val received = routes.trackResponse(40123)
        routes.start()
        routes.accept("INFO[0000] [1 0ms] inbound/socks[local]: inbound connection from 127.0.0.1:40123")
        stream(2, 40123)
        received(true)
        assertTrue(buffer.events.value.isEmpty())
    }

    @Test
    fun `late registration cannot adopt a delayed stream from a reused port`() {
        routes.start()
        assertThrows(IllegalStateException::class.java) { routes.trackResponse(40123) }
        stream(1, 40123)
        assertTrue(buffer.events.value.isEmpty())
    }

    private fun stream(id: Int, port: Int) {
        routes.accept("INFO[0000] [$id 0ms] inbound/socks[local]: inbound connection from 127.0.0.1:$port")
        routes.accept("INFO[0000] [$id 1ms] inbound/socks[local]: inbound connection to example.test:443")
        routes.accept("INFO[0000] [$id 2ms] outbound/anytls[proxy]: outbound connection to example.test:443")
        routes.accept("TRACE[0000] [$id 3ms] connection: connection download closed: use of closed network connection")
    }
}
