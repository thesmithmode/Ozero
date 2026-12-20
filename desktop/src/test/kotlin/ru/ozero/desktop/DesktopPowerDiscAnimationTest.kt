package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopVpnController

class DesktopPowerDiscAnimationTest {
    @Test
    fun `only connecting animates the halo`() {
        assertTrue(DesktopPowerDiscState.Connecting.hasAnimatedHalo)
        listOf(DesktopPowerDiscState.Off, DesktopPowerDiscState.Connected, DesktopPowerDiscState.Neutral)
            .forEach { assertFalse(it.hasAnimatedHalo, it.name) }
    }

    @Test
    fun `completed disconnect returns to static off state`() {
        val state = DesktopVpnController.State.STOPPED.toDesktopPowerDiscState()
        assertFalse(state.hasAnimatedHalo)
        assertTrue(state == DesktopPowerDiscState.Off)
    }
}
