package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.components.moveTransportPriority
import ru.ozero.app.ui.components.moveVisibleTransportPriorityIds
import ru.ozero.app.ui.components.selectedTransportEngine
import ru.ozero.app.ui.components.visibleTransportEngine
import ru.ozero.app.ui.components.visibleTransportOrder
import ru.ozero.enginescore.EngineId

class TransportEngineSelectionDesktopTest {
    @Test
    fun `shared transport selection keeps the configured transport`() {
        assertNull(visibleTransportEngine(null))
        assertEquals(EngineId.WARP, visibleTransportEngine(EngineId.MASQUE))
        assertEquals(EngineId.MASQUE, selectedTransportEngine(EngineId.WARP, EngineId.MASQUE))
        assertEquals(EngineId.WARP, selectedTransportEngine(EngineId.WARP, EngineId.FPTN))
        assertEquals(listOf(EngineId.WARP), visibleTransportOrder(listOf(EngineId.WARP, EngineId.MASQUE)))
    }

    @Test
    fun `movement keeps adjacent WARP and MASQUE together and honors boundaries`() {
        for (block in listOf(listOf(EngineId.WARP, EngineId.MASQUE), listOf(EngineId.MASQUE, EngineId.WARP))) {
            val before = listOf(EngineId.FPTN) + block
            val after = block + EngineId.FPTN
            assertEquals(after, moveTransportPriority(before, EngineId.FPTN, 1))
            assertEquals(before, moveTransportPriority(after, EngineId.FPTN, -1))
            assertEquals(before, moveTransportPriority(before, EngineId.FPTN, -1))
        }
        assertEquals(
            listOf("WARP", "OPERA", "FPTN", "MASQUE"),
            moveVisibleTransportPriorityIds(listOf("WARP", "FPTN", "MASQUE", "OPERA"), "OPERA", -1),
        )
    }
}
