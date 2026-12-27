package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class DesktopAutoContinuationTest {
    private val priority = listOf("A", "B", "A", "C", "D", "B")

    @Test
    fun `verified B can advance once to C without retrying A or wrapping after D`() {
        val pass = DesktopAutoPass(priority)
        assertEquals("C", pass.next("B") { true })
        assertEquals("D", pass.next("B") { it != "C" })
        assertNull(pass.next("D") { true })
        assertNull(pass.next("Z") { true })
    }

    @Test
    fun `an incompatible next engine cannot be skipped to reach another protected engine`() {
        val pass = DesktopAutoPass(priority)
        assertNull(pass.transition("B", eligible = { true }, transferable = { it != "C" }))
        assertNull(pass.transition("B", eligible = { true }, transferable = { it != "B" }))
        assertEquals("D", pass.transition("B", eligible = { it != "C" }, transferable = { true }))
    }

    @Test
    fun `a target requiring external bootstrap can only be the source of a protected transfer`() {
        val pass = DesktopAutoPass(listOf("MASQUE", "SINGBOX", "OPERA"))
        val bootstrap: (String) -> Boolean = { it == "SINGBOX" }
        assertEquals("SINGBOX", pass.transition("MASQUE", { true }, { true }, bootstrap))
        assertNull(pass.transition("SINGBOX", { true }, { true }, bootstrap))
    }

    @Test
    fun `only supported platforms participate in protected recovery`() {
        assertEquals(true, supportsDesktopAutoGuard("Windows 11"))
        assertFalse(supportsDesktopAutoGuard("Mac OS X"))
        assertEquals(true, supportsDesktopAutoGuard("Linux"))
    }

    @Test
    fun `changing manual selection revokes the original auto pass even after restoration`() {
        val history = DesktopAutoHistory()
        val pass = history.selection(listOf("original"), priority)
        history.selectionChanged()
        assertFalse(pass.isCurrent())
        assertFalse(pass.sameNetwork(listOf("other")))
    }
}
