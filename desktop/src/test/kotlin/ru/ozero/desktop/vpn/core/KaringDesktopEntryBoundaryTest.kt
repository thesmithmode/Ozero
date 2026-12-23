package ru.ozero.desktop.vpn.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class KaringDesktopEntryBoundaryTest {
    private fun candidate(content: String): KaringLinuxDesktop.Candidate? =
        KaringLinuxDesktop.candidate(KaringScheme.DesktopEntry("/home/user/karing.desktop", content))

    @Test
    fun `only the main desktop entry supplies launch and MIME fields`() {
        val main = "[Desktop Entry]\nType=Application\nExec=\"/opt/Karing App/karing\" %u\n"
        val mime = "MimeType=x-scheme-handler/karing;\n"
        val action = "[Desktop Action Other]\nExec=other %U\nMimeType=x-scheme-handler/other;\n"
        assertEquals(KaringLinuxDesktop.Candidate("/opt/Karing App/karing", false), candidate(main + mime + action))
        assertNull(candidate(main + action + mime))
        assertNull(candidate(main + mime + "[Desktop Entry]\n"))
        assertNull(candidate(main + mime + "Exec=karing %U\n"))
        assertNull(candidate(main + mime + "Type=Application\n"))
    }

    @Test
    fun `launch tokens and scheme names must match exactly`() {
        val prefix = "[Desktop Entry]\nType=Application\n"
        val mime = "MimeType=x-scheme-handler/karing;\n"
        for (command in listOf(
            "karing-helper %U",
            "relative/karing %U",
            "karing --flag %U",
            "karing %U trailing",
            "karing %f",
            "\"/opt/karing\"extra %U",
        )) {
            assertNull(candidate(prefix + "Exec=$command\n" + mime), command)
        }
        for (scheme in listOf("x-scheme-handler/karing-extra", "prefix-x-scheme-handler/karing", "")) {
            assertNull(candidate(prefix + "Exec=karing %U\nMimeType=$scheme;\n"), scheme)
        }
    }
}
