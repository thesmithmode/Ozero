package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.desktopUrnetworkRuntimeNotice

class DesktopRussianRuntimeCopyTest {
    @Test
    fun `WARP runtime title is Russian`() {
        assertTrue(DESKTOP_WARP_RUNTIME_TITLE.startsWith("Работа WARP на компьютере"))
    }

    @Test
    fun `URnetwork runtime notices use Russian terms on supported and unsupported systems`() {
        val notices = listOf(desktopUrnetworkRuntimeNotice(true), desktopUrnetworkRuntimeNotice(false))

        notices.forEach { notice ->
            assertTrue(notice.contains("Встроенный компонент URnetwork"))
            assertFalse(notice.contains("desktop host runtime", ignoreCase = true))
        }
    }

    @Test
    fun `Telegram WSS blocker uses Russian descriptions without implementation jargon`() {
        assertTrue(DESKTOP_TGWSS_BLOCKER_UI.startsWith("Telegram WSS пока недоступен на ПК."))
        listOf("standalone", "fallback", "underlay relay", "connection runtime", "underlay helper")
            .forEach { term -> assertFalse(DESKTOP_TGWSS_BLOCKER_UI.contains(term, ignoreCase = true)) }
    }
}
