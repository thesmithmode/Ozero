package ru.ozero.desktop.live

import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URI
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.HttpsURLConnection
import kotlin.test.assertTrue
import org.json.JSONObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import ru.ozero.desktop.vpn.core.DesktopProxyEngineFactory
import ru.ozero.desktop.vpn.core.ProxyEngineSession

/**
 * Live end-to-end checks of the bundled proxy engines against their real public services.
 * They need staged native runtimes and Internet access, so they run only with OZERO_LIVE_ENGINE_TESTS=1.
 */
@EnabledIfEnvironmentVariable(named = "OZERO_LIVE_ENGINE_TESTS", matches = "1")
class DesktopProxyEnginesLiveTest {
    // Hostname is sent to the proxy unresolved (SOCKS5 domain), as sing-box does for TUN traffic.
    private fun traceThrough(session: ProxyEngineSession): String {
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress(session.host, session.port))
        Socket(proxy).use { raw ->
            raw.soTimeout = 20_000
            raw.connect(InetSocketAddress.createUnresolved(TRACE_HOST, 443), 20_000)
            val tls = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                .createSocket(raw, TRACE_HOST, 443, false) as SSLSocket
            tls.use {
                it.outputStream.write(
                    "GET /cdn-cgi/trace HTTP/1.1\r\nHost: $TRACE_HOST\r\nConnection: close\r\n\r\n".toByteArray(),
                )
                it.outputStream.flush()
                return it.inputStream.readBytes().decodeToString()
            }
        }
    }

    private fun directIp(): String {
        val connection = URI("https://$TRACE_HOST/cdn-cgi/trace").toURL().openConnection() as HttpsURLConnection
        return connection.inputStream.use { it.readBytes().decodeToString() }.lineSequence()
            .first { it.startsWith("ip=") }
    }

    private companion object {
        const val TRACE_HOST = "www.cloudflare.com"
    }

    @Test
    @Timeout(120)
    fun `opera proxy carries HTTPS traffic through its local SOCKS endpoint`() {
        val engine = DesktopProxyEngineFactory.create(DesktopProxyEngineFactory.OPERA_ID)
        try {
            val session = engine.start(JSONObject().put("region", "EU").put("selection", "FASTEST").toString())
            try {
                val trace = traceThrough(session)
                println(
                    "OPERA trace: " +
                        trace.lineSequence().filter { it.startsWith("loc=") || it.startsWith("warp=") }.toList()
                )
                assertTrue(trace.contains("ip="))
                assertTrue(
                    trace.lineSequence().first {
                        it.startsWith("ip=")
                    } != directIp(),
                    "Opera must change egress IP"
                )
            } finally {
                session.close()
            }
        } finally {
            (engine as AutoCloseable).close()
        }
    }

    @Test
    @Timeout(180)
    fun `masque registers a Cloudflare profile and carries HTTPS traffic`() {
        val profile = DesktopProxyEngineFactory.registerMasque(acceptedTerms = true)
        val engine = DesktopProxyEngineFactory.create(DesktopProxyEngineFactory.MASQUE_ID)
        try {
            val session = engine.start(
                JSONObject()
                    .put("profileJson", profile.exportJson())
                    .put("transport", "AUTO")
                    .put("ipv6Enabled", false)
                    .toString(),
            )
            try {
                val trace = traceThrough(session)
                println("MASQUE trace: " + trace.lineSequence().filter { it.startsWith("warp=") }.toList())
                assertTrue(trace.contains("warp=on") || trace.contains("warp=plus"), "MASQUE egress must be WARP")
            } finally {
                session.close()
            }
        } finally {
            (engine as AutoCloseable).close()
        }
    }

}
