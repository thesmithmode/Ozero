package ru.ozero.singboxconfig

import kotlin.test.assertEquals
import org.json.JSONObject
import org.junit.jupiter.api.Test
import ru.ozero.singboxfmt.AnyTlsBean

class ModernOutboundEscapingTest {
    @Test
    fun `modern outbound preserves escaped credentials`() {
        val password = "quoted\" slash\\ control\n"
        val bean = AnyTlsBean().apply {
            serverAddress = "server.example"
            serverPort = 443
            this.password = password
        }
        val outbound = JSONObject(ConfigBuilder.buildSingboxConfig(bean))
            .getJSONArray("outbounds").getJSONObject(0)
        assertEquals(password, outbound.getString("password"))
    }
}
