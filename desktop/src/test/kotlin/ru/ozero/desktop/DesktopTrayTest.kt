package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopStrings

internal class DesktopTrayTest {
    @Test
    fun `tray and home retain session ownership and cancellation priority`() {
        val calls = mutableListOf<String>()
        val actions = DesktopHomePageActions(
            {}, {}, { true }, { calls += "cancel" }, { calls += "connect" },
            { calls += "stop" }, { calls += "other" }, {},
        )
        for ((idle, other) in listOf(false to false, false to true, true to false, true to true)) {
            for (pending in listOf(false, true)) {
                val cancel = desktopPowerAction(idle, other, pending, true, false)
                assertTrue(cancel.enabled)
                cancel.perform(actions)
                assertEquals("cancel", calls.removeLast())
                val normal = desktopPowerAction(idle, other, pending, false, true)
                assertEquals(!pending, normal.enabled)
                normal.perform(actions)
                if (!pending) {
                    assertEquals(expectedAction(idle, other), calls.removeLast())
                }
                assertTrue(calls.isEmpty())
            }
        }
        assertFalse(desktopPowerAction(true, false, false, false, false).enabled)
    }

    @Test
    fun `tray power and status labels follow the chosen language without claiming a verified VPN`() {
        val keys = DesktopPowerAction.entries.flatMap { listOf(it.labelKey, it.statusKey) } +
            listOf("desktop_tray_show", "desktop_tray_quit", "desktop_tg_unavailable", "desktop_servers_heading")
        for (tag in DesktopStrings.SUPPORTED_TAGS.filter(String::isNotEmpty)) {
            for (key in keys) {
                val text = DesktopStrings.get(key, tag)
                assertTrue(text.isNotBlank(), "$key/$tag")
                if (tag != "ru") assertFalse(text.any { it in 'А'..'я' }, "$key/$tag")
            }
            assertTrue(DesktopStrings.get("desktop_tg_unavailable", tag).contains("WARP"), tag)
        }
    }

    private fun expectedAction(idle: Boolean, other: Boolean) = when {
        !idle -> "stop"
        other -> "other"
        else -> "connect"
    }

    @Test
    fun `launcher and tray use a contrasting background behind the white logo`() {
        val image = desktopLauncherIcon()
        assertEquals(96, image.width)
        assertEquals(96, image.height)
        assertEquals(0, image.getRGB(0, 0) ushr 24)
        assertEquals(0xff102539.toInt(), image.getRGB(48, 4))
        assertTrue((8..87).any { x -> (8..87).any { y -> (image.getRGB(x, y) and 255) > 180 } })
    }
}
