package ru.ozero.enginewarp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SharedPresetCatalogTest {
    @Test
    fun `desktop shows the same ordered AWG choices without exposing auxiliary presets`() {
        assertEquals(10, AwgPresets.ALL.size)
        assertEquals(10, AwgPresets.ALL.map { it.id }.distinct().size)
        assertTrue(AwgPresets.ALL.all { it.name.isNotBlank() })
        assertEquals(
            listOf("default_warp", "off", "light", "tspu", "aggressive"),
            AwgPresets.CLICKABLE.map { it.id },
        )
        assertEquals(0, AwgPresets.I1_OFF.params.payloadPacketSizeCount1)
    }

    @Test
    fun `endpoint choices retain unique identities and usable ports`() {
        val entries = EndpointPresets.ALL
        assertEquals(10, entries.size)
        assertEquals(10, entries.map { it.id }.distinct().size)
        assertEquals(10, entries.map { it.endpoint }.distinct().size)
        for (entry in entries) {
            assertTrue(entry.name.isNotBlank())
            assertTrue(entry.endpoint.substringBeforeLast(':').isNotBlank())
            assertTrue(entry.endpoint.substringAfterLast(':').toInt() in 1..65535)
        }
    }
}
