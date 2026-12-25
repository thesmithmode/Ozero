package ru.ozero.desktop.engines.byedpi

import java.io.DataInputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.ExtendedSSLSession
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.enginesingbox.RoutedProbeCancellation

internal class DesktopByeDpiSiteProbeTlsTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `numeric SOCKS destination keeps actual SNI and rejects mismatched TLS certificate`() {
        val tls = createTls()
        val executor = Executors.newSingleThreadExecutor()
        val deadlines = Executors.newSingleThreadScheduledExecutor()
        try {
            ServerSocket(0, 4, LOOPBACK).use { listener ->
                listener.soTimeout = 5000
                val validPeer = executor.submit<String> { serve(listener, tls.first, expectedSuccess = true) }
                val probe = DesktopByeDpiSiteProbe(deadlines, tls.second.socketFactory)
                val good = probe.check("probe.example", TARGET, listener.localPort, 5000, RoutedProbeCancellation())
                assertEquals(206, good.status)
                assertTrue(good.successful)
                assertEquals("probe.example", validPeer.get(5, TimeUnit.SECONDS))

                val invalidPeer = executor.submit<String> { serve(listener, tls.first, expectedSuccess = false) }
                val wrong = probe.check("other.example", TARGET, listener.localPort, 5000, RoutedProbeCancellation())
                assertEquals(DesktopByeDpiProbeFailure.TLS, wrong.failure)
                assertEquals("rejected", invalidPeer.get(5, TimeUnit.SECONDS))
            }
        } finally {
            executor.shutdownNow()
            deadlines.shutdownNow()
        }
    }

    private fun serve(listener: ServerSocket, context: SSLContext, expectedSuccess: Boolean): String =
        listener.accept().use { client ->
            client.soTimeout = 5000
            val input = DataInputStream(client.getInputStream())
            val output = client.getOutputStream()
            assertArrayEquals(byteArrayOf(5, 1, 0), ByteArray(3).also(input::readFully))
            output.write(byteArrayOf(5, 0))
            output.flush()
            assertArrayEquals(
                byteArrayOf(5, 1, 0, 1) + TARGET.address + byteArrayOf(1, 187.toByte()),
                ByteArray(10).also(input::readFully),
            )
            output.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 0))
            output.flush()
            val tls = context.socketFactory.createSocket(client, "probe.example", 443, true) as SSLSocket
            expectTlsOutcome(tls, expectedSuccess)
        }

    private fun expectTlsOutcome(socket: SSLSocket, expectedSuccess: Boolean): String =
        try {
            socket.use { serveTls(it, expectedSuccess) }
        } catch (failure: IOException) {
            // The rejected peer can send TLS alert or close the TCP stream before
            // the server's flight finishes. The client must still report TLS failure.
            if (expectedSuccess || failure !is SSLException && failure !is SocketException) throw failure
            "rejected"
        }

    private fun serveTls(socket: SSLSocket, expectedSuccess: Boolean): String {
        socket.useClientMode = false
        socket.soTimeout = 5000
        socket.startHandshake()
        check(expectedSuccess)
        val sni = (socket.session as ExtendedSSLSession).requestedServerNames.single() as SNIHostName
        val reader = socket.inputStream.bufferedReader(Charsets.US_ASCII)
        assertEquals("GET / HTTP/1.1", reader.readLine())
        val headers = generateSequence(reader::readLine).takeWhile(String::isNotEmpty).toList()
        assertTrue("Host: probe.example" in headers)
        assertTrue("Range: bytes=0-8191" in headers)
        socket.outputStream.write(
            (
                "HTTP/1.1 103 Early Hints\r\nLink: </asset>; rel=preload\r\n\r\n" +
                    "HTTP/1.1 206 Partial\r\nContent-Length: 3\r\n\r\nabc"
                ).toByteArray()
        )
        socket.outputStream.flush()
        return sni.asciiName
    }

    private fun createTls(): Pair<SSLContext, SSLContext> {
        val store = directory.resolve("peer.p12")
        val password = "local-test-password"
        val keytool = Path.of(System.getProperty("java.home"), "bin", "keytool")
        val process = ProcessBuilder(
            keytool.toString(), "-genkeypair", "-alias", "peer", "-keyalg", "RSA", "-keysize", "2048",
            "-storetype", "PKCS12", "-keystore", store.toString(), "-storepass", password,
            "-keypass", password, "-dname", "CN=Local test", "-ext", "SAN=dns:probe.example",
            "-validity", "2", "-noprompt",
        ).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("Timed out creating TLS fixture")
        }
        check(process.exitValue() == 0)
        val keys = KeyStore.getInstance("PKCS12")
        Files.newInputStream(store).use { keys.load(it, password.toCharArray()) }
        val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        keyManagers.init(keys, password.toCharArray())
        val server = SSLContext.getInstance("TLS")
        server.init(keyManagers.keyManagers, null, null)
        val trusted = KeyStore.getInstance("PKCS12")
        trusted.load(null, null)
        trusted.setCertificateEntry("local-peer", keys.getCertificate("peer"))
        val trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        trustManagers.init(trusted)
        val client = SSLContext.getInstance("TLS")
        client.init(null, trustManagers.trustManagers, null)
        return server to client
    }

    private companion object {
        val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val TARGET = InetAddress.getByAddress(byteArrayOf(1, 2, 3, 4)) as Inet4Address
    }
}
