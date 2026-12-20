package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.SettingsDestination
import ru.ozero.desktop.desktopHomeEngineSettingsDestination

class DesktopWarpTransportTest {
    @Test
    fun `each transport opens its own settings from home`() {
        assertEquals(SettingsDestination.Warp, desktopHomeEngineSettingsDestination(DesktopEngineOption.WARP.name))
        assertEquals(SettingsDestination.Masque, desktopHomeEngineSettingsDestination(DesktopEngineOption.MASQUE.name))
    }
}
