package ru.ozero.desktop.engines.singbox

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.opentest4j.MultipleFailuresError
import ru.ozero.enginescore.RouteLogBuffer
import ru.ozero.enginescore.RouteOutbound
import ru.ozero.enginescore.SingboxRoutes

class SingboxRouteTraceTest {
    @Test
    fun `route timeout does not hide a second failure after stopping the peer`() {
        val timeout = AssertionError("route timeout")
        val disconnected = AssertionError("missing error event")
        val failures = assertThrows(MultipleFailuresError::class.java) {
            checkRouteAndPeer({ throw timeout }, { throw disconnected })
        }
        assertEquals(listOf(timeout, disconnected), failures.failures)
    }

    @Test
    fun `peer close is diagnostic only and unrelated streams cannot confirm the route`() {
        val trace = SingboxRouteTrace()
        val buffer = RouteLogBuffer()
        val catalog = SingboxRoutes("""{"outbounds":[{"type":"anytls","tag":"proxy"}]}""")
        DesktopSingboxRoutes(catalog, buffer, trace = trace).use { routes ->
            routes.start()
            routes.accept("INFO[0000] [1 0ms] inbound/socks[local]: inbound connection to private.example:443")
            routes.accept("INFO[0000] [1 1ms] outbound/anytls[proxy]: outbound connection to private.example:443")
            routes.accept("TRACE[0000] [2 2ms] connection: connection download closed: private")
            assertEquals("OUTBOUND", trace.stage.name)
            routes.accept("TRACE[0000] [1 3ms] connection: connection download closed: private")
            assertEquals("CLOSED", trace.stage.name)
            assertTrue(buffer.events.value.isEmpty())
            routes.accept("INFO[0000] [3 0ms] inbound/socks[local]: inbound connection to private.example:443")
            routes.accept("INFO[0000] [3 1ms] outbound/anytls[proxy]: outbound connection to private.example:443")
            routes.accept("DEBUG[0000] [3 2ms] connection: connection download finished")
            assertEquals("FINISHED", trace.stage.name)
            assertEquals(RouteOutbound.ANYTLS, buffer.events.value.single().outbound)
        }
    }
}
