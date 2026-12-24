package ru.ozero.desktop.engines.singbox

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.vpn.core.DesktopProxyChainEngine
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession

class PolicyTunTargetProxyOwnershipTest {
    @Test
    fun `invalid engine routing identifier or bypass list is rejected before ownership transfer`() {
        val unknown = Engine("unsupported-engine")
        val engine = Engine()
        assertThrows(IllegalArgumentException::class.java) { unknown.open() }
        assertThrows(IllegalArgumentException::class.java) { engine.open(identifier = "bad tag") }
        assertThrows(IllegalArgumentException::class.java) { engine.open(hosts = emptyList()) }
        assertTrue(unknown.events.isEmpty())
        assertTrue(engine.events.isEmpty())
    }

    @Test
    fun `startup failure preserves the primary error and suppressed owner cleanup`() {
        val engine = Engine()
        val failure = IllegalArgumentException("startup")
        engine.startError = failure
        engine.ownerError = IllegalStateException("owner")

        val thrown = assertThrows(IllegalArgumentException::class.java) { engine.open() }

        assertSame(failure, thrown)
        assertSame(engine.ownerError, thrown.suppressed.single())
        assertEquals(listOf("start", "owner"), engine.events)
    }

    @Test
    fun `invalid endpoint and exited session release resources and report both cleanup failures`() {
        for (dead in listOf(false, true)) {
            val engine = Engine()
            if (dead) engine.exit.complete(2) else engine.host = "192.0.2.3"
            engine.sessionError = IllegalArgumentException("session")
            engine.ownerError = IllegalStateException("owner")

            val error = assertThrows(RuntimeException::class.java) { engine.open() }

            assertEquals(listOf("start", "session", "owner"), engine.events)
            assertEquals(listOf(engine.sessionError, engine.ownerError), error.suppressed.toList())
        }
    }

    @Test
    fun `failed session and owner cleanup can both be retried and successful close is idempotent`() {
        for (sessionFails in listOf(false, true)) {
            val engine = Engine()
            val target = engine.open("singbox")
            assertEquals("singbox", target.engineId)
            assertTrue(target.supportsIpv6)
            assertFalse(target.isExited())
            assertSame(engine.exit, target.exitSignal())
            assertEquals("engine", target.outboundJson().getString("tag"))
            target.startAfterProtectedRoutes(listOf("192.0.2.1/32"))
            engine.exit.complete(8)
            assertTrue(target.isExited())
            if (sessionFails) engine.sessionError = IllegalArgumentException("session")
            engine.ownerError = IllegalStateException("owner")

            val failure = assertThrows(IllegalStateException::class.java) { target.close() }

            assertSame(engine.sessionError ?: engine.ownerError, failure.cause)
            if (sessionFails) assertSame(engine.ownerError, failure.cause!!.suppressed.single())
            engine.sessionError = null
            engine.ownerError = null
            target.close()
            target.close()
            assertEquals(if (sessionFails) 2 else 1, engine.events.count { it == "session" })
            assertEquals(2, engine.events.count { it == "owner" })
        }
    }

    @Test
    fun `owner reporting the same failure twice preserves the original and permits retry`() {
        val engine = Engine()
        val primary = IllegalStateException("engine busy")
        val cleanup = IllegalArgumentException("release failed")
        primary.addSuppressed(cleanup)
        engine.startError = primary
        engine.ownerError = cleanup
        assertSame(primary, assertThrows(IllegalStateException::class.java) { engine.open() })
        assertSame(cleanup, primary.suppressed.singleOrNull())

        engine.startError = null
        val target = engine.open()
        engine.sessionError = primary
        engine.ownerError = primary
        val failed = assertThrows(IllegalStateException::class.java) { target.close() }
        assertSame(primary, failed.cause)
        engine.sessionError = null
        engine.ownerError = null
        target.close()
        assertEquals(2, engine.events.count { it == "session" })
    }

