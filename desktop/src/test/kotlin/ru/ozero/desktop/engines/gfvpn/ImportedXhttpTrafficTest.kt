package ru.ozero.desktop.engines.gfvpn

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestReporter
import org.junit.jupiter.api.function.Executable
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopProtectedStoreCodec
import ru.ozero.desktop.settings.DesktopSubscriptionClient
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.ImportedXhttpProfileCodec
import ru.ozero.desktop.vpn.core.SocksCredentials
import ru.ozero.singboxfmt.VLESSBean

class ImportedXhttpTrafficTest {
    private val support = GfVpnE2eSupport()

    @AfterEach
    fun cleanup() = support.close()

    @Test
    fun importedProfilesTransferThroughPackagedXray(@TempDir temp: Path, reporter: TestReporter) {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        assumeTrue(System.getenv("GITHUB_ACTIONS") == "true", "Functional XHTTP tests run in GitHub Actions")
        val xray = GfVpnRuntimeConfigsTest.binary("ozero.gfvpn.xray", "xray")
        assertNotNull(xray, "Packaged Xray must be staged in Linux CI")
        val binary = requireNotNull(xray)
        val certificate = createCertificate(temp)
        val uuid = UUID.randomUUID().toString()
        val trap = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        support.register(trap)
        val echoPort = support.startEcho()
        val serverPort = support.freePort()
        writeServerConfig(temp, certificate, uuid, serverPort, echoPort)
        val peer = support.startProcess(
            listOf(binary.toString(), "run", "-c", "server.json"), temp.resolve("server.log"), temp,
        ) { support.tcpOpen(serverPort) }
        val fixture = XhttpTrafficFixture(support, binary, temp, certificate, trap.localPort, peer)
        val link = "vless://$uuid@127.0.0.1:$serverPort?type=xhttp&security=tls&sni=localhost&path=%2Ffixture"
        val groups = mapOf("auto" to "auto", "stream-one" to "stream-one")
        assertAll(
            groups.map { (group, mode) ->
                Executable {
                    val source = listOf("$link&mode=$mode#$group")
                    var observations: List<XhttpGroupProfile>? = null
                    val acceptedChecked = mutableSetOf<String>()
                    val accepted = mutableSetOf<String>()
                    val transferredChecked = mutableSetOf<String>()
                    val transferred = mutableSetOf<String>()
                    try {
                        val profiles = importProfiles(temp, group, source)
                        val parsed = profiles.map { bean ->
                            XhttpGroupProfile(
                                ImportedXhttpProfileCodec.identity(ImportedXhttpProfileCodec.encode(bean)),
                                bean.serverAddress,
                                bean.serverPort,
                            )
                        }
                        observations = parsed
                        val checks = profiles.mapIndexed { index, bean ->
                            Executable {
                                assertEquals(mode, bean.splithttpMode)
                                assertEquals("127.0.0.1", bean.serverAddress)
                                assertEquals("localhost", bean.sni)
                                checkImportedProfile(
                                    fixture,
                                    bean, group, parsed[index].identity,
                                    acceptedChecked, accepted, transferredChecked, transferred,
                                    ::trustFixtureCertificate, ::assertPortReleased, ::assertRejectedTls,
                                )
                            }
                        }
                        assertAll(listOf(Executable { assertEquals(source.size, profiles.size) }) + checks)
                    } finally {
                        val result = XhttpGroupReport(
                            source.size, observations, acceptedChecked, accepted, transferredChecked, transferred,
                        )
                        reporter.publishEntry(group, "synthetic scope=loopback $result")
                        result.legacy()?.let { println("XHTTP_GROUP $group $it") }
                        println(result.diagnostic(group))
                    }
                }
            },
        )
        val selected = importProfiles(temp, "recovery", listOf("$link&mode=auto#recovery")).single()
        checkPeerLoss(fixture, selected, trap)
        assertPortReleased(serverPort)
    }

