package ru.ozero.desktop.engines.gfvpn

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

/** Local Xray peers exercise the public VMess JSON format without contacting a public node. */
@EnabledOnOs(OS.LINUX)
class GfVpnV2EngineVmessWebSocketEndToEndTest {
    @TempDir
    lateinit var tempDir: Path
    private val support = GfVpnE2eSupport()
    private var failedTrafficProbes = 0

    @AfterEach
    fun tearDown() = support.close()

    @Test
    fun vmessWebSocketTlsRetainsNamesAndRejectsWrongTrustHostAndPath() {
        val xray = GfVpnRuntimeConfigsTest.binary("ozero.gfvpn.xray", "xray")
        assumeTrue(xray != null, "Xray runtime is staged only on Linux x64")
        val binary = checkNotNull(xray)
        createCertificates()
        val port = support.freePort()
        val uuid = UUID.randomUUID().toString()
        val echo = support.startEcho()
        Files.writeString(tempDir.resolve("server.json"), serverConfig(port, uuid))
        val server = support.startProcess(
            listOf(binary.toString(), "run", "-c", "server.json"),
            tempDir.resolve("server.log"), tempDir,
        ) { support.tcpOpen(port) }

        val observations = mutableListOf<Triple<String, String, String>>()
        val engine = engine(binary, tempDir.resolve("ca.pem"), echo, observations)
        val good = link(port, uuid, "tls.test", "ws.test", "/vmess-test")
        val session = engine.start(GfVpnV2Engine.configJson(listOf(good)))
        support.register(session)
        val payload = ("local-vmess-" + UUID.randomUUID()).toByteArray(StandardCharsets.UTF_8)
        assertArrayEquals(payload, support.socksRoundTrip(session.port, session.socksCredentials!!, echo, payload))
        assertEquals(Triple("127.0.0.1", "tls.test", "ws.test"), observations.single())
        assertEquals("Local VMess", engine.activeNode?.name)
        session.close()
        assertClientClean()

        for ((sni, host, path) in listOf(
            Triple("wrong.test", "ws.test", "/vmess-test"),
            Triple("tls.test", "wrong.test", "/vmess-test"),
            Triple("tls.test", "ws.test", "/wrong"),
        )) {
            assertTrafficRejected(engine, link(port, uuid, sni, host, path))
            assertEquals(Triple("127.0.0.1", sni, host), observations.last())
        }
        val untrusted = engine(binary, tempDir.resolve("other-ca.pem"), echo, mutableListOf())
        assertTrafficRejected(untrusted, good)

        // An omitted WebSocket host must fall back to SNI even after the dial address is pinned to an IP.
        val fallbackPort = support.freePort()
        Files.writeString(tempDir.resolve("fallback-server.json"), serverConfig(fallbackPort, uuid, "tls.test"))
        val fallbackServer = support.startProcess(
            listOf(binary.toString(), "run", "-c", "fallback-server.json"),
            tempDir.resolve("fallback-server.log"), tempDir,
        ) { support.tcpOpen(fallbackPort) }
        val fallbackObservations = mutableListOf<Triple<String, String, String>>()
        val fallback = engine(binary, tempDir.resolve("ca.pem"), echo, fallbackObservations)
        for ((sni, host) in listOf("tls.test" to "", "" to "tls.test")) {
            fallbackObservations.clear()
            val fallbackSession = fallback.start(
                GfVpnV2Engine.configJson(listOf(link(fallbackPort, uuid, sni, host, "/vmess-test"))),
            )
            support.register(fallbackSession)
            assertArrayEquals(
                payload,
                support.socksRoundTrip(fallbackSession.port, fallbackSession.socksCredentials!!, echo, payload),
            )
            assertEquals(Triple("127.0.0.1", "tls.test", "tls.test"), fallbackObservations.single())
            fallbackSession.close()
            assertClientClean()
        }
        support.close()
        assertFalse(server.isAlive)
        assertFalse(fallbackServer.isAlive)
    }

    private fun assertTrafficRejected(engine: GfVpnV2Engine, link: String) {
        val before = failedTrafficProbes
        assertThrows(IllegalStateException::class.java) {
            support.register(engine.start(GfVpnV2Engine.configJson(listOf(link))))
        }
        // A configuration error or a dead listener must not count as a rejected handshake.
        assertEquals(before + 1, failedTrafficProbes)
        assertNull(engine.activeNode)
        assertClientClean()
    }

    private fun assertClientClean() {
        Files.list(tempDir.resolve("client")).use { assertEquals(0L, it.count()) }
    }