    @Test
    fun `only the staged gfVPN engine gets additional admission`(@TempDir temp: Path) {
        val engine = object : ru.ozero.desktop.vpn.core.DesktopLoopbackOnlyProxyEngine {
            override val id = "GFVPN"
            override fun start(configJson: String): ProxyEngineSession = error("Must not start")
        }
        assertFalse(PolicyTunTargetProxy.supportsEngine(engine))
        assertThrows(IllegalArgumentException::class.java) {
            PolicyTunTargetProxy.start(engine, "{}", listOf("192.0.2.7"), "gfvpn")
        }
        val runtime = GfVpnV2Runtime(
            resourceOpener = { null },
            createWorkspace = { Files.createTempDirectory(temp, "workspace") },
            osName = "Linux",
            architecture = "amd64",
        )
        runtime.createEngine().use { assertTrue(PolicyTunTargetProxy.supportsEngine(it)) }
    }

    @Test
    fun `engine without separate owner releases session exactly once`() {
        var releases = 0
        val engine = object : DesktopProxyEngine {
            override val id = "singbox"
            override fun start(configJson: String) = ProxyEngineSession("127.0.0.1", 1080) { releases++ }
        }
        val target = PolicyTunTargetProxy.start(engine, "{}", listOf("192.0.2.7"))
        target.close()
        target.close()
        assertEquals(1, releases)
    }

    @Test
    fun `ownerless engine preserves startup errors and releases invalid sessions`() {
        val startup = IllegalStateException("start failed")
        var releases = 0
        val engine = object : DesktopProxyEngine {
            override val id = "singbox"
            override fun start(configJson: String): ProxyEngineSession {
                if (configJson.isEmpty()) throw startup
                return ProxyEngineSession("192.0.2.3", 1080) { releases++ }
            }
        }
        val hosts = listOf("192.0.2.1")
        val failure = assertThrows(IllegalStateException::class.java) {
            PolicyTunTargetProxy.start(engine, "", hosts)
        }
        assertSame(startup, failure)
        assertThrows(IllegalArgumentException::class.java) { PolicyTunTargetProxy.start(engine, "{}", hosts) }
        assertEquals(1, releases)
    }

    @Test
    fun `chained engine is admitted under its routing alias and both sessions follow target ownership`() {
        val lease = "11111111-1111-4111-8111-111111111111"
        val head = Engine("byedpi").apply { byeDpiLease = lease }
        val tail = Engine("singbox")
        val hosts = listOf("192.0.2.1")
        val profile = """{"outbounds":[{"type":"socks","server":"192.0.2.1","server_port":1080}]}"""
        val chain = DesktopProxyChainEngine(head, tail, "{}", profile)
        PolicyTunTargetProxy.start(chain, "{}", hosts, "byedpi-singbox").use { target ->
            assertEquals("byedpi-singbox", target.engineId)
            assertEquals(lease, target.linuxByeDpiLeaseId)
            val policy = ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy(
                ru.ozero.desktop.vpn.routing.DesktopRoutingAction.ENGINE, emptyList(), "byedpi-singbox",
            )
            val config = SingboxPolicyTunConfig.build(policy, target)
            assertEquals(lease, SingboxPolicyTunConfig.parse(config, target).linuxByeDpiLeaseId)
            assertFalse(target.isExited())
            head.exit.complete(3)
            assertTrue(target.isExited())
        }
        assertEquals(listOf("start", "session", "owner"), head.events)
        assertEquals(head.events, tail.events)
    }

    private class Engine(override val id: String = "OPERA") : DesktopProxyEngine, AutoCloseable {
        val events = mutableListOf<String>()
        val exit = CompletableFuture<Int>()
        var host = "127.0.0.1"
        var byeDpiLease: String? = null
        var startError: Exception? = null
        var sessionError: Exception? = null
        var ownerError: Exception? = null

        fun open(identifier: String = id, hosts: List<String> = listOf("192.0.2.1")) =
            PolicyTunTargetProxy.start(this, "{}", hosts, identifier)

        override fun start(configJson: String): ProxyEngineSession {
            events += "start"
            startError?.let { throw it }
            return ProxyEngineSession(host, 24000, exit, linuxByeDpiLeaseId = byeDpiLease) {
                events += "session"
                sessionError?.let { throw it }
            }
        }

        override fun close() {
            events += "owner"
            ownerError?.let { throw it }
        }
    }
}
