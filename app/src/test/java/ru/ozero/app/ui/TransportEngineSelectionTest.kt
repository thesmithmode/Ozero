package ru.ozero.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import ru.ozero.app.ui.components.moveTransportPriority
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
    fun `both arrows move just one transport across an adjacent engine`() {
        for (block in listOf(
            listOf(EngineId.WARP, EngineId.MASQUE),
            listOf(EngineId.MASQUE, EngineId.WARP),
        )) {
            val before = listOf(EngineId.FPTN) + block
            val after = listOf(block.first(), EngineId.FPTN, block.last())
            assertEquals(after, moveTransportPriority(before, EngineId.FPTN, 1))
            assertEquals(after, moveTransportPriority(before, block.first(), -1))
            assertEquals(before, moveTransportPriority(after, EngineId.FPTN, -1))
            assertEquals(before, moveTransportPriority(after, block.first(), 1))
        }
        val separated = listOf(EngineId.FPTN, EngineId.WARP, EngineId.OPERA, EngineId.MASQUE)
        assertEquals(
            listOf(EngineId.WARP, EngineId.FPTN, EngineId.OPERA, EngineId.MASQUE),
            moveTransportPriority(separated, EngineId.FPTN, 1),
        )
    }

    @Test
    fun `Auto moves MASQUE independently and rejects missing choices and boundaries`() {
        val priority = listOf(EngineId.GFVPN, EngineId.WARP, EngineId.FPTN, EngineId.MASQUE, EngineId.OPERA)
        assertEquals(priority, moveTransportPriority(priority, EngineId.MASQUE, 0))
        assertEquals(
            listOf(EngineId.GFVPN, EngineId.WARP, EngineId.MASQUE, EngineId.FPTN, EngineId.OPERA),
            moveTransportPriority(priority, EngineId.MASQUE, -1),
        )
        assertEquals(priority, moveTransportPriority(priority, EngineId.BYEDPI, 1))
        assertEquals(priority, moveTransportPriority(priority, EngineId.OPERA, 1))
        assertEquals(priority, moveTransportPriority(priority, EngineId.GFVPN, -1))
    }
}
