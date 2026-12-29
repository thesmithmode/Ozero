package ru.ozero.desktop.vpn.core

import java.util.concurrent.CompletableFuture
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopProxyChainEngineEdgeTest {
    @Test
    fun `tail startup failure retains a failed head cleanup for an explicit retry`() {
        val failure = IllegalStateException("head stop")
        var attempts = 0
        val session = ProxyEngineSession("127.0.0.1", 10001) {
            if (++attempts == 1) throw failure
        }
        val head = SessionEngine("head", session)
        val startup = IllegalStateException("tail startup")
        val tail = object : DesktopProxyEngine {
            override val id = "tail"
            override fun start(configJson: String): ProxyEngineSession = throw startup
        }
        val engine = chain(head, tail)
        assertSame(startup, assertThrows(IllegalStateException::class.java) { engine.start("{}") })
        assertSame(failure, startup.suppressed.single().cause)
        assertThrows(IllegalStateException::class.java) { engine.start("{}") }
        engine.close()
        assertEquals(2, attempts)
    }

    @Test
    fun `closing an obsolete chain session cannot stop the replacement tail`() {
        val head = SessionEngine("head", ProxyEngineSession("127.0.0.1", 10001) {})
        var closes = 0
        val tail = RotatingEngine(
            "tail",
            mutableListOf(
                ProxyEngineSession("127.0.0.1", 10002) { closes++ },
                ProxyEngineSession("127.0.0.1", 10003) { closes++ },
            ),
        )
        val engine = chain(head, tail)
        val obsolete = engine.start("{}")
        engine.close()
        val current = engine.start("{}")
        obsolete.close()
        assertEquals(1, closes)
        current.close()
        assertEquals(2, closes)
    }

    @Test
    fun `rewrites only eligible outbounds and validates chain config shape`() {
        val original = """{"outbounds":[
            {"type":"vless","tag":"existing","server":"one.example"},
            {"type":"direct","server":"ignored.example"},
            {"type":"block","server":"ignored.example"},
            {"type":"dns","server":"ignored.example"},
            {"type":"selector","server":"ignored.example"},
            {"type":"urltest","server":"ignored.example"},
            {"type":"vless"},
            {"type":"vless","server":"two.example","detour":"existing"}
        ]}"""

        val outbounds = JSONObject(DesktopProxyChainEngine.withSocksUpstream(original, "::1", 65535))
            .getJSONArray("outbounds")

        assertEquals("ozero-chain-upstream", outbounds.getJSONObject(0).getString("detour"))
        (1..6).forEach { index -> assertFalse(outbounds.getJSONObject(index).has("detour")) }
        assertEquals("existing", outbounds.getJSONObject(7).getString("detour"))
        assertEquals("ozero-chain-upstream", outbounds.getJSONObject(8).getString("tag"))
        assertEquals("::1", outbounds.getJSONObject(8).getString("server"))
        assertEquals(65535, outbounds.getJSONObject(8).getInt("server_port"))
        assertThrows(IllegalArgumentException::class.java) {
            DesktopProxyChainEngine.withSocksUpstream("{}", "127.0.0.1", 1080)
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopProxyChainEngine.withSocksUpstream("""{"outbounds":[]}""", "127.0.0.1", 1080)
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopProxyChainEngine.withSocksUpstream("""{"outbounds":[1]}""", "127.0.0.1", 1080)
        }
        for (port in listOf(0, 65_536)) {
            assertThrows(IllegalArgumentException::class.java) {
                DesktopProxyChainEngine.withSocksUpstream(original, "127.0.0.1", port)
            }
        }
    }

    @Test
    fun `tail and head exit signals both propagate to chain session`() {
        val headExit = CompletableFuture<Int>()
        val tailExit = CompletableFuture<Int>()
        val head = SessionEngine("head", ProxyEngineSession("127.0.0.1", 10001, headExit) {})
        val tail = SessionEngine("tail", ProxyEngineSession("127.0.0.1", 10002, tailExit) {})
        val firstChain = chain(head, tail)

        val session = firstChain.start("ignored")
        assertTrue(session.isAlive())
        headExit.complete(4)
        assertFalse(session.isAlive())

        val nextHeadExit = CompletableFuture<Int>()
        val nextTailExit = CompletableFuture<Int>()
        val nextHead = SessionEngine("head2", ProxyEngineSession("127.0.0.1", 10003, nextHeadExit) {})
        val nextTail = SessionEngine("tail2", ProxyEngineSession("127.0.0.1", 10004, nextTailExit) {})
        val nextSession = chain(nextHead, nextTail).start("ignored")
        nextTailExit.completeExceptionally(IllegalStateException("tail exited"))
        assertFalse(nextSession.isAlive())
    }

    @Test
    fun `chain prevents concurrent restarts until both sessions close and then supports restart`() {
        val headSession = ProxyEngineSession("127.0.0.1", 10001) {}
        val tailSession = ProxyEngineSession("127.0.0.1", 10002) {}
        val head = RotatingEngine("head", mutableListOf(headSession, ProxyEngineSession("127.0.0.1", 10003) {}))
        val tail = RotatingEngine("tail", mutableListOf(tailSession, ProxyEngineSession("127.0.0.1", 10004) {}))
        val chain = chain(head, tail)

        val first = chain.start("ignored")
        assertThrows(IllegalStateException::class.java) { chain.start("ignored") }
        first.close()
        val second = chain.start("ignored")
        assertEquals(10004, second.port)
        second.close()
        chain.close()
    }

    @Test
    fun `chain cleanup attempts both sessions and preserves failures in order`() {
        val tailFailure = IllegalStateException("tail cleanup")
        val headFailure = IllegalArgumentException("head cleanup")
        val head = SessionEngine("head", ProxyEngineSession("127.0.0.1", 10001) { throw headFailure })
        val tail = SessionEngine("tail", ProxyEngineSession("127.0.0.1", 10002) { throw tailFailure })
        val chain = chain(head, tail)
        val session = chain.start("ignored")

        val failure = assertThrows(IllegalStateException::class.java) { session.close() }

        assertEquals("Desktop proxy chain cleanup failed", failure.message)
        assertSame(tailFailure, failure.cause)
        assertEquals(listOf(headFailure), tailFailure.suppressed.toList())
    }

    @Test
    fun `shutdown retries failed session before closing engines and resources`() {
        val closed = mutableListOf<String>()
        val sessionFailure = IllegalStateException("tail session")
        var failTail = true
        fun engine(name: String, failSession: Boolean) = object : DesktopProxyEngine, AutoCloseable {
            override val id = name
            override fun start(configJson: String) = ProxyEngineSession("127.0.0.1", 1080) {
                closed += "$name session"
                if (failSession && failTail) throw sessionFailure
            }
            override fun close() {
                closed += "$name engine"
            }
        }
        val chain = DesktopProxyChainEngine(
            engine("head", false), engine("tail", true), "{}",
            """{"outbounds":[{"type":"vless","server":"proxy.example"}]}""",
            listOf(AutoCloseable { closed += "resource" }),
        )
        chain.start("ignored")

        val failure = assertThrows(IllegalStateException::class.java) { chain.close() }

        assertSame(sessionFailure, failure.cause)
        assertEquals(listOf("tail session", "head session"), closed)
        failTail = false
        chain.close()
        assertEquals(
            listOf("tail session", "head session", "tail session", "tail engine", "head engine", "resource"),
            closed,
        )
    }

    @Test
    fun `chain shutdown closes every owned engine and resource despite individual failures`() {
        val tailFailure = IllegalStateException("tail close")
        val headFailure = IllegalArgumentException("head close")
        val resourceFailure = UnsupportedOperationException("resource close")
        val closed = mutableListOf<String>()
        val head = ClosingEngine("head", closed, headFailure)
        val tail = ClosingEngine("tail", closed, tailFailure)
        val chain = DesktopProxyChainEngine(
            head,
            tail,
            "{}",
            "{}",
            ownedResources = listOf(
                AutoCloseable {
                    closed += "resource"
                    throw resourceFailure
                },
            ),
        )

        val failure = assertThrows(IllegalStateException::class.java) { chain.close() }

        assertEquals(listOf("tail", "head", "resource"), closed)
        assertEquals("Desktop proxy chain resource cleanup failed", failure.message)
        assertSame(tailFailure, failure.cause)
        assertEquals(listOf(headFailure, resourceFailure), tailFailure.suppressed.toList())
    }

    private fun chain(head: DesktopProxyEngine, tail: DesktopProxyEngine) = DesktopProxyChainEngine(
        head = head,
        tail = tail,
        headConfigJson = "head-config",
        tailConfigJson = """{"outbounds":[{"type":"vless","server":"proxy.example"}]}""",
    )

    private open class SessionEngine(
        override val id: String,
        private val session: ProxyEngineSession,
    ) : DesktopProxyEngine {
        override fun start(configJson: String): ProxyEngineSession = session
    }

    private class RotatingEngine(
        id: String,
        private val sessions: MutableList<ProxyEngineSession>,
    ) : DesktopProxyEngine {
        override val id: String = id
        override fun start(configJson: String): ProxyEngineSession = sessions.removeAt(0)
    }

    private class ClosingEngine(
        override val id: String,
        private val closed: MutableList<String>,
        private val failure: Throwable,
    ) : DesktopProxyEngine, AutoCloseable {
        override fun start(configJson: String): ProxyEngineSession = error("Unexpected start")

        override fun close() {
            closed += id
            throw failure
        }
    }
}
