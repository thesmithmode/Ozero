package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

class DesktopEngineOptionsTest {
    @Test
    fun `desktop engine catalog preserves persisted ids display names and order`() {
        assertEquals(
            listOf(
                "BYEDPI", "URNETWORK", "WARP", "SINGBOX",
                "FPTN", "OPERA", "MASQUE", "GFVPN",
            ),
            DesktopEngineOption.entries.map { it.name },
        )
        assertEquals(
            listOf(
                "ByeDPI", "URnetwork", "WARP", "Sing-box",
                "FPTN", "Opera Proxy", "WARP 2 (MASQUE)", "gfVPN",
            ),
            DesktopEngineOption.entries.map { it.displayName },
        )
    }

    @Test
    fun `desktop default priority follows Android order for desktop engines`() {
        assertEquals(
            listOf(
                DesktopEngineOption.WARP.name,
                DesktopEngineOption.URNETWORK.name,
                DesktopEngineOption.BYEDPI.name,
                DesktopEngineOption.SINGBOX.name,
                DesktopEngineOption.FPTN.name,
                DesktopEngineOption.MASQUE.name,
            ),
            DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY,
        )
        assertFalse(DesktopEngineOption.GFVPN.name in DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY)
        assertFalse("TGWSS" in DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY)
    }

    @Test
    fun `manual chip order follows Auto priority then includes every remaining engine once`() {
        val prioritized = listOf(DesktopEngineOption.WARP, DesktopEngineOption.FPTN)

        val ordered = desktopManualEngineChipOrder(
            listOf("TGWSS", "WARP", "UNKNOWN", "FPTN", "WARP"),
        )

        val others = DesktopEngineOption.entries.filterNot { it in prioritized || it == DesktopEngineOption.MASQUE }
        assertEquals(prioritized + others, ordered)
    }

    @Test
    fun `moving a grouped WARP row keeps the original transport order and ids`() {
        val original = listOf("SINGBOX", "MASQUE", "FPTN", "WARP")
        val up = listOf("MASQUE", "WARP", "SINGBOX", "FPTN")
        val down = listOf("SINGBOX", "FPTN", "MASQUE", "WARP")
        for (id in listOf("MASQUE", "WARP")) {
            assertEquals(up, desktopMoveAutoChoice(original, id, -1))
            assertEquals(down, desktopMoveAutoChoice(original, id, 1))
        }
        assertEquals(original, desktopMoveAutoChoice(original, "FPTN", 1))
        assertEquals(original, desktopMoveAutoChoice(original, "SINGBOX", -1))
        assertEquals(original, desktopMoveAutoChoice(original, "SINGBOX", 0))
        assertEquals(original, desktopMoveAutoChoice(original, "WARP", 2))
        assertEquals(original, desktopMoveAutoChoice(original, "MISSING", 1))
        val alternate = listOf("SINGBOX", "WARP", "FPTN", "MASQUE", "UNKNOWN")
        for (id in listOf("MASQUE", "WARP")) {
            assertEquals(
                listOf("WARP", "MASQUE", "SINGBOX", "FPTN", "UNKNOWN"),
                desktopMoveAutoChoice(alternate, id, -1),
            )
            assertEquals(
                listOf("SINGBOX", "FPTN", "WARP", "MASQUE", "UNKNOWN"),
                desktopMoveAutoChoice(alternate, id, 1),
            )
        }
        val single = listOf("MASQUE", "FPTN")
        assertEquals(single.reversed(), desktopMoveAutoChoice(single, "FPTN", -1))
        assertEquals(single.reversed(), desktopMoveAutoChoice(single, "WARP", 1))
        assertEquals(single.reversed(), desktopMoveAutoChoice(single, "MASQUE", 1))
    }

    @Test
    fun `no Auto priority still shows the manual engine catalog`() {
        val ordered = desktopManualEngineChipOrder(emptyList())

        assertEquals(DesktopEngineOption.entries.filterNot { it == DesktopEngineOption.MASQUE }, ordered)
        val migrated = desktopManualEngineChipOrder(listOf("MASQUE", "SINGBOX", "WARP"))
        assertEquals(DesktopEngineOption.WARP, migrated.first())
        assertEquals(1, desktopManualEngineChipOrder(listOf("MASQUE", "WARP")).count { it == DesktopEngineOption.WARP })
    }
}
