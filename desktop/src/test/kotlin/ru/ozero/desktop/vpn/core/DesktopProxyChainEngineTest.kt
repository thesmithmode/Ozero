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
    fun `detour group must send every choice through the local upstream`() {
        val first = """{"type":"vless","tag":"first","server":"a"}"""
        val second = """{"type":"vless","tag":"second","server":"b"}"""
        val last = """{"type":"vless","tag":"last","server":"c","detour":"group"}"""
        for (type in listOf("selector", "urltest")) {
            val group = """{"type":"$type","tag":"group","outbounds":["first","second"]}"""
            val safe = """{"outbounds":[$first,$second,$group,$last]}"""
            DesktopProxyChainEngine.withSocksUpstream(safe, "127.0.0.1", 43127)
            val unsafeGroup = """{"type":"$type","tag":"group","outbounds":["first","direct"]}"""
            val direct = """{"type":"direct","tag":"direct"}"""
            val unsafe = """{"outbounds":[$first,$unsafeGroup,$last,$direct]}"""
            assertThrows(IllegalArgumentException::class.java) {
                DesktopProxyChainEngine.withSocksUpstream(unsafe, "127.0.0.1", 43127)
            }
            val cycle = """{"type":"$type","tag":"group","outbounds":["last"]}"""
            assertThrows(IllegalArgumentException::class.java) {
                DesktopProxyChainEngine.withSocksUpstream(
                    """{"outbounds":[$first,$cycle,$last]}""", "127.0.0.1", 43127,
                )
            }
        }
    }

    @Test
    fun `rejects remote outbounds whose detours cannot reach the local chain upstream`() {
        val unsafeOutbounds = listOf(
            """{"type":"vless","tag":"bad","server":"b","detour":"direct"},{"type":"direct","tag":"direct"}""",
            """{"type":"vless","tag":"bad","server":"b","detour":"missing"}""",
            """{"type":"vless","tag":"bad","server":"b","detour":"bad"}""",
            """{"type":"vless","tag":"bad","server":"b","detour":"ozero-chain-upstream"}""",
            """{"type":"vless","tag":"ozero-chain-upstream","server":"b"}""",
            """{"type":"vless","tag":"dup","server":"b"},{"type":"direct","tag":"dup"}""",
        )
        for (unsafe in unsafeOutbounds) {
            val profile = """{"outbounds":[{"type":"vless","tag":"ok","server":"a"},$unsafe]}"""
            assertThrows(IllegalArgumentException::class.java) {
                DesktopProxyChainEngine.withSocksUpstream(profile, "127.0.0.1", 43127)
            }
        }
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
    fun `chain publishes the exact ByeDPI helper lease rather than an unrelated tail`() {
        val lease = "11111111-1111-4111-8111-111111111111"
        val events = mutableListOf<String>()
        val head = object : DesktopProxyEngine {
            override val id = "byedpi"
            override fun start(configJson: String) = ProxyEngineSession(
                "127.0.0.1", 1080, linuxByeDpiLeaseId = lease,
            ) { events += "head" }
        }
        DesktopProxyChainEngine(
            head, FakeEngine("tail", events), "{}",
            """{"outbounds":[{"type":"vless","server":"proxy.example"}]}""",
        ).use { chain ->
            chain.start("{}").use { session -> assertEquals(lease, session.linuxByeDpiLeaseId) }
        }
        assertEquals(listOf("tail", "head"), events)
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

    @Test
    fun `resource failures preserve order even when the engines have no separate close method`() {
        val events = mutableListOf<String>()
        val first = IllegalStateException("first")
        val second = IllegalStateException("second")
        val chain = DesktopProxyChainEngine(
            FakeEngine("head", events),
            FakeEngine("tail", events),
            "{}",
            """{"outbounds":[{"type":"vless","server":"proxy.example"}]}""",
            listOf(
                AutoCloseable { throw first },
                AutoCloseable { events += "release" },
                AutoCloseable { throw second },
            ),
        )
        val session = chain.start("{}")
        val failure = assertThrows(IllegalStateException::class.java) { chain.close() }
        assertEquals(first, failure.cause)
        assertEquals(second, first.suppressed.single())
        session.close()
        assertEquals(listOf("tail", "head", "release"), events)
    }

    @Test
    fun `either proxy failure completes the combined exit only once`() {
        for (failHead in listOf(false, true)) {
            val head = java.util.concurrent.CompletableFuture<Int>()
            val tail = java.util.concurrent.CompletableFuture<Int>()
            fun engine(exit: java.util.concurrent.CompletableFuture<Int>) = object : DesktopProxyEngine {
                override val id = "fixture"
                override fun start(configJson: String) = ProxyEngineSession("127.0.0.1", 1080, exit) {}
            }
            DesktopProxyChainEngine(
                engine(head),
                engine(tail),
                "{}",
                """{"outbounds":[{"type":"vless","server":"proxy.example"}]}""",
            ).use { chain ->
                val session = chain.start("{}")
                val failure = IllegalStateException("proxy stopped")
                (if (failHead) head else tail).completeExceptionally(failure)
                (if (failHead) tail else head).complete(0)
                val exit = requireNotNull(session.onExit).toCompletableFuture()
                val reported = assertThrows(java.util.concurrent.CompletionException::class.java) { exit.join() }
                assertEquals(failure, reported.cause)
                assertEquals(false, session.isAlive())
            }
        }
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
