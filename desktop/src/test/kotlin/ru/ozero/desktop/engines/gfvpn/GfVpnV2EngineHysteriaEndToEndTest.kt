package ru.ozero.desktop.engines.gfvpn

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * Real end-to-end check for hysteria2 nodes: the official hysteria binary runs as a local server with a
 * fresh self-signed certificate and salamander obfuscation; gfVPN v2 starts the hysteria client from a
 * hy2:// link with the certificate pin, and bytes flow through its SOCKS5. A wrong pin must be refused.
 */
class GfVpnV2EngineHysteriaEndToEndTest {
    @TempDir
    lateinit var tempDir: Path

    private val support = GfVpnE2eSupport()

    @AfterEach
    fun tearDown() = support.close()

    @Test
    fun hysteria2LinkWithPinnedCertificateCarriesBytesAndWrongPinIsRefused() {
        val hysteria = GfVpnRuntimeConfigsTest.binary("ozero.gfvpn.hysteria", "hysteria")
        assumeTrue(hysteria != null, "hysteria runtime is staged only on Linux x64")
        val pin = createCertificate()
        val serverPort = support.freePort()
        Files.writeString(
            tempDir.resolve("server.json"),
            """{"listen":"127.0.0.1:$serverPort","tls":{"cert":"cert.pem","key":"key.pem"},
               "auth":{"type":"password","password":"hy-secret"},
               "obfs":{"type":"salamander","salamander":{"password":"obfs-pass"}}}""",
        )
        support.startProcess(
            listOf(hysteria.toString(), "server", "-c", "server.json", "--disable-update-check"),
            tempDir.resolve("server.log"),
            tempDir,
        ) { Files.readString(tempDir.resolve("server.log")).contains("server up and running") }
        val echo = support.startEcho()
        val engine = GfVpnV2Engine(
            binaries = { kind -> if (kind == GfVpnRuntimeKind.HYSTERIA) hysteria else null },
            workingRoot = tempDir.resolve("client"),
            startupTimeoutMs = 15_000,
            trafficProbe = support.localTrafficProbe(echo),
        )
        val base = "hy2://hy-secret@127.0.0.1:$serverPort/?sni=hy.test&obfs=salamander&obfs-password=obfs-pass"
        val session = engine.start(GfVpnV2Engine.configJson(listOf("$base&pinSHA256=$pin#HY%20Local")))
        support.register(session)
        val payload = ("hy2-" + UUID.randomUUID()).toByteArray(StandardCharsets.UTF_8)
        assertArrayEquals(payload, support.socksRoundTrip(session.port, session.socksCredentials!!, echo, payload))
        assertEquals("HY Local", engine.activeNode?.name)
        session.close()
        assertNull(engine.activeNode)

        val wrongPin = pin.replaceRange(0, 2, if (pin.startsWith("00")) "11" else "00")
        val failure = assertThrows(IllegalStateException::class.java) {
            engine.start(GfVpnV2Engine.configJson(listOf("$base&pinSHA256=$wrongPin#bad")))
        }
        // Runtime output is deliberately discarded because it may contain credentials.
        assertTrue(
            failure.message.orEmpty().contains("HTTPS") ||
                failure.message.orEmpty().contains("Runtime завершился при запуске"),
            failure.message,
        )
        assertNull(engine.activeNode)
        Files.list(tempDir.resolve("client")).use { assertEquals(0L, it.count()) }

        val restored = engine.start(GfVpnV2Engine.configJson(listOf("$base&pinSHA256=$pin#restored")))
        support.register(restored)
        assertArrayEquals(payload, support.socksRoundTrip(restored.port, restored.socksCredentials!!, echo, payload))
    }

    /** Self-signed P-256 certificate for hy.test via openssl; returns its SHA-256 fingerprint. */
    private fun createCertificate(): String {
        run(
            "openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1", "-nodes",
            "-keyout", "key.pem", "-out", "cert.pem", "-days", "2", "-subj", "/CN=hy.test",
            "-addext", "subjectAltName=DNS:hy.test",
        )
        return run("openssl", "x509", "-in", "cert.pem", "-noout", "-fingerprint", "-sha256")
            .substringAfter('=').trim()
    }

    private fun run(vararg command: String): String {
        val process = ProcessBuilder(*command).directory(tempDir.toFile()).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
        return output
    }
}