    private fun checkPeerLoss(fixture: XhttpTrafficFixture, bean: VLESSBean, trap: ServerSocket) {
        val (_, binary, temp) = fixture
        val certificate = fixture.certificate
        val destination = fixture.destinationPort
        val peer = fixture.peer
        val work = temp.resolve("recovery-client")
        var client: Process? = null
        val engine = GfVpnV2Engine(
            binaries = { binary }, workingRoot = work, maxAttempts = 1,
            processStarter = { builder ->
                trustFixtureCertificate(builder, certificate, "localhost")
                builder.start().also { client = it }
            },
            trafficProbe = support.localTrafficProbe(destination),
        )
        try {
            val session = engine.startImported(bean)
            session.use {
                val credentials = requireNotNull(it.socksCredentials)
                assertNoDirectConnection(trap)
                peer.destroy()
                assertTrue(peer.waitFor(5, TimeUnit.SECONDS), "Xray peer did not exit")
                support.assertSocksStreamClosed(it.port, credentials, destination)
                assertTrue(requireNotNull(client).isAlive)
                assertNoDirectConnection(trap)
                val replacement = support.startProcess(
                    listOf(binary.toString(), "run", "-c", "server.json"), temp.resolve("replacement.log"), temp,
                ) { support.tcpOpen(bean.serverPort) }
                val marker = UUID.randomUUID().toString().toByteArray()
                assertArrayEquals(marker, support.socksRoundTrip(it.port, credentials, destination, marker))
                assertNoDirectConnection(trap)
                replacement.destroy()
                assertTrue(replacement.waitFor(5, TimeUnit.SECONDS))
            }
            assertFalse(requireNotNull(client).isAlive)
            assertNull(engine.activeNode)
            assertFalse(Files.list(work).use { it.findAny().isPresent })
            assertPortReleased(session.port)
        } finally {
            client?.takeIf { it.isAlive }?.destroyForcibly()?.waitFor(3, TimeUnit.SECONDS)
        }
    }

    private fun assertNoDirectConnection(trap: ServerSocket) {
        trap.soTimeout = 500
        assertThrows(SocketTimeoutException::class.java) { trap.accept().use { } }
    }

    private fun writeServerConfig(temp: Path, certificate: Path, uuid: String, serverPort: Int, echoPort: Int) {
        val serverConfig = JSONObject()
            .put("log", JSONObject().put("loglevel", "warning"))
            .put(
                "inbounds",
                JSONArray().put(
                    JSONObject()
                        .put("listen", "127.0.0.1").put("port", serverPort).put("protocol", "vless")
                        .put(
                            "settings",
                            JSONObject().put("clients", JSONArray().put(JSONObject().put("id", uuid)))
                                .put("decryption", "none"),
                        )
                        .put(
                            "streamSettings",
                            JSONObject().put("network", "xhttp").put("security", "tls")
                                .put("xhttpSettings", JSONObject().put("path", "/fixture"))
                                .put(
                                    "tlsSettings",
                                    JSONObject().put(
                                        "certificates",
                                        JSONArray().put(
                                            JSONObject().put("certificateFile", certificate.toString())
                                                .put("keyFile", temp.resolve("peer.key").toString()),
                                        ),
                                    ),
                                ),
                        ),
                ),
            )
            .put(
                "outbounds",
                JSONArray().put(
                    JSONObject().put("protocol", "freedom")
                        .put(
                            "settings",
                            JSONObject().put("redirect", "127.0.0.1:$echoPort").put(
                                "finalRules",
                                JSONArray().put(
                                    JSONObject().put("action", "allow").put("ip", JSONArray().put("127.0.0.0/8")),
                                ),
                            ),
                        ),
                ),
            )
        Files.writeString(temp.resolve("server.json"), serverConfig.toString())
    }

