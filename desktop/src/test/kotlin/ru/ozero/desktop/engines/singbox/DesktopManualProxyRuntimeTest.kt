package ru.ozero.desktop.engines.singbox

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopSingboxShareLinkImporter
import ru.ozero.desktop.vpn.core.DesktopLocalProxyRuntime
import ru.ozero.desktop.vpn.core.DesktopLoopbackOnlyProxyEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.singboxconfig.LocalProxySession
import ru.ozero.singboxfmt.LocalProxyBean

internal class DesktopManualProxyRuntimeTest {
    private val profile get() = DesktopSingboxShareLinkImporter.parse("""{"type":"tor","port":9050}""")
        .profiles.single().profile

    @Test
    fun `tor loopback bridge is accepted by desktop inspector`() {
        val config = ru.ozero.singboxconfig.ConfigBuilder.buildLocalProxyConfig(10818, 9050)
        val parsed = SingboxDesktopProfile.parse(config)
        assertEquals(listOf("127.0.0.1"), parsed.upstreamHosts)
        assertEquals(10818, parsed.socksPort)
        assertFalse(parsed.manualOnly)
    }

    @Test
    fun `tor connects only through a verified loopback proxy without system route exclusions`() {
        val fixture = Fixture()
        val runtime = fixture.runtime()
        val stored = SingboxDesktopProfile.parse(profile.sourceJson)
        assertTrue(stored.isLocalProxy)
        assertTrue(stored.upstreamHosts.isEmpty())
        assertEquals(10818, runtime.start(stored))
        assertTrue(runtime.isAlive())
        assertEquals(listOf("verify 9050", "bridge", "verify 10818"), fixture.events)
        fixture.active = false
        assertFalse(runtime.isAlive())
        runtime.close()
        runtime.close()
        assertEquals(listOf("close bridge", "stop"), fixture.events.takeLast(2))
        assertEquals(5, fixture.events.size)
    }

    @Test
    fun `an unverified upstream cannot open a bridge or fall back to direct`() {
        val fixture = Fixture(failedPort = 9050)
        val runtime = fixture.runtime()
        assertThrows(IllegalStateException::class.java) { runtime.start(profile) }
        assertEquals(listOf("verify 9050", "stop"), fixture.events)
        assertFalse(runtime.isAlive())
    }

    @Test
    fun `failed routed verification tears down both legs in reverse order`() {
        val fixture = Fixture(failedPort = 10818)
        val runtime = fixture.runtime()
        assertThrows(IllegalStateException::class.java) { runtime.start(profile) }
        assertEquals(listOf("verify 9050", "bridge", "verify 10818", "close bridge", "stop"), fixture.events)
        assertFalse(runtime.isAlive())
    }

    @Test
    fun `route recheck withdraws proxy after verification fails`() {
        val fixture = Fixture()
        val runtime = fixture.runtime()
        runtime.start(profile)
        assertTrue(runtime.recheck())
        fixture.failedPort = 10818
        assertFalse(runtime.recheck())
        assertFalse(runtime.isAlive())
        fixture.failedPort = null
        assertTrue(runtime.recheck())
        assertTrue(runtime.isAlive())
        runtime.close()
    }

    @Test
    fun `failed bridge close still stops upstream and can be retried`() {
        val fixture = Fixture()
        val runtime = fixture.runtime()
        runtime.start(profile)
        fixture.failBridgeClose = true
        assertThrows(IllegalStateException::class.java) { runtime.close() }
        assertEquals(listOf("close bridge", "stop"), fixture.events.takeLast(2))
        fixture.failBridgeClose = false
        runtime.close()
        assertEquals(1, fixture.events.count { it == "stop" })
        assertEquals(2, fixture.events.count { it == "close bridge" })
    }

    private class Fixture(var failedPort: Int? = null) : LocalProxySession, DesktopLoopbackOnlyProxyEngine {
        override val id = "singbox"
        override val port = 9050
        val events = mutableListOf<String>()
        var active = true
        var failBridgeClose = false
        fun runtime() = DesktopManualProxyRuntime(
            createSession = { this },
            startBridge = { config -> DesktopLocalProxyRuntime.start(this, config) },
        )

        override suspend fun start(bean: LocalProxyBean): Int {
            assertEquals("tor", bean.protocol)
            return port
        }

        override fun start(configJson: String): ProxyEngineSession {
            val root = JSONObject(configJson)
            val inbound = root.getJSONArray("inbounds").getJSONObject(0)
            assertEquals("127.0.0.1", inbound.getString("listen"))
            assertEquals(10818, inbound.getInt("listen_port"))
            val outbound = root.getJSONArray("outbounds").getJSONObject(0)
            assertEquals("127.0.0.1", outbound.getString("server"))
            assertEquals(port, outbound.getInt("server_port"))
            events.add("bridge")
            return ProxyEngineSession("127.0.0.1", 10818) {
                events.add("close bridge")
                check(!failBridgeClose)
            }
        }

        override suspend fun verifyRoute(socksPort: Int): Boolean {
            events.add("verify " + socksPort)
            return socksPort != failedPort
        }

        override suspend fun stop() {
            active = false
            events.add("stop")
        }

        override fun isReady() = active
    }
}

internal class DesktopManualProxyIntegrationTest {
    @org.junit.jupiter.api.io.TempDir lateinit var root: java.io.File

