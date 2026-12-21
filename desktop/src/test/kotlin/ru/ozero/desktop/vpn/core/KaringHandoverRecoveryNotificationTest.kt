package ru.ozero.desktop.vpn.core

import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopVpnRouteOwner

class KaringHandoverRecoveryNotificationTest {
    private val route = DesktopVpnRouteOwner("tun0", "karing")
    private val other = DesktopVpnRouteOwner("tun1", "other")

    private enum class Recovery { RESTORED, SEND_REJECTED, ROUTES_UNAVAILABLE, OTHER_OWNER, VERIFY_FAILED }

    @Test
    fun `failed startup notifies once when reconnect cannot be confirmed`() = runBlocking {
        for (recovery in Recovery.entries) {
            val commands = mutableListOf<Boolean>()
            var notifications = 0
            var starts = 0
            val handover = KaringHandover(
                linuxPreflight = {
                    if (commands.lastOrNull() == true && recovery == Recovery.VERIFY_FAILED) {
                        throw IOException("owner unavailable")
                    }
                    route
                },
                snapshot = {
                    when (commands.lastOrNull()) {
                        null -> if (starts == 0) emptySet() else setOf(route)
                        false -> emptySet()
                        true -> when (recovery) {
                            Recovery.ROUTES_UNAVAILABLE -> null
                            Recovery.OTHER_OWNER -> setOf(other)
                            else -> setOf(route)
                        }
                    }
                },
                send = {
                    commands += it
                    !it || recovery != Recovery.SEND_REJECTED
                },
                windows = { false },
                pause = {},
                restorePause = {},
            )
            val failure = DesktopEngineStartOutcome.Failed(true, "retry failed")
            val result = handover.start(true, true, onRestoreFailed = { notifications++ }) {
                if (starts++ == 0) {
                    DesktopEngineStartOutcome.Failed(true, "conflict", "ROUTE_CONFLICT", "tun0", "karing")
                } else {
                    failure
                }
            }
            assertEquals(failure, result)
            assertEquals(2, starts)
            assertEquals(listOf(false, true), commands)
            assertEquals(if (recovery == Recovery.RESTORED) 0 else 1, notifications)
            assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
        }
    }
}
