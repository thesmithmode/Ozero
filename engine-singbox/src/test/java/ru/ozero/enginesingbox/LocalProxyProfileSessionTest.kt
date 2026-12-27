package ru.ozero.enginesingbox

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.Upstream
import ru.ozero.singboxconfig.LocalProxySession
import ru.ozero.singboxconfig.PersistedProtocol
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.LocalProxyBean
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class LocalProxyProfileSessionTest {
    @Test
    fun `Tor profiles require proxy mode without upstream or chain`() {
        val bean = assertNotNull(LocalProxyBean.fromJson("""{"type":"tor","port":9050}"""))
        val config = EngineConfig.Singbox(
            KryoSerializer.serialize(bean), PersistedProtocol.LOCAL_PROXY.id, profileId = 7L,
        )
        assertNull(config.manualProfile(Upstream.None))
        val proxy = config.copy(proxyMode = true)
        assertIs<LocalProxyBean>(proxy.manualProfile(Upstream.None))
        assertNull(proxy.manualProfile(Upstream.Socks5("127.0.0.1", 9150)))
        assertNull(proxy.copy(chainProfileIds = listOf(9L)).manualProfile(Upstream.None))
    }

    @Test
    fun `each route check must confirm the exit through the outer listener with no fallback`() = runTest {
        for (protocolName in listOf("tor", "psiphon")) {
            val bean = LocalProxyBean().apply { protocol = protocolName }
            val local = mockk<LocalProxySession>()
            coEvery { local.start(bean) } returns 9150
            every { local.port } returns 9150
            every { local.isReady() } returns true
            coEvery { local.verifyRoute(14000) } returnsMany listOf(true, false)
            coEvery { local.stop() } returns Unit
            val session = LocalProxyProfileSession(bean, local)
            val bridge = JSONObject(session.start(14000))
            assertEquals(9150, bridge.getJSONArray("outbounds").getJSONObject(0).getInt("server_port"))
            val ordinaryProbe = SingboxRoutedProbe { error("must use the session-specific route check") }
            assertIs<RoutedProbeResult.Success>(session.probe(14000, ordinaryProbe))
            assertIs<RoutedProbeResult.Failure>(session.probe(14000, ordinaryProbe))
            session.stop()
            coVerify(exactly = 1) { local.stop() }
        }
    }

    @Test
    fun `Tor monitor checks the listener frequently and the route at a bounded interval`() = runTest {
        var now = 0L
        val bean = LocalProxyBean().apply { protocol = "tor" }
        val local = mockk<LocalProxySession>()
        coEvery { local.start(bean) } returns 9150
        every { local.port } returns 9150
        every { local.isReady() } returns true
        coEvery { local.verifyRoute(14000) } returnsMany listOf(true, false)
        val session = LocalProxyProfileSession(bean, local, nanoTime = { now })
        session.start(14000)
        assertTrue(session.monitor(14000))
        now = java.util.concurrent.TimeUnit.SECONDS.toNanos(59)
        assertTrue(session.monitor(14000))
        coVerify(exactly = 0) { local.verifyRoute(any()) }
        now = java.util.concurrent.TimeUnit.SECONDS.toNanos(60)
        assertTrue(session.monitor(14000))
        now = java.util.concurrent.TimeUnit.SECONDS.toNanos(120)
        assertFalse(session.monitor(14000))
        coVerify(exactly = 2) { local.verifyRoute(14000) }
    }

    @Test
    fun `a local proxy may never point its bridge at itself`() = runTest {
        val bean = LocalProxyBean().apply { protocol = "tor" }
        val local = mockk<LocalProxySession>()
        coEvery { local.start(bean) } returns 14000
        every { local.port } returns 14000
        every { local.isReady() } returns true
        assertFailsWith<IllegalStateException> { LocalProxyProfileSession(bean, local).start(14000) }
    }
}
