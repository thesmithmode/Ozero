package ru.ozero.desktop.engines

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import ru.ozero.enginescore.RouteLogEvent
import ru.ozero.enginescore.RouteLogs
import ru.ozero.enginescore.RouteNetwork
import ru.ozero.enginescore.RouteOutbound
import ru.ozero.enginescore.RoutePath

internal fun withFreshRouteLog(exchange: () -> Unit) {
    RouteLogs.buffer.reset()
    try {
        exchange()
    } finally {
        RouteLogs.buffer.reset()
    }
}

internal fun awaitSingleProxyRoute(network: RouteNetwork, outbound: RouteOutbound): RouteLogEvent {
    // The native process writes to a private pipe independently of the test socket.
    val event = runBlocking {
        withTimeout(5_000) { RouteLogs.buffer.events.first { it.isNotEmpty() }.single() }
    }
    assertEquals(network, event.network)
    assertEquals(RoutePath.PROXY, event.path)
    assertEquals(outbound, event.outbound)
    assertTrue(event.via.isEmpty())
    return event
}
