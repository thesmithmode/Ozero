package ru.ozero.enginesingbox

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.Upstream
import ru.ozero.singboxconfig.LocalProxySession
import ru.ozero.singboxconfig.PersistedProtocol
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.LocalProxyBean
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ManualProfileBoundaryTest {
    @Test
    fun `manual profiles reject each competing runtime configuration`() {
        val blob = KryoSerializer.serialize(testEnterpriseBean())
        val valid = EngineConfig.Singbox(blob, PersistedProtocol.ENTERPRISE_VPN.id, profileId = 12L)
        assertNotNull(valid.manualProfile(Upstream.None))
        val invalid = listOf(
            valid.copy(localSocksBridge = true),
            valid.copy(profileId = 0),
            valid.copy(profileId = -1),
            valid.copy(routingConfigJson = "{}"),
            valid.copy(chainBeanBlobs = listOf(blob)),
            valid.copy(chainProfileIds = listOf(1L)),
            valid.copy(missingChainProfileIds = setOf(1L)),
            valid.copy(autoSelectBeanBlobs = listOf(blob)),
            valid.copy(autoSelectProfileIds = listOf(1L)),
        )
        invalid.forEach { assertNull(it.manualProfile(Upstream.None), "accepted $it") }
        assertNull(valid.manualProfile(Upstream.Socks5("127.0.0.1", 1080)))
    }

    @Test
    fun `local proxy refuses invalid or inconsistent listener before publishing bridge`() = runTest {
        val bean = LocalProxyBean().apply { protocol = "tor" }
        for ((reported, actual, ready) in listOf(
            Triple(0, 0, true), Triple(65536, 65536, true),
            Triple(9150, 9151, true), Triple(9150, 9150, false),
        )) {
            val local = mockk<LocalProxySession>()
            coEvery { local.start(bean) } returns reported
            every { local.port } returns actual
            every { local.isReady() } returns ready
            assertFailsWith<IllegalStateException> { LocalProxyProfileSession(bean, local).start(14000) }
        }
    }

    @Test
    fun `route check fails when local proxy dies before or during verification`() = runTest {
        val bean = LocalProxyBean().apply { protocol = "tor" }
        val local = mockk<LocalProxySession>()
        every { local.isReady() } returns false
        val session = LocalProxyProfileSession(bean, local)
        val fallback = SingboxRoutedProbe { error("fallback must not be used") }
        assertIs<RoutedProbeResult.Failure>(session.probe(14000, fallback))
        coVerify(exactly = 0) { local.verifyRoute(any()) }
        every { local.isReady() } returnsMany listOf(true, false)
        coEvery { local.verifyRoute(14000) } returns true
        assertIs<RoutedProbeResult.Failure>(session.probe(14000, fallback))
        coVerify(exactly = 1) { local.verifyRoute(14000) }
    }

    @Test
    fun `monitor stops immediately for an unavailable proxy and rechecks Tor after a successful probe`() = runTest {
        var now = 0L
        val bean = LocalProxyBean().apply { protocol = "tor" }
        val local = mockk<LocalProxySession>()
        coEvery { local.start(bean) } returns 9150
        every { local.port } returns 9150
        every { local.isReady() } returns true
        coEvery { local.verifyRoute(14000) } returns true
        val session = LocalProxyProfileSession(bean, local, nanoTime = { now })
        session.start(14000)
        now = TimeUnit.SECONDS.toNanos(50)
        assertIs<RoutedProbeResult.Success>(session.probe(14000, SingboxRoutedProbe { error("fallback") }))
        now = TimeUnit.SECONDS.toNanos(109)
        assertTrue(session.monitor(14000))
        coVerify(exactly = 1) { local.verifyRoute(14000) }
        now = TimeUnit.SECONDS.toNanos(110)
        assertTrue(session.monitor(14000))
        coVerify(exactly = 2) { local.verifyRoute(14000) }
        every { local.isReady() } returns false
        assertFalse(session.monitor(14000))
        coVerify(exactly = 2) { local.verifyRoute(14000) }
    }

    @Test
    fun `psiphon monitor checks listener without the Tor periodic route probe`() = runTest {
        var now = 0L
        val bean = LocalProxyBean().apply { protocol = "psiphon" }
        val local = mockk<LocalProxySession>()
        coEvery { local.start(bean) } returns 9150
        every { local.port } returns 9150
        every { local.isReady() } returns true
        val session = LocalProxyProfileSession(bean, local, nanoTime = { now })
        session.start(14000)
        now = TimeUnit.MINUTES.toNanos(5)
        assertTrue(session.monitor(14000))
        coVerify(exactly = 0) { local.verifyRoute(any()) }
    }

    @Test
    fun `SOCKS authentication rejects truncated and malformed replies without downgrade`() {
        for (response in listOf(
            byteArrayOf(), byteArrayOf(4, 2), byteArrayOf(5),
            byteArrayOf(5, 2), byteArrayOf(5, 2, 2, 0), byteArrayOf(5, 2, 1),
        )) {
            val output = ByteArrayOutputStream()
            assertFalse(authenticateEndpointSocks(response.inputStream(), output, "user", "secret"))
        }
    }

    @Test
    fun `enterprise route is unavailable before start or after stop`() = runTest {
        val config = EngineConfig.Singbox(byteArrayOf(), PersistedProtocol.ENTERPRISE_VPN.id, profileId = 12L)
        val session = EnterpriseVpnSession(testEnterpriseBean(), config, File("unused"))
        val route = SingboxRoutedProbe { error("unavailable session must not probe") }
        val before = assertIs<RoutedProbeResult.Failure>(session.probe(14000, route))
        assertEquals(RoutedProbeResult.Reason.SOCKS_NOT_READY, before.reason)
        session.stop()
        val after = assertIs<RoutedProbeResult.Failure>(session.probe(14000, route))
        assertEquals(RoutedProbeResult.Reason.SOCKS_NOT_READY, after.reason)
    }

    @Test
    fun `enterprise startup rejects a child that exited despite listener readiness`() = runTest {
        val process = mockk<Process>()
        every { process.outputStream } returns ByteArrayOutputStream()
        every { process.inputStream } returns byteArrayOf().inputStream()
        every { process.exitValue() } returns 1
        val config = EngineConfig.Singbox(
            byteArrayOf(), PersistedProtocol.ENTERPRISE_VPN.id, profileId = 12L, proxyMode = true,
        )
        val session = EnterpriseVpnSession(
            testEnterpriseBean(), config, File("unused"),
            launch = { process }, awaitListener = { _, _, _ -> true },
        )
        assertFailsWith<IllegalStateException> { session.start(14000) }
        assertFalse(session.isReady())
        session.stop()
        verify(exactly = 0) { process.destroy() }
    }

    @Test
    fun `enterprise uses configured external route when no internal check is specified`() = runTest {
        var alive = true
        val process = mockk<Process>()
        every { process.outputStream } returns ByteArrayOutputStream()
        every { process.inputStream } returns byteArrayOf().inputStream()
        every { process.exitValue() } answers { if (alive) throw IllegalThreadStateException() else 0 }
        every { process.destroy() } answers { alive = false }
        val config = EngineConfig.Singbox(
            byteArrayOf(), PersistedProtocol.ENTERPRISE_VPN.id, profileId = 12L, proxyMode = true,
        )
        val session = EnterpriseVpnSession(
            testEnterpriseBean(), config, File("unused"),
            launch = { process }, awaitListener = { _, _, _ -> true },
            internalProbe = { error("unexpected internal route") },
        )
        session.start(14000)
        var checkedPort = 0
        val result = session.probe(
            14000,
            SingboxRoutedProbe {
                checkedPort = it
                23L
            },
        )
        assertIs<RoutedProbeResult.Success>(result)
        assertEquals(14000, checkedPort)
        session.stop()
        verify(exactly = 1) { process.destroy() }
    }

    @Test
    fun `Tor monitor reports failure when listener dies after a successful route check`() = runTest {
        var now = 0L
        val bean = LocalProxyBean().apply { protocol = "tor" }
        val local = mockk<LocalProxySession>()
        coEvery { local.start(bean) } returns 9150
        every { local.port } returns 9150
        every { local.isReady() } returns true
        coEvery { local.verifyRoute(14000) } returns true
        val session = LocalProxyProfileSession(bean, local, nanoTime = { now })
        session.start(14000)
        now = TimeUnit.SECONDS.toNanos(60)
        every { local.isReady() } returnsMany listOf(true, false)
        assertFalse(session.monitor(14000))
        coVerify(exactly = 1) { local.verifyRoute(14000) }
    }
}
