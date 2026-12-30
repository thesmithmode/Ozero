package ru.ozero.enginescore

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class XhttpSettingsTest {
    @Test
    fun validatesModesAndStrictExtras() {
        assertEquals("auto", XhttpSettings.parse(null, null).mode)
        assertNull(XhttpSettings.parse("", "null").noGRPCHeader)
        assertEquals(true, XhttpSettings.parse("packet-up", "{\"noGRPCHeader\":true}").noGRPCHeader)
        assertEquals(false, XhttpSettings.parse("stream-up", "{\"xPaddingObfsMode\":false}").xPaddingObfsMode)
        assertEquals("stream-one", XhttpSettings.parse("stream-one", "{}").mode)
        assertEquals(true, XhttpSettings.parse("auto", "{\"noGRPCHea\\u0064er\":true}").noGRPCHeader)
        listOf(
            "{\"unknown\":true}", "{\"noGRPCHeader\":1}", "{\"noGRPCHeader\":true,}",
            "{\"noGRPCHeader\":true,\"noGRPCHeader\":false}", "{bad}", "[]", "{}junk",
        ).forEach { extra ->
            assertThrows(IllegalArgumentException::class.java) { XhttpSettings.parse("auto", extra) }
        }
        assertThrows(IllegalArgumentException::class.java) { XhttpSettings.parse("invalid", null) }
    }
}
