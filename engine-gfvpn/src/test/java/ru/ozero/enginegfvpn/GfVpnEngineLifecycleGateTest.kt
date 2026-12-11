package ru.ozero.enginegfvpn

import android.content.Context
import android.content.ContextWrapper
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.ExitNodeStrategy
import ru.ozero.enginescore.ProbeResult
import ru.ozero.enginescore.TunAttachResult
import ru.ozero.enginescore.Upstream

class GfVpnEngineLifecycleGateTest {
    @Test
    fun `standalone engine rejects other configs and upstream before touching SDK`() = runBlocking {
        val engine = GfVpnEngine(TestContext())

        val configFailure = engine.start(EngineConfig.Warp, Upstream.None)
        val upstreamFailure = engine.start(EngineConfig.GfVpn, Upstream.Socks5("127.0.0.1", 1080))

        assertEquals("gfVPN requires standalone VPN mode", (configFailure as ru.ozero.enginescore.StartResult.Failure).reason)
        assertEquals("gfVPN requires standalone VPN mode", (upstreamFailure as ru.ozero.enginescore.StartResult.Failure).reason)
        assertNull(engine.buildProxyConfig(null))
        assertEquals(8500, engine.tunSpec().mtu)
    }

    @Test
    fun `operations that require a started runtime fail closed`() = runBlocking {
        val engine = GfVpnEngine(TestContext())

        assertInstanceOf(ProbeResult.Failure::class.java, engine.probe())
        assertEquals(TunAttachResult.Failure("gfVPN not started"), engine.attachTun(-1))
        assertEquals(EnginePlugin.ReadyResult.Timeout("gfVPN not started"), engine.awaitReady())
        assertEquals(ExitNodeStrategy.Unavailable("gfVPN session unavailable"), engine.exitNodeStrategy(0))
        assertTrue(engine.stats().value.bytesIn == 0L && engine.stats().value.bytesOut == 0L)

        engine.stop()
        assertEquals(ProbeResult.Failure("gfVPN not started"), engine.probe())
    }

    private class TestContext : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this

        override fun <T : Any?> getSystemService(serviceClass: Class<T>): T? = null
    }
}
