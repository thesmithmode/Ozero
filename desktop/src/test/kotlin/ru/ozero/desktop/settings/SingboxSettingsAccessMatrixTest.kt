package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController

class SingboxSettingsAccessMatrixTest {
    private val stopped = SingboxDesktopConnection.Snapshot(
        state = DesktopVpnController.State.STOPPED,
        operationPending = false,
        disconnecting = false,
        errorMessage = null,
    )

    @Test
    fun `every active or pending session locks profile changes and cached selection`() {
        for (state in DesktopVpnController.State.values()) {
            assertSessionAccess(state)
        }
    }

    private fun assertSessionAccess(state: DesktopVpnController.State) {
        for (pending in listOf(false, true)) {
            for (disconnecting in listOf(false, true)) {
                for (other in listOf(false, true)) {
                    val access = SingboxSettingsAccess.from(
                        stopped.copy(state = state, operationPending = pending, disconnecting = disconnecting),
                        SingboxSubscriptionState(anotherSessionActive = other),
                    )
                    val idle = state == DesktopVpnController.State.STOPPED && !pending && !disconnecting && !other
                    assertEquals(idle, access.canImport)
                    assertEquals(idle, access.canEditSubscriptions)
                    assertEquals(idle, access.canSelectCached("a"))
                }
            }
        }
    }

    @Test
    fun `refresh locks edits but permits cached selection from other sources`() {
        for (available in listOf(false, true)) {
            for (refresh in listOf(null, "a", ALL_SUBSCRIPTIONS_REFRESH_ID, AUTO_SUBSCRIPTIONS_REFRESH_ID)) {
                val access = SingboxSettingsAccess.from(
                    stopped,
                    SingboxSubscriptionState(
                        subscriptionStoreAvailable = available,
                        refreshingSubscriptionId = refresh,
                    ),
                )
                assertEquals(refresh == null, access.canImport)
                assertEquals(available && refresh == null, access.canEditSubscriptions)
                assertEquals(available && refresh != "a", access.canSelectCached("a"))
                assertEquals(available, access.canSelectCached("b"))
            }
        }
    }

    @Test
    fun `chain controls prevent cycles and permit removal even at capacity`() {
        for (enabled in listOf(false, true)) {
            for (full in listOf(false, true)) {
                for (order in listOf(-1, 0, 2)) {
                    assertFalse(canToggleChainProfile("node", null, order, full, enabled))
                    assertFalse(canToggleChainProfile("node", "node", order, full, enabled))
                    assertEquals(
                        enabled && (order >= 0 || !full),
                        canToggleChainProfile("node", "primary", order, full, enabled),
                    )
                }
            }
        }
        assertTrue(canToggleChainProfile("node", "primary", 0, true, true))
    }
}
