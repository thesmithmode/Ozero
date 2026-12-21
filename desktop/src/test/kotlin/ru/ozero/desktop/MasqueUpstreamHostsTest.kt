package ru.ozero.desktop

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.masque.MasqueTransport

internal class MasqueUpstreamHostsTest {
    @Test
    fun `transport and IPv6 settings restrict bypasses including the H2 default`() {
        val fields = JSONObject()
            .put("endpoint_v4", "192.0.2.1")
            .put("endpoint_v6", "2001:db8::1")
            .put("endpoint_h2_v6", "2001:db8::2")
        assertEquals(listOf("192.0.2.1"), masqueUpstreamHosts(fields, MasqueTransport.H3, false))
        assertEquals(listOf("162.159.198.2"), masqueUpstreamHosts(fields, MasqueTransport.H2, false))
        assertEquals(
            listOf("192.0.2.1", "2001:db8::1", "162.159.198.2", "2001:db8::2"),
            masqueUpstreamHosts(fields, MasqueTransport.AUTO, true),
        )
    }

    @Test
    fun `shared H2 and H3 endpoints create one bypass per address`() {
        val fields = JSONObject()
            .put("endpoint_v4", "192.0.2.1")
            .put("endpoint_h2_v4", "192.0.2.1")
            .put("endpoint_v6", "2001:db8::1")
            .put("endpoint_h2_v6", "2001:0db8:0:0:0:0:0:1")
        assertEquals(listOf("192.0.2.1", "2001:db8::1"), masqueUpstreamHosts(fields, MasqueTransport.AUTO, true))
        fields.put("endpoint_h2_v4", "192.0.2.2").put("endpoint_v6", "").remove("endpoint_h2_v6")
        assertEquals(listOf("192.0.2.1", "192.0.2.2"), masqueUpstreamHosts(fields, MasqueTransport.AUTO, true))
    }
}
