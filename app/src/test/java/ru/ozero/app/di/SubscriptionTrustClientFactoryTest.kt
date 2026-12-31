package ru.ozero.app.di

import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.jupiter.api.Test
import ru.ozero.commonvpn.TunnelController
import ru.ozero.commonvpn.TunnelState
import ru.ozero.enginescore.EngineId
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertNotNull
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.assertSame

class SubscriptionTrustClientFactoryTest {
    @Test
    fun `direct subscription clients do not silently try another address`() {
        assertFalse(SubscriptionTrustClientFactory.createSystem().retryOnConnectionFailure)
        assertFalse(SubscriptionTrustClientFactory.createInsecure().retryOnConnectionFailure)
    }

    @Test
    fun `system trust store keeps system CAs and drops user CAs`() {
        val cert = CertificateFactory.getInstance("X.509").generateCertificate(
            Base64.getDecoder().decode(CERT_DER_B64).inputStream(),
        )
        val source = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        source.setCertificateEntry("system:0", cert)
        source.setCertificateEntry("user:0", cert)

        val systemOnly = SubscriptionTrustClientFactory.systemOnlyCaKeyStore(source)

        assertEquals(cert, systemOnly.getCertificate("system:0"))
        assertNull(systemOnly.getCertificate("user:0"))
        assertEquals(listOf("system:0"), systemOnly.aliases().toList())
    }

