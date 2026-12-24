package ru.ozero.desktop.engines.singbox

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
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
    fun `factory-owned invalid input closes the owner but an unowned direct call does not`() {
        val engine = Engine()
        assertThrows(IllegalArgumentException::class.java) {
            PolicyTunTargetProxy.startOwned(engine, "{}", emptyList())
        }
        assertEquals(listOf("owner"), engine.events)
        engine.events.clear()
        val cleanup = IllegalStateException("owner")
        engine.ownerError = cleanup
        val failure = assertThrows(PolicyTargetStartupFailure::class.java) {
            PolicyTunTargetProxy.startOwned(engine, "{}", emptyList())
        }
        assertTrue(failure.primaryFailure is IllegalArgumentException)
        assertSame(cleanup, failure.primaryFailure.suppressed.single())
        assertEquals(listOf("owner"), engine.events)
        engine.ownerError = null
        failure.pendingCleanup.close()
        assertEquals(listOf("owner", "owner"), engine.events)
    }

    @Test
    fun `automatic Opera binds exactly the selected upstream before policy installation`() {
        val engine = Engine()
        engine.operaSelected = "93.184.216.34"
        val target = engine.open(identifier = "opera", hosts = emptyList())
        assertEquals(listOf("93.184.216.34"), target.upstreamHosts)
        target.close()
        assertEquals(listOf("start", "session", "owner"), engine.events)

        for (invalid in listOf(null, "127.0.0.1", "hostname.example")) {
            val missing = Engine().apply { operaSelected = invalid }
            assertThrows(IllegalArgumentException::class.java) {
                missing.open(identifier = "opera", hosts = emptyList())
            }
            assertEquals(listOf("start", "session", "owner"), missing.events)
        }
    }

    @Test
    fun `startup failure preserves the primary error and suppressed owner cleanup`() {
        val engine = Engine()
        val failure = IllegalArgumentException("startup")
        engine.startError = failure
        engine.ownerError = IllegalStateException("owner")

        val thrown = assertThrows(PolicyTargetStartupFailure::class.java) { engine.open() }

        assertSame(failure, thrown.primaryFailure)
        assertSame(engine.ownerError, failure.suppressed.single())
        assertEquals(listOf("start", "owner"), engine.events)
        engine.ownerError = null
        thrown.pendingCleanup.close()
        thrown.pendingCleanup.close()
        assertEquals(listOf("start", "owner", "owner"), engine.events)
    }

    @Test
    fun `invalid endpoint and exited session release resources and report both cleanup failures`() {
        for (dead in listOf(false, true)) {
            val engine = Engine()
            if (dead) engine.exit.complete(2) else engine.host = "192.0.2.3"
            engine.sessionError = IllegalArgumentException("session")
            engine.ownerError = IllegalStateException("owner")

            val error = assertThrows(PolicyTargetStartupFailure::class.java) { engine.open() }

            assertEquals(listOf("start", "session", "owner"), engine.events)
            assertEquals(listOf(engine.sessionError, engine.ownerError), error.primaryFailure.suppressed.toList())
            engine.ownerError = null
            assertSame(
                engine.sessionError,
                assertThrows(IllegalArgumentException::class.java) {
                    error.pendingCleanup.close()
                }
            )
            engine.sessionError = null
            error.pendingCleanup.close()
            error.pendingCleanup.close()
            assertEquals(listOf("start", "session", "owner", "session", "owner", "session"), engine.events)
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
        val pending = assertThrows(PolicyTargetStartupFailure::class.java) { engine.open() }
        assertSame(primary, pending.primaryFailure)
        assertSame(cleanup, primary.suppressed.singleOrNull())
        engine.ownerError = null
        pending.pendingCleanup.close()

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
            resourceOpener = { java.io.ByteArrayInputStream(byteArrayOf(1)) },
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
    @EnabledOnOs(OS.LINUX)
    fun `marked standalone ByeDPI policy uses numeric DNS and no arbitrary endpoint bypass`() {
        val lease = "11111111-1111-4111-8111-111111111111"
        for (invalidLease in listOf(null, "wrong")) {
            val missing = Engine("byedpi").apply { byeDpiLease = invalidLease }
            assertThrows(IllegalArgumentException::class.java) { missing.open(hosts = emptyList()) }
            assertEquals(listOf("start", "session", "owner"), missing.events)
        }
        val wrongAlias = Engine("byedpi").apply { byeDpiLease = lease }
        assertThrows(IllegalArgumentException::class.java) { wrongAlias.open(identifier = "singbox") }
        assertTrue(wrongAlias.events.isEmpty())
        val fakeUpstream = Engine("byedpi").apply { byeDpiLease = lease }
        assertThrows(IllegalArgumentException::class.java) { fakeUpstream.open() }
        assertEquals(listOf("start", "session", "owner"), fakeUpstream.events)
        val engine = Engine("byedpi").apply { byeDpiLease = lease }
        val policy = ru.ozero.shared.routingui.RoutingConfig(privateDirect = false)
        engine.open(hosts = emptyList()).use { target ->
            assertTrue(target.supportsIpv6)
            val config = SingboxPolicyTunConfig.build(policy, target)
            val route = JSONObject(config).getJSONObject("route")
            val rules = route.getJSONArray("rules")
            val actual = (0 until rules.length()).map(rules::getJSONObject)
            val resolve = actual.single { it.optString("action") == "resolve" }
            assertEquals(SingboxPolicyTunConfig.ENGINE_DNS_TAG, resolve.getString("server"))
            assertTrue(actual.indexOf(resolve) < actual.indexOfFirst { it.optString("outbound") == "engine" })
            val parsed = SingboxPolicyTunConfig.parse(config, target)
            assertEquals(lease, parsed.linuxByeDpiLeaseId)
            assertTrue(parsed.upstreamHosts.isEmpty())
            assertTrue(parsed.ipv6Enabled)
        }
        assertEquals(listOf("start", "session", "owner"), engine.events)
        val v4 = Engine("byedpi").apply { byeDpiLease = lease }
        PolicyTunTargetProxy.start(v4, """{"args":"-X"}""", emptyList()).use { target ->
            assertFalse(target.supportsIpv6)
            assertFalse(SingboxPolicyTunConfig.parse(SingboxPolicyTunConfig.build(policy, target), target).ipv6Enabled)
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `marked ByeDPI group uses its own target while the default proxy keeps its precise upstream`() {
        val marked = Engine("byedpi").apply {
            byeDpiLease = "11111111-1111-4111-8111-111111111111"
            port = 24001
        }
        val config = ru.ozero.shared.routingui.RoutingConfig(
            privateDirect = false,
            groups = listOf(
                ru.ozero.shared.routingui.RoutingGroup(
                    "blocked", "Blocked", true, ru.ozero.shared.routingui.RoutingGroupAction.Block,
                    ru.ozero.shared.routingui.RoutingGroupSources(domains = listOf("blocked.example")),
                ),
                ru.ozero.shared.routingui.RoutingGroup(
                    "alternate", "Alternate", true, ru.ozero.shared.routingui.RoutingGroupAction.Auto,
                    ru.ozero.shared.routingui.RoutingGroupSources(domains = listOf("alternate.example")),
                ),
                ru.ozero.shared.routingui.RoutingGroup(
                    "marked", "Marked", true, ru.ozero.shared.routingui.RoutingGroupAction.engine("byedpi"),
                    ru.ozero.shared.routingui.RoutingGroupSources(domains = listOf("marked.example")),
                )
            ),
        )
        Engine("singbox").open().use { primary ->
            marked.open(hosts = emptyList()).use { target ->
                val targets = listOf(primary, target)
                val generated = SingboxPolicyTunConfig.build(config, primary, targets)
                val parsed = SingboxPolicyTunConfig.parse(generated, primary, targets)
                assertEquals(listOf("192.0.2.1"), parsed.upstreamHosts)
                assertEquals(marked.byeDpiLease, parsed.linuxByeDpiLeaseId)
                val root = JSONObject(generated)
                val rules = root.getJSONObject("route").getJSONArray("rules")
                val compiled = (0 until rules.length()).map(rules::getJSONObject)
                val group = compiled.single {
                    it.optString("action") == "route" && it.optJSONArray("domain")?.optString(0) == "marked.example"
                }
                assertTrue(group.getString("outbound") != "engine")
                val destination = root.getJSONArray("outbounds").let { outbounds ->
                    (0 until outbounds.length()).map(outbounds::getJSONObject).single {
                        it.optString("tag") == group.getString("outbound")
                    }
                }
                assertEquals(marked.port, destination.getInt("server_port"))
                assertEquals("engine", compiled.last().getString("outbound"))
                val resolve = compiled.single { it.optString("action") == "resolve" }
                assertEquals(listOf("marked.example"), resolve.getJSONArray("domain").toList())
                assertEquals(compiled.indexOf(group) - 1, compiled.indexOf(resolve))
                listOf("blocked.example", "alternate.example").forEach { domain ->
                    val prior = compiled.single { it.optJSONArray("domain")?.optString(0) == domain }
                    assertTrue(compiled.indexOf(prior) < compiled.indexOf(resolve))
                }
                // Admission rejects a forged resolve that has a broader/different predicate.
                resolve.put("domain", org.json.JSONArray().put("alternate.example"))
                assertThrows(IllegalArgumentException::class.java) {
                    SingboxPolicyTunConfig.parse(root.toString(), primary, targets)
                }
            }
        }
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
        var port = 24000
        var byeDpiLease: String? = null
        var operaSelected: String? = null
        var startError: Exception? = null
        var sessionError: Exception? = null
        var ownerError: Exception? = null

        fun open(identifier: String = id, hosts: List<String> = listOf("192.0.2.1")) =
            PolicyTunTargetProxy.start(this, "{}", hosts, identifier)

        override fun start(configJson: String): ProxyEngineSession {
            events += "start"
            startError?.let { throw it }
            return ProxyEngineSession(
                host, port, exit, linuxByeDpiLeaseId = byeDpiLease, operaSelectedUpstreamHost = operaSelected,
            ) {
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
