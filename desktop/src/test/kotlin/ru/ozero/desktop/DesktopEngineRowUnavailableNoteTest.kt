package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.settings.DESKTOP_TGWSS_BLOCKER_UI

class DesktopEngineRowUnavailableNoteTest {
    @Test
    fun gfVpnRowExplainsOnlyUnsupportedPlatforms() {
        assertNull(desktopEngineRowUnavailableNote(SettingsDestination.GfVpn, gfVpnSupported = true))
        assertEquals(
            GfVpnV2Runtime.UNSUPPORTED_MESSAGE,
            desktopEngineRowUnavailableNote(SettingsDestination.GfVpn, gfVpnSupported = false),
        )
        assertEquals(
            GfVpnV2Runtime.bundled().supported,
            desktopEngineRowUnavailableNote(SettingsDestination.GfVpn) == null,
        )
    }

    @Test
    fun otherRowsKeepTheirNotes() {
        assertEquals(
            DESKTOP_TGWSS_BLOCKER_UI.substringBefore('.') + ".",
            desktopEngineRowUnavailableNote(SettingsDestination.TelegramWss),
        )
        assertNull(desktopEngineRowUnavailableNote(SettingsDestination.MasterDns))
    }
}