    private fun engine(
        xray: Path,
        trust: Path,
        echo: Int,
        observations: MutableList<Triple<String, String, String>>,
    ): GfVpnV2Engine = GfVpnV2Engine(
        binaries = { kind -> if (kind == GfVpnRuntimeKind.XRAY) xray else null },
        workingRoot = tempDir.resolve("client"),
        ipv4Hosts = mapOf("origin.test" to listOf("127.0.0.1")),
        maxAttempts = 1,
        trafficProbe = { port, credentials ->
            val passed = support.localTrafficProbe(echo, timeoutMs = 2_000)(port, credentials)
            if (!passed) failedTrafficProbes++
            passed
        },
        processStarter = { builder ->
            // Test-only trust is attached to this child's private config, not the OS or production config.
            val path = Path.of(builder.command().last())
            val config = JSONObject(Files.readString(path))
            val outbound = config.getJSONArray("outbounds").getJSONObject(0)
            val address = outbound.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
                .getString("address")
            val stream = outbound.getJSONObject("streamSettings")
            val tls = stream.getJSONObject("tlsSettings")
            val ws = stream.getJSONObject("wsSettings")
            assertEquals("ws", stream.getString("network"))
            assertFalse(tls.has("allowInsecure"))
            assertFalse(tls.has("certificates"))
            observations += Triple(address, tls.getString("serverName"), ws.getString("host"))
            tls.put("disableSystemRoot", true)
            tls.put(
                "certificates",
                JSONArray().put(JSONObject().put("usage", "verify").put("certificateFile", trust.toString())),
            )
            Files.writeString(path, config.toString())
            builder.start()
        },
    )

    private fun link(port: Int, uuid: String, sni: String, host: String, path: String): String {
        val vmess = JSONObject().put("v", "2").put("ps", "Local VMess").put("add", "origin.test")
            .put("port", port).put("id", uuid).put("aid", 0).put("net", "ws").put("type", "none")
            .put("host", host).put("path", path).put("tls", "tls").put("sni", sni).put("scy", "auto")
        return "vmess://" + Base64.getEncoder().encodeToString(vmess.toString().toByteArray(StandardCharsets.UTF_8))
    }

    // Xray resolves relative certificate paths against its executable directory, not the config directory.
    private fun certificatePath(file: String) = JSONObject.quote(tempDir.resolve(file).toAbsolutePath().toString())

    private fun serverConfig(port: Int, uuid: String, host: String = "ws.test"): String = """
        {"log":{"loglevel":"warning"},
         "inbounds":[{"listen":"127.0.0.1","port":$port,"protocol":"vmess",
           "settings":{"clients":[{"id":"$uuid","alterId":0}]},
           "streamSettings":{"network":"ws","security":"tls",
             "wsSettings":{"path":"/vmess-test","host":"$host"},
             "tlsSettings":{"rejectUnknownSni":true,"certificates":[
               {"certificateFile":${certificatePath("leaf.pem")},"keyFile":${certificatePath("leaf-key.pem")}}]}}}],
         "outbounds":[{"protocol":"freedom",
           "settings":{"finalRules":[{"action":"allow","ip":["127.0.0.0/8"]}]}}]}
    """.trimIndent()

    private fun createCertificates() {
        createCa("ca")
        createCa("other-ca")
        run(
            "openssl", "req", "-new", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1", "-nodes",
            "-keyout", "leaf-key.pem", "-out", "leaf.csr", "-subj", "/CN=tls.test",
        )
        Files.writeString(tempDir.resolve("leaf.ext"), "subjectAltName=DNS:tls.test\nextendedKeyUsage=serverAuth\n")
        run(
            "openssl", "x509", "-req", "-in", "leaf.csr", "-CA", "ca.pem", "-CAkey", "ca-key.pem",
            "-CAcreateserial", "-out", "leaf.pem", "-days", "2", "-extfile", "leaf.ext",
        )
    }

    private fun createCa(name: String) {
        run(
            "openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1", "-nodes",
            "-keyout", "$name-key.pem", "-out", "$name.pem", "-days", "2", "-subj", "/CN=Local Test CA",
            "-addext", "basicConstraints=critical,CA:TRUE", "-addext", "keyUsage=critical,keyCertSign,cRLSign",
        )
    }

    private fun run(vararg command: String) {
        val process = ProcessBuilder(*command).directory(tempDir.toFile())
            .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        val completed = process.waitFor(30, TimeUnit.SECONDS)
        if (!completed) process.destroyForcibly().waitFor(2, TimeUnit.SECONDS)
        check(completed && process.exitValue() == 0) { "Test certificate setup failed" }
    }
}