    @Test
    fun `active proxy clones trust settings and uses only loopback SOCKS`() {
        val controller = connectedController(1080)
        val original = OkHttpClient()

        val retry = assertNotNull(SubscriptionTrustClientFactory.proxySession(controller)(original))

        assertEquals(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", 1080)), retry.proxy)
        assertSame(original.sslSocketFactory, retry.sslSocketFactory)
        assertSame(original.hostnameVerifier, retry.hostnameVerifier)
        assertEquals(original.callTimeoutMillis, retry.callTimeoutMillis)
        assertEquals(original.followSslRedirects, retry.followSslRedirects)
        assertFalse(retry.retryOnConnectionFailure)
    }

    @Test
    fun `fallback preserves explicitly disabled SSL redirects`() {
        val original = OkHttpClient.Builder().followSslRedirects(false).build()
        val retry = assertNotNull(SubscriptionTrustClientFactory.proxySession(connectedController(1080))(original))
        assertFalse(retry.followSslRedirects)
    }

    @Test
    fun `no proxy during idle or direct TUN or invalid port`() {
        val client = OkHttpClient()
        assertNull(SubscriptionTrustClientFactory.proxySession(TunnelController())(client))
        for (port in listOf(-1, 0, 65536)) {
            assertNull(SubscriptionTrustClientFactory.proxySession(connectedController(port))(client))
        }
    }

    @Test
    fun `no proxy during switching or kill switch or disconnect`() {
        val client = OkHttpClient()
        val switching = connectedController(1080)
        switching.onSwitchingStarted(EngineId.BYEDPI, EngineId.WARP)
        assertNull(SubscriptionTrustClientFactory.proxySession(switching)(client))
        val killed = connectedController(1080)
        killed.onKillswitchEngaged(EngineId.BYEDPI, "test")
        assertNull(SubscriptionTrustClientFactory.proxySession(killed)(client))
        killed.onProbing()
        killed.onConnecting(EngineId.BYEDPI)
        killed.onEngineStarted(EngineId.BYEDPI, 1080)
        assertEquals(TunnelState.Connected(EngineId.BYEDPI, 1080), killed.state.value)
        assertEquals(true, killed.killswitchActive.value)
        assertNull(SubscriptionTrustClientFactory.proxySession(killed)(client))
        killed.onKillswitchReleased()
        assertNotNull(SubscriptionTrustClientFactory.proxySession(killed)(client))
        val disconnecting = connectedController(1080)
        disconnecting.onDisconnecting()
        assertNull(SubscriptionTrustClientFactory.proxySession(disconnecting)(client))
    }

    @Test
    fun `a failed direct download cannot switch to a different session on the same port`() {
        val controller = connectedController(1080)
        val session = SubscriptionTrustClientFactory.proxySession(controller)
        controller.onDisconnecting()
        controller.reset()
        controller.onProbing()
        controller.onConnecting(EngineId.BYEDPI)
        controller.onEngineStarted(EngineId.BYEDPI, 1080)
        val client = OkHttpClient()
        assertNull(session(client))
        assertNotNull(SubscriptionTrustClientFactory.proxySession(controller)(client))
    }

    @Test
    fun `stale fallback client is cancelled even when the same engine and port reconnect`() {
        val controller = connectedController(1080)
        val retry = assertNotNull(SubscriptionTrustClientFactory.proxySession(controller)(OkHttpClient()))
        controller.onDisconnecting()
        controller.reset()
        controller.onProbing()
        controller.onConnecting(EngineId.BYEDPI)
        controller.onEngineStarted(EngineId.BYEDPI, 1080)

        val call = retry.newCall(Request.Builder().url("https://example.invalid/sub").build())
        assertFailsWith<IOException> { call.execute().close() }
        assertTrue(call.isCanceled())
        assertNotNull(SubscriptionTrustClientFactory.proxySession(controller)(OkHttpClient()))
    }

    @Test
    fun `switching cancels registered call before connection and completed call is not cancelled`() {
        val controller = connectedController(1080)
        val retry = assertNotNull(SubscriptionTrustClientFactory.proxySession(controller)(OkHttpClient()))
        val request = Request.Builder().url("https://example.invalid/sub").build()
        val completed = retry.newCall(request)
        val completedListener = retry.eventListenerFactory.create(completed)
        completedListener.callStart(completed)
        completedListener.callEnd(completed)
        val active = retry.newCall(request)
        val listener = retry.eventListenerFactory.create(active)
        listener.callStart(active)
        assertFalse(active.isCanceled())

        controller.onSwitchingStarted(EngineId.BYEDPI, EngineId.WARP)

        assertTrue(active.isCanceled())
        assertFalse(completed.isCanceled())
        listener.callFailed(active, IOException("fixture"))
        assertNull(SubscriptionTrustClientFactory.proxySession(controller)(OkHttpClient()))
    }

    private fun connectedController(port: Int): TunnelController = TunnelController().apply {
        onProbing()
        onConnecting(EngineId.BYEDPI)
        onEngineStarted(EngineId.BYEDPI, port)
    }

    private companion object {
        const val CERT_DER_B64 =
            "MIIDGTCCAgGgAwIBAgIUQzIDZJaxUA5Sb6thb1W5ueuZB6kwDQYJKoZIhvcNAQEL" +
                "BQAwHDEaMBgGA1UEAwwRb3plcm8tc3lzdGVtLXRlc3QwHhcNMjYxMDA0MTMyMTM3" +
                "WhcNMzYxMDAxMTMyMTM3WjAcMRowGAYDVQQDDBFvemVyby1zeXN0ZW0tdGVzdDCC" +
                "ASIwDQYJKoZIhvcNAQEBBQADggEPADCCAQoCggEBALaoJv9UtFIa4DLW6uIrfHme" +
                "UT4nfFBDTZIex7SWWfueF2QrxrWVX56bFU+vyIYVgcn25zfWZn4/ZowB3kRD6sl" +
                "FjP6Y70CIOpo81SgwnZekp3KaNVmLLu74uu1nm5zyvYua8ZS/5ttR4NBN5fg/40M" +
                "Z59ljAniHQRiSuVPz0ZXztg/Tc+gG80XI623lRXf1SJJq80y9aD2pnhT34bzkc2" +
                "aHO5wL5OZ8QUfCaWyi369JhrzUD1h7TdDptBlsCfSeUS2iWz9K4psVQuZKKpTRfP" +
                "V/Da6w1c7JuNTofh9h32rOwkAvHokJArOVRGVMyvEcWDgpchahNEJRnqFNiwJKd/" +
                "ECAwEAAaNTMFEwHQYDVR0OBBYEFO9wlCV2ES8UHCz6DMgQ+sEvTxf4MB8GA1UdIw" +
                "QYMBaAFO9wlCV2ES8UHCz6DMgQ+sEvTxf4MA8GA1UdEwEB/wQFMAMBAf8wDQYJKo" +
                "ZIhvcNAQELBQADggEBAEDpR4VNdXAd+kYfFGU7LZRH/5ZTQqnXcEpXlKTawVxBv" +
                "gfmEhcy1Y5IUSFFqDlILrUVUlODF7dOccQtQJtvfugao9jPlOBQ6VMZ/Z0KVsKNG" +
                "uKQZiEYbcxPB56aCSTGrRBWMBn0eC79B1Gs1ETstmqce+UWOkiP/Pzkqvvqpbi5F" +
                "3WMO1DsecYLCk90sDPDegRcucUS+66Czkuau1vOC15oQ052ZwU1fEs9PnozedBE0" +
                "QZXya79PBvCjUn4TgINLJG7ECA4bTOb6kPQOopR8JWsfp2VGKzGfZmsQPOycCiow" +
                "i0d7vqT4Azo5XW9rTQwhygNXPkwql2t4Dr0HrjBrgI="
    }
}
