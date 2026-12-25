package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.settings.DESKTOP_TGWSS_BLOCKER_UI
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.desktopGfVpnRuntimeNotice

class DesktopEngineRowUnavailableNoteTest {
    @Test
    fun gfVpnRowExplainsOnlyUnsupportedPlatforms() {
        assertNull(desktopEngineRowUnavailableNote(SettingsDestination.GfVpn, gfVpnSupported = true))
        assertEquals(
            desktopGfVpnRuntimeNotice(false, "ru"),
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
    }

    @Test
    fun `runtime guidance reflects platform support in each UI language`() {
        DesktopStrings.SUPPORTED_TAGS.filter(String::isNotEmpty).forEach { tag ->
            val supported = desktopGfVpnRuntimeNotice(true, tag)
            val unsupported = desktopGfVpnRuntimeNotice(false, tag)
            val telegram = desktopEngineRowUnavailableNote(SettingsDestination.TelegramWss, languageTag = tag)!!

            assertTrue(supported.contains("Linux x64"), tag)
            assertTrue(supported.contains("Windows x64"), tag)
            assertTrue(unsupported.contains("Linux x64"), tag)
            assertTrue(unsupported.contains("Windows x64"), tag)
            assertTrue(supported != unsupported, tag)
            assertTrue(telegram.contains("Telegram WSS"), tag)
        }
    }
}
