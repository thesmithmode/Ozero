package ru.ozero.desktop

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.masque.MasqueTransport

internal class MasqueEmptyEndpointPolicyTest {
    @Test
    fun `missing H3 addresses produce no bypass while H2 retains its default`() {
        val fields = JSONObject()
            .put("endpoint_v4", " ")
            .put("endpoint_v6", "")
            .put("endpoint_h2_v4", "")
            .put("endpoint_h2_v6", " ")
        assertEquals(emptyList<String>(), masqueUpstreamHosts(fields, MasqueTransport.H3, true))
        assertEquals(listOf("162.159.198.2"), masqueUpstreamHosts(fields, MasqueTransport.H2, true))
        assertEquals(listOf("162.159.198.2"), masqueUpstreamHosts(fields, MasqueTransport.AUTO, true))
    }

    @Test
    fun `invalid endpoint is rejected before creating a bypass`() {
        val fields = JSONObject().put("endpoint_v4", "192.0.2.999")
        assertThrows(IllegalArgumentException::class.java) {
            masqueUpstreamHosts(fields, MasqueTransport.H3, false)
        }
    }
}
