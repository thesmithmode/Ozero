package ru.ozero.desktop.vpn.core

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class DesktopProxyChainEngineTest {
    @Test
    fun `adds a local socks outbound as detour for proxy outbounds`() {
        val chained = JSONObject(
            DesktopProxyChainEngine.withSocksUpstream(
                """{"outbounds":[{"type":"vless","tag":"proxy","server":"proxy.example","server_port":443},{"type":"direct","tag":"direct"}]}""",
                "127.0.0.1",
                43127,
            ),
        )
        val outbounds = chained.getJSONArray("outbounds")

        assertEquals("ozero-chain-upstream", outbounds.getJSONObject(0).getString("detour"))
        assertEquals("direct", outbounds.getJSONObject(1).getString("type"))
        assertEquals("127.0.0.1", outbounds.getJSONObject(2).getString("server"))
        assertEquals(43127, outbounds.getJSONObject(2).getInt("server_port"))
    }

    @Test
    fun `adds upstream below existing outbound chain`() {
        val chained = JSONObject(
            DesktopProxyChainEngine.withSocksUpstream(
                """{"outbounds":[{"type":"vless","tag":"first","server":"proxy.example"},{"type":"vless","tag":"last","server":"proxy.example","detour":"first"}]}""",
                "127.0.0.1",
                43127,
            ),
        )
        val outbounds = chained.getJSONArray("outbounds")

        assertEquals("ozero-chain-upstream", outbounds.getJSONObject(0).getString("detour"))
        assertEquals("first", outbounds.getJSONObject(1).getString("detour"))
    }

    @Test
    fun `rejects non-loopback upstream`() {
        assertThrows(IllegalArgumentException::class.java) {
            DesktopProxyChainEngine.withSocksUpstream(
                """{"outbounds":[{"type":"vless","server":"proxy.example"}]}""",
                "192.0.2.1",
                43127,
            )
        }
    }

    @Test
    fun `cleans a started head when the tail fails`() {
        val stopped = mutableListOf<String>()
        val head = FakeEngine("head", stopped)
        val tail = object : DesktopProxyEngine {
            override val id: String = "tail"
            override fun start(configJson: String): ProxyEngineSession {
                error("tail failed")
            }
        }
        val chain = DesktopProxyChainEngine(
            head = head,
            tail = tail,
            headConfigJson = "{}",
            tailConfigJson = """{"outbounds":[{"type":"vless","server":"proxy.example"}]}""",
        )

        assertThrows(IllegalStateException::class.java) { chain.start("") }
        assertEquals(listOf("head"), stopped)
    }

    private class FakeEngine(
        override val id: String,
        private val stopped: MutableList<String>,
    ) : DesktopProxyEngine {
        override fun start(configJson: String): ProxyEngineSession = ProxyEngineSession("127.0.0.1", 1080) {
            stopped += id
        }
    }
}
