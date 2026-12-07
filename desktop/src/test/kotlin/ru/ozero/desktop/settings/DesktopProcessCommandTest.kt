package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DesktopProcessCommandTest {
    @Test
    fun `Linux child command is bound to the desktop parent lifetime`() {
        if (!System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) return

        assertEquals(
            listOf("/usr/bin/setpriv", "--pdeathsig=TERM", "--", "/usr/libexec/ozero/engine", "run"),
            parentBoundCommand(listOf("/usr/libexec/ozero/engine", "run")),
        )
    }
}
