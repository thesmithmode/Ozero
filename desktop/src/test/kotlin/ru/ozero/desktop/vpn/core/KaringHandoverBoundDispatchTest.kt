package ru.ozero.desktop.vpn.core

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.DesktopVpnRouteOwner

class KaringHandoverBoundDispatchTest {
    private val original = DesktopVpnRouteOwner("tun0", "karing", 7)

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `disconnect is bound to observed owner and restoration needs its receipt`(receiptMatches: Boolean) = runBlocking {
        val recreated = original.copy(interfaceIndex = 8)
        var routes = setOf(original)
        var reconnecting = false
        val commands = mutableListOf<Pair<Boolean, DesktopVpnRouteOwner?>>()
        val handover = KaringHandover(
            linuxPreflight = { if (reconnecting) recreated else original },
            snapshot = { routes },
            send = { connect ->
                commands += connect to null
                reconnecting = true
                routes = setOf(recreated)
                true
            },
            sendVerified = { connect, expected ->
                commands += connect to expected
                routes = emptySet()
                true
            },
            verifyRestored = { it == recreated && receiptMatches },
            windows = { false },
            pause = {},
            restorePause = {},
        )
        assertEquals(
            DesktopEngineStartOutcome.Started,
            handover.start(true, true, expectedRoute = original) { DesktopEngineStartOutcome.Started },
        )
        val expected = if (receiptMatches) KaringRestoreResult.RESTORED else KaringRestoreResult.FAILED
        assertEquals(expected, handover.finish(false, true))
        assertEquals(listOf(false to original, true to null), commands)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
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
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
    }
}