    private fun importProfiles(temp: Path, group: String, source: List<String>): List<VLESSBean> =
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            server.enqueue(MockResponse().setBody(source.joinToString("\n")))
            val subscription = DesktopSubscriptionGroup(id = group, name = group, url = server.url("/sub").toString())
            val refreshed = DesktopSubscriptionClient().refresh(subscription, now = 100L)
            val store = DesktopSubscriptionStore(
                temp.resolve("subscription-$group.json"), DesktopProtectedStoreCodec(null),
            )
            store.save(listOf(refreshed))
            val restored = store.load().single()
            assertEquals(group, restored.id)
            restored.profiles.map { requireNotNull(it.importedXhttpBean()) }
        }

    private fun trustFixtureCertificate(builder: ProcessBuilder, certificate: Path, expectedName: String) {
        val file = Path.of(builder.command().last())
        val config = JSONObject(Files.readString(file))
        val outbounds = config.getJSONArray("outbounds")
        check(outbounds.length() == 1)
        val outbound = outbounds.getJSONObject(0)
        check(
            outbound.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
                .getString("address") == "127.0.0.1",
        )
        val stream = outbound.getJSONObject("streamSettings")
        check(stream.getString("network") == "xhttp")
        check(stream.getString("security") == "tls")
        val tls = stream.getJSONObject("tlsSettings")
        check(tls.getString("serverName") == expectedName)
        check(!tls.has("certificates") && !tls.has("allowInsecure"))
        check(!tls.has("verifyPeerCertByName") && !tls.has("pinnedPeerCertSha256"))
        tls.put("disableSystemRoot", true)
        tls.put(
            "certificates",
            JSONArray().put(
                JSONObject().put("usage", "verify").put("certificateFile", certificate.toString()),
            ),
        )
        Files.writeString(file, config.toString())
    }

    private fun assertRejectedTls(
        binary: Path, certificate: Path?, temp: Path, bean: VLESSBean, destinationPort: Int, scenario: String,
    ) {
        var client: Process? = null
        var proxyPort = 0
        var probeResult: Boolean? = null
        val work = temp.resolve("client-$scenario")
        val localProbe = support.localTrafficProbe(destinationPort, timeoutMs = 3_000)
        val engine = GfVpnV2Engine(
            binaries = { binary }, workingRoot = work, maxAttempts = 1,
            processStarter = { builder ->
                builder.environment().remove("SSL_CERT_FILE")
                builder.environment().remove("SSL_CERT_DIR")
                certificate?.let { trustFixtureCertificate(builder, it, "wrong.fixture.test") }
                builder.start().also { client = it }
            },
            trafficProbe = { port, credentials ->
                proxyPort = port
                localProbe(port, credentials).also { probeResult = it }
            },
        )
        try {
            val failure = assertThrows(IllegalStateException::class.java) {
                engine.startImported(bean).close()
            }
            assertTrue(failure.message.orEmpty().contains("Не удалось подтвердить HTTPS"))
            assertEquals(false, probeResult)
            assertFalse(requireNotNull(client).isAlive)
            assertNull(engine.activeNode)
            assertFalse(Files.list(work).use { it.findAny().isPresent })
            assertTrue(proxyPort > 0)
            assertPortReleased(proxyPort)
        } finally {
            client?.takeIf { it.isAlive }?.destroyForcibly()?.waitFor(3, TimeUnit.SECONDS)
        }
    }

    private fun assertPortReleased(port: Int) {
        ServerSocket().use {
            it.reuseAddress = true
            it.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))
            assertTrue(it.isBound)
        }
    }

    private fun createCertificate(temp: Path): Path {
        val store = temp.resolve("peer.p12")
        val password = "fixture-password"
        val keytool = Path.of(System.getProperty("java.home"), "bin", "keytool")
        val process = ProcessBuilder(
            keytool.toString(), "-genkeypair", "-alias", "peer", "-keyalg", "RSA", "-keysize", "2048",
            "-storetype", "PKCS12", "-keystore", store.toString(), "-storepass", password,
            "-keypass", password, "-dname", "CN=localhost", "-ext", "SAN=dns:localhost",
            "-ext", "bc=ca:true", "-validity", "2", "-noprompt",
        ).redirectErrorStream(true).redirectOutput(temp.resolve("keytool.log").toFile()).start()
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly().waitFor(3, TimeUnit.SECONDS)
            error("keytool timed out")
        }
        assertEquals(0, process.exitValue(), Files.readString(temp.resolve("keytool.log")))
        val keys = KeyStore.getInstance("PKCS12")
        Files.newInputStream(store).use { keys.load(it, password.toCharArray()) }
        fun pem(label: String, data: ByteArray): String =
            "-----BEGIN $label-----\n" + Base64.getMimeEncoder(64, byteArrayOf(10)).encodeToString(data) +
                "\n-----END $label-----\n"
        val cert = temp.resolve("peer.crt")
        Files.writeString(cert, pem("CERTIFICATE", keys.getCertificate("peer").encoded))
        Files.writeString(
            temp.resolve("peer.key"), pem("PRIVATE KEY", keys.getKey("peer", password.toCharArray()).encoded),
        )
        return cert
    }
}