    @Test
    fun `cancelling owner while psiphon waits stops its child and returns promptly`() {
        val child = WaitingChild().apply { blockDestroy = java.util.concurrent.CountDownLatch(1) }
        val unrelated = WaitingChild()
        val session = ru.ozero.singboxconfig.PsiphonSession(
            stage = {
                val directory = root.resolve("owned").apply { check(mkdir()) }
                ru.ozero.singboxconfig.PsiphonWorkspace(directory, directory.resolve("helper"))
            },
            verify = { true },
            launch = { child },
        )
        val runtime = DesktopManualProxyRuntime(createSession = { session })
        val owner = ru.ozero.desktop.DesktopManualProxyOwner { runtime }
        val entry = "ab".repeat(16)
        val profile = DesktopSingboxShareLinkImporter.parse(
            """{"type":"psiphon","PropagationChannelId":"channel","SponsorId":"sponsor","TargetServerEntry":"$entry"}""",
        ).profiles.single().profile
        val result = java.util.concurrent.atomic.AtomicReference<Result<Boolean>>()
        val worker = Thread { result.set(runCatching { owner.start(profile) }) }
        worker.start()
        try {
            assertTrue(child.written.await(3, java.util.concurrent.TimeUnit.SECONDS))
            val cancelled = java.util.concurrent.atomic.AtomicReference<Boolean>()
            val cancelling = Thread { cancelled.set(owner.cancelStart()) }
            cancelling.start()
            assertTrue(child.destroyEntered.await(3, java.util.concurrent.TimeUnit.SECONDS))
            cancelling.join(1000)
            assertFalse(cancelling.isAlive)
            assertEquals(true, cancelled.get())
            child.blockDestroy?.countDown()
            worker.join(3000)
            assertFalse(worker.isAlive)
            assertEquals(false, result.get().getOrThrow())
            assertFalse(child.running)
            assertTrue(unrelated.running)
            assertFalse(root.resolve("owned").exists())
            assertEquals(ru.ozero.desktop.vpn.core.DesktopVpnController.State.STOPPED, owner.snapshot().state)
        } finally {
            child.blockDestroy?.countDown()
            child.destroy()
            worker.join(3000)
        }
    }

    @Test
    fun `failed stale probe can be followed by successful probe on current network`() {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val retryEntered = java.util.concurrent.CountDownLatch(1)
        val retryRelease = java.util.concurrent.CountDownLatch(1)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val session = object : LocalProxySession {
            override val port = 9050
            override suspend fun start(bean: LocalProxyBean) = port
            override fun isReady() = true
            override suspend fun stop() = Unit
            override suspend fun verifyRoute(socksPort: Int): Boolean {
                val call = calls.incrementAndGet()
                if (call == 3) {
                    entered.countDown()
                    check(release.await(3, java.util.concurrent.TimeUnit.SECONDS))
                    return false
                }
                if (call == 4) {
                    retryEntered.countDown()
                    check(retryRelease.await(3, java.util.concurrent.TimeUnit.SECONDS))
                }
                return true
            }
        }
        val engine = object : DesktopLoopbackOnlyProxyEngine {
            override val id = "singbox"
            override fun start(configJson: String) = ProxyEngineSession("127.0.0.1", 10818) {}
        }
        val runtime = DesktopManualProxyRuntime({ session }) { DesktopLocalProxyRuntime.start(engine, it) }
        val owner = ru.ozero.desktop.DesktopManualProxyOwner { runtime }
        val profile = DesktopSingboxShareLinkImporter.parse("""{"type":"tor","port":9050}""").profiles.single().profile
        assertTrue(owner.start(profile))
        val result = java.util.concurrent.atomic.AtomicReference<Boolean>()
        val worker = Thread { result.set(owner.recheck()) }
        worker.start()
        try {
            assertTrue(entered.await(3, java.util.concurrent.TimeUnit.SECONDS))
            owner.networkChanged()
            release.countDown()
            assertTrue(retryEntered.await(3, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(ru.ozero.desktop.vpn.core.DesktopVpnController.State.ACTIVE_UNVERIFIED, owner.snapshot().state)
            assertEquals(null, owner.snapshot().endpoint)
            assertEquals(4, calls.get())
            retryRelease.countDown()
            worker.join(3000)
            assertFalse(worker.isAlive)
            assertEquals(true, result.get())
            assertEquals(ru.ozero.desktop.vpn.core.DesktopVpnController.State.VERIFIED, owner.snapshot().state)
            assertEquals(10818, owner.snapshot().endpoint?.port)
            assertEquals(4, calls.get())
            assertTrue(owner.recheck())
            assertEquals(10818, owner.snapshot().endpoint?.port)
            assertEquals(5, calls.get())
        } finally {
            release.countDown()
            retryRelease.countDown()
            worker.join(3000)
            owner.stop()
        }
    }

    private class WaitingChild : Process() {
        val written = java.util.concurrent.CountDownLatch(1)

        @Volatile
        var running = true
        var blockDestroy: java.util.concurrent.CountDownLatch? = null
        val destroyEntered = java.util.concurrent.CountDownLatch(1)
        private val output = object : java.io.ByteArrayOutputStream() {
            override fun flush() {
                written.countDown()
            }
        }
        override fun getOutputStream() = output
        override fun getInputStream() = java.io.ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream() = java.io.ByteArrayInputStream(byteArrayOf())
        override fun waitFor() = exitValue()
        override fun exitValue(): Int = if (running) throw IllegalThreadStateException() else 0
        override fun destroy() {
            destroyEntered.countDown()
            check(blockDestroy?.await(3, java.util.concurrent.TimeUnit.SECONDS) != false)
            running = false
        }
        override fun destroyForcibly(): Process {
            destroy()
            return this
        }
    }
}
