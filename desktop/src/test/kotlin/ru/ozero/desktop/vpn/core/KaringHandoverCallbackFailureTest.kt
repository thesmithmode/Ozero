package ru.ozero.desktop.vpn.core

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopVpnRouteOwner

class KaringHandoverCallbackFailureTest {
    @Test
    fun `callback failures before retry restore the disconnected owner and release handover`() = runBlocking {
        val route = DesktopVpnRouteOwner("tun0", "Karing")
        val conflict = DesktopEngineStartOutcome.Failed(true, "conflict", "ROUTE_CONFLICT", "tun0", "karing")
        for (stage in listOf("release", "starting", "validation")) {
            var connected = true
            var starts = 0
            var validations = 0
            val commands = mutableListOf<Boolean>()
            val failure = IllegalStateException(stage)
            val handover = KaringHandover(
                linuxPreflight = null,
                snapshot = { if (connected) setOf(route) else emptySet() },
                send = {
                    commands += it
                    connected = it
                    true
                },
                windows = { false },
                pause = {},
                restorePause = {},
            )
            val thrown = runCatching {
                handover.start(
                    true, true,
                    onHandoverReleased = { if (stage == "release") throw failure },
                    onStarting = { if (stage == "starting" && starts > 0) throw failure },
                    validateBeforeHandover = {
                        if (++validations == 2 && stage == "validation") throw failure
                        null
                    },
                ) {
                    starts++
                    conflict
                }
            }.exceptionOrNull()
            assertSame(failure, thrown)
            assertEquals(1, starts)
            assertEquals(listOf(false, true), commands)
            assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
            val restarted = handover.start(false, false) { DesktopEngineStartOutcome.Started }
            assertEquals(DesktopEngineStartOutcome.Started, restarted)
        }
    }
}