private data class XhttpTrafficFixture(
    val support: GfVpnE2eSupport,
    val binary: Path,
    val temp: Path,
    val certificate: Path,
    val destinationPort: Int,
    val peer: Process,
)

private fun checkImportedProfile(
    fixture: XhttpTrafficFixture, bean: VLESSBean, group: String, identity: String,
    acceptedChecked: MutableSet<String>, accepted: MutableSet<String>,
    transferredChecked: MutableSet<String>, transferred: MutableSet<String>,
    trustFixtureCertificate: (ProcessBuilder, Path, String) -> Unit, assertPortReleased: (Int) -> Unit,
    assertRejectedTls: (Path, Path?, Path, VLESSBean, Int, String) -> Unit,
) {
    val (support, binary, temp) = fixture
    val certificate = fixture.certificate
    val destinationPort = fixture.destinationPort
    val peer = fixture.peer
    val config = temp.resolve("validate-$group.json")
    Files.writeString(
        config,
        ImportedXhttpXrayConfig.build(bean, support.freePort(), SocksCredentials("u", "p")),
    )
    val validation = ProcessBuilder(binary.toString(), "run", "-test", "-c", config.toString())
        .redirectErrorStream(true)
        .redirectOutput(temp.resolve("validate-$group.log").toFile()).start()
    if (!validation.waitFor(15, TimeUnit.SECONDS)) {
        validation.destroyForcibly().waitFor(3, TimeUnit.SECONDS)
        error("Xray validation timed out")
    }
    acceptedChecked += identity
    assertEquals(0, validation.exitValue(), Files.readString(temp.resolve("validate-$group.log")))
    accepted += identity
    var client: Process? = null
    val work = temp.resolve("client-$group")
    val engine = GfVpnV2Engine(
        binaries = { binary }, workingRoot = work,
        processStarter = { builder ->
            trustFixtureCertificate(builder, certificate, "localhost")
            builder.start().also { client = it }
        },
        trafficProbe = recordedTrafficProbe(
            { transferredChecked += identity },
            support.localTrafficProbe(destinationPort),
        ),
    )
    val session = engine.startImported(bean)
    try {
        val payload = "xhttp-$group-${UUID.randomUUID()}".toByteArray()
        assertArrayEquals(
            payload,
            support.socksRoundTrip(session.port, session.socksCredentials!!, destinationPort, payload),
        )
        transferred += identity
        assertTrue(peer.isAlive)
    } finally {
        session.close()
    }
    assertFalse(requireNotNull(client).isAlive)
    assertNull(engine.activeNode)
    assertFalse(Files.list(work).use { it.findAny().isPresent })
    assertPortReleased(session.port)
    if (group == "auto") {
        assertRejectedTls(binary, null, temp, bean, destinationPort, "untrusted-ca")
        bean.sni = "wrong.fixture.test"
        assertRejectedTls(binary, certificate, temp, bean, destinationPort, "wrong-sni")
        assertTrue(peer.isAlive)
    }
}
