package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.components.PowerDiscState
import ru.ozero.app.ui.components.hasAnimatedHalo
import ru.ozero.desktop.vpn.core.DesktopVpnController

class DesktopPowerDiscAnimationTest {
    @Test
    fun `only connecting animates the halo`() {
        assertTrue(DesktopPowerDiscState.Connecting.toSharedPowerDiscState().hasAnimatedHalo)
        listOf(DesktopPowerDiscState.Off, DesktopPowerDiscState.Connected)
            .forEach { assertFalse(it.toSharedPowerDiscState().hasAnimatedHalo, it.name) }
    }

    @Test
    fun `completed disconnect returns to static off state`() {
        val state = DesktopVpnController.State.STOPPED.toDesktopPowerDiscState()
        assertFalse(state.toSharedPowerDiscState().hasAnimatedHalo)
        assertEquals(DesktopPowerDiscState.Off, state)
        assertEquals(PowerDiscState.Off, state.toSharedPowerDiscState())
    }

    @Test
    fun `switching uses the shared pulse policy`() {
        assertTrue(PowerDiscState.Switching.hasAnimatedHalo)
    }
}
