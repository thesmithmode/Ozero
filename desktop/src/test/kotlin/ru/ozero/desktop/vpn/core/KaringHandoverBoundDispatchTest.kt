package ru.ozero.desktop.vpn.core

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopVpnRouteOwner

class KaringHandoverBoundDispatchTest {
    private val original = DesktopVpnRouteOwner("tun0", "karing", 7)

    @Test
    fun `disconnect is bound to the observed owner and never reconnects`() = runBlocking {
        var routes = setOf(original)
        val commands = mutableListOf<Pair<Boolean, DesktopVpnRouteOwner?>>()
        val handover = KaringHandover(
            linuxPreflight = { original },
            snapshot = { routes },
            send = { error("Unexpected unbound command") },
            sendVerified = { connect, expected ->
                commands += connect to expected
                routes = emptySet()
                true
            },
            windows = { false },
            pause = {},
        )
        assertEquals(
            DesktopEngineStartOutcome.Started,
            handover.start(true, true, expectedRoute = original) { DesktopEngineStartOutcome.Started },
        )
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish())
        assertEquals(listOf(false to original), commands)
    }

    @Test
    fun `owner replaced during preparation is not sent a verified disconnect`() = runBlocking {
        var current = original
        val handover = KaringHandover(
            linuxPreflight = { current },
            snapshot = { setOf(current) },
            send = { error("Unexpected unbound command") },
            sendVerified = { _, _ -> error("A replaced owner must not receive a disconnect") },
            windows = { false },
        )
        val result = handover.start(
            true,
            true,
            expectedRoute = original,
            prepareBeforeHandover = {
                current = original.copy(interfaceIndex = 8)
                null
            },
        ) { error("Unexpected tunnel startup") }
        assertEquals("ROUTE_CONFLICT", (result as DesktopEngineStartOutcome.Failed).errorCode)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish())
    }
}
