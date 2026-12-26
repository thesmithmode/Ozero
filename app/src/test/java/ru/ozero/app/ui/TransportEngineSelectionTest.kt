package ru.ozero.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import ru.ozero.app.ui.components.moveTransportPriority
import ru.ozero.app.ui.components.moveVisibleTransportPriorityIds
import ru.ozero.app.ui.components.selectedTransportEngine
import ru.ozero.app.ui.components.visibleTransportEngine
import ru.ozero.app.ui.components.visibleTransportEngineId
import ru.ozero.app.ui.components.visibleTransportOrder
import ru.ozero.enginescore.EngineId

class TransportEngineSelectionTest {
    @Test
    fun `WARP and MASQUE share one visible choice while retaining the selected transport`() {
        assertNull(visibleTransportEngine(null))
        assertNull(visibleTransportEngineId(null))
        assertEquals(EngineId.WARP, visibleTransportEngine(EngineId.MASQUE))
        assertEquals(EngineId.WARP.name, visibleTransportEngineId(EngineId.MASQUE.name))
        assertEquals(EngineId.MASQUE, selectedTransportEngine(EngineId.WARP, EngineId.MASQUE))
        assertEquals(EngineId.WARP, selectedTransportEngine(EngineId.WARP, EngineId.FPTN))
        assertEquals(EngineId.WARP, visibleTransportOrder(listOf(EngineId.WARP, EngineId.MASQUE)).single())
    }

    @Test
    fun `both arrows preserve the complete adjacent transport block`() {
        for (block in listOf(
            listOf(EngineId.WARP, EngineId.MASQUE),
            listOf(EngineId.MASQUE, EngineId.WARP),
        )) {
            val before = listOf(EngineId.FPTN) + block
            val after = block + EngineId.FPTN
            assertEquals(after, moveTransportPriority(before, EngineId.FPTN, 1))
            assertEquals(after, moveTransportPriority(before, EngineId.WARP, -1))
            assertEquals(before, moveTransportPriority(after, EngineId.FPTN, -1))
            assertEquals(before, moveTransportPriority(after, EngineId.WARP, 1))
        }
        val separated = listOf(EngineId.FPTN, EngineId.WARP, EngineId.OPERA, EngineId.MASQUE)
        assertEquals(
            listOf(EngineId.WARP, EngineId.FPTN, EngineId.OPERA, EngineId.MASQUE),
            moveTransportPriority(separated, EngineId.FPTN, 1),
        )
    }

    @Test
    fun `visible priority movement preserves grouped entries and no-op boundaries`() {
        val priority = listOf(EngineId.GFVPN, EngineId.WARP, EngineId.FPTN, EngineId.MASQUE, EngineId.OPERA)
        assertEquals(priority, moveTransportPriority(priority, EngineId.MASQUE, 0))
        assertEquals(
            listOf(EngineId.WARP, EngineId.MASQUE, EngineId.GFVPN, EngineId.FPTN, EngineId.OPERA),
            moveTransportPriority(priority, EngineId.MASQUE, -1),
        )
        assertEquals(
            listOf("WARP", "OPERA", "FPTN", "MASQUE"),
            moveVisibleTransportPriorityIds(listOf("WARP", "FPTN", "MASQUE", "OPERA"), "OPERA", -1),
        )
        assertEquals(priority, moveTransportPriority(priority, EngineId.GFVPN, -1))
    }
}
