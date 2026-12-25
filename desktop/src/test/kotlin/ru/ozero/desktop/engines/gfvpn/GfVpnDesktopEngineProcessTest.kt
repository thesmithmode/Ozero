package ru.ozero.desktop.engines.gfvpn

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.core.SocksCredentials

/** Runs the engine against a local contract double; it proves Ozero wiring, not the vendor backend. */
@EnabledOnOs(OS.LINUX)
class GfVpnDesktopEngineProcessTest {
    @TempDir
    lateinit var temp: Path

    private val config = JSONObject()
        .put("country", "RU")
        .put("clientId", "ozero-test-client")
        .put("options", GfVpnDesktopOptions(transport = "H2").encode())
        .toString()

    private fun runtime(mode: String, record: Path? = null): Path {
        val script = temp.resolve("fake-gfvpn-runtime.py")
        if (!Files.exists(script)) {
            javaClass.getResourceAsStream("/gfvpn/fake-gfvpn-runtime.py")!!.use { Files.copy(it, script) }
        }
        val wrapper = temp.resolve("gfvpn-$mode")
        val recordAssignment = record?.let { "FAKE_RECORD='$it' " }.orEmpty()
        Files.writeString(
            wrapper,
            "#!/bin/sh\nFAKE_MODE='$mode' ${recordAssignment}exec python3 '$script' \"$@\"\n",
        )
        Files.setPosixFilePermissions(wrapper, PosixFilePermissions.fromString("rwx------"))
        return wrapper
    }

    private fun workingRoot(): Path = temp.resolve("work")

    private fun assertWorkingRootEmpty() {
        Files.list(workingRoot()).use { entries -> assertEquals(0L, entries.count()) }
    }

    @Test
    fun `ready runtime publishes authenticated loopback SOCKS that relays traffic and cleans up on close`() {
        val record = temp.resolve("request.json")
        val captchas = CopyOnWriteArrayList<String>()
        val statuses = CopyOnWriteArrayList<String>()
        val listener = object : GfVpnDesktopRuntimeListener {
            override fun onCaptcha(url: String) {
                captchas += url
            }

            override fun onStatus(message: String) {
                statuses += message
            }
        }
        val engine = GfVpnDesktopEngine(runtime("ready", record), workingRoot(), 20_000, 3_000, listener)
        val http = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/cdn-cgi/trace") { exchange ->
                val body = "ip=203.0.113.77\nwarp=off\n".toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }
        try {
            assertEquals("GFVPN", engine.id)
            val session = engine.start(config)
            assertEquals("127.0.0.1", session.host)
            val credentials = checkNotNull(session.socksCredentials)
            assertEquals("ozero", credentials.username)
            assertEquals(48, credentials.password.length)
            assertEquals(listOf("203.0.113.10", "edge.gfvpn.test"), engine.upstreamHosts())
            assertEquals(listOf("http://127.0.0.1:1/verify?token=x"), captchas)
            assertEquals(listOf("connecting"), statuses)

            val sent = JSONObject(Files.readString(record))
            val request = sent.getJSONObject("request")
            assertEquals(1, request.getInt("version"))
            assertEquals("RU", request.getString("country"))
            assertEquals("ozero-test-client", request.getString("clientId"))
            assertEquals("H2", request.getJSONObject("options").getString("transport"))
            assertEquals(session.port, request.getJSONObject("socks").getInt("port"))
            assertEquals(credentials.password, request.getJSONObject("socks").getString("password"))
            val workDir = Path.of(request.getString("workDir"))
            assertEquals(workDir.toRealPath(), Path.of(sent.getString("cwd")).toRealPath())
            assertEquals(workingRoot().toRealPath(), workDir.toRealPath().parent)
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(workDir)))

            val response = fetchThroughSocks(session.port, credentials, http.address.port)
            assertTrue(response.startsWith("HTTP/1.1 200"), response)
            assertTrue(response.contains("ip=203.0.113.77"), response)

            session.close()
            assertEquals(0, session.onExit!!.toCompletableFuture().get(5, TimeUnit.SECONDS))
            assertFalse(Files.exists(workDir))
            assertEquals(emptyList<String>(), engine.upstreamHosts())
            assertFalse(GfVpnDesktopEngine.probeAuthenticatedSocks(session.port, credentials))
        } finally {
            http.stop(0)
        }
    }

    @Test
    fun `listener failures do not break startup`() {
        val listener = object : GfVpnDesktopRuntimeListener {
            override fun onCaptcha(url: String): Unit = error("ui closed")

            override fun onStatus(message: String): Unit = error("ui closed")
        }
        val engine = GfVpnDesktopEngine(runtime("ready"), workingRoot(), 20_000, 3_000, listener)
        engine.start(config).close()
        assertWorkingRootEmpty()
    }

    @Test
    fun `reconnect owns a fresh runtime and stale close cannot clear its upstreams`() {
        val engine = GfVpnDesktopEngine(runtime("ready"), workingRoot(), 20_000, 3_000)
        val first = engine.start(config)
        try {
            assertThrows(IllegalStateException::class.java) { engine.start(config) }
        } finally {
            first.close()
        }
        val second = engine.start(config)
        try {
            first.close()
            assertEquals(listOf("203.0.113.10", "edge.gfvpn.test"), engine.upstreamHosts())
            assertTrue(GfVpnDesktopEngine.probeAuthenticatedSocks(second.port, checkNotNull(second.socksCredentials)))
        } finally {
            second.close()
        }
        assertWorkingRootEmpty()
    }

    @Test
    fun `default listener ignores events`() {
        GfVpnDesktopEngine(runtime("ready"), workingRoot()).start(config).close()
        GfVpnDesktopRuntimeListener.NONE.onCaptcha("http://127.0.0.1/")
        GfVpnDesktopRuntimeListener.NONE.onStatus("ok")
        assertWorkingRootEmpty()
    }

    @Test
    fun `startup failures stop the runtime and remove its work directory`() {
        val cases = mapOf(
            "error" to "E_BACKEND",
            "exit" to "exited before readiness",
            "bad-captcha" to "non-loopback CAPTCHA",
            "no-hosts" to "did not report upstream hosts",
            "bad-auth" to "rejected authentication",
        )
        for ((mode, expected) in cases) {
            val engine = GfVpnDesktopEngine(runtime(mode), workingRoot(), 20_000, 500)
            val failure = assertThrows(IllegalStateException::class.java) { engine.start(config) }
            assertTrue(failure.message.orEmpty().contains(expected), "$mode: ${failure.message}")
            assertWorkingRootEmpty()
            assertEquals(emptyList<String>(), engine.upstreamHosts())
        }
    }

    @Test
    fun `legacy runtime retries only exact bind errors and removes all workspaces`() {
        val cases = listOf(
            Triple("LOCAL_BIND", "127.0.0.1", 2),
            Triple("BACKEND", "127.0.0.1", 1),
            Triple("LOCAL_BIND", "192.0.2.1", 1),
        )
        for ((code, host, attempts) in cases) {
            val marker = temp.resolve("attempts-$code-$host.txt")
            val executable = temp.resolve("bind-failure-$code-$host.py")
            Files.writeString(
                executable,
                """
                #!/usr/bin/env python3
                import json, sys
                request = json.loads(sys.stdin.readline())
                port = request["socks"]["port"]
                with open(${JSONObject.quote(marker.toString())}, "a", encoding="utf-8") as output:
                    output.write(str(port) + "\n")
                event = {"event": "error", "code": "$code", "message": "$host:%d bind failed" % port}
                print(json.dumps(event), flush=True)
                """.trimIndent(),
            )
            Files.setPosixFilePermissions(executable, PosixFilePermissions.fromString("rwx------"))
            val engine = GfVpnDesktopEngine(executable, workingRoot(), 5_000, 500)
            assertThrows(IllegalStateException::class.java) { engine.start(config) }
            assertEquals(attempts, Files.readAllLines(marker).size)
            assertWorkingRootEmpty()
        }
    }

    @Test
    fun `silent runtime times out`() {
        val engine = GfVpnDesktopEngine(runtime("silent"), workingRoot(), 1_500, 300)
        val failure = assertThrows(IllegalStateException::class.java) { engine.start(config) }
        assertTrue(failure.message.orEmpty().contains("Timed out"))
        assertWorkingRootEmpty()
    }

    @Test
    fun `interrupted startup stops the runtime and keeps the interrupt flag`() {
        val engine = GfVpnDesktopEngine(runtime("silent"), workingRoot(), 60_000, 300)
        val outcome = AtomicReference<Throwable?>()
        val interruptedAfter = AtomicReference<Boolean>()
        val worker = Thread {
            try {
                engine.start(config)
            } catch (failure: Throwable) {
                outcome.set(failure)
            }
            interruptedAfter.set(Thread.currentThread().isInterrupted)
        }
        worker.start()
        Thread.sleep(1_500)
        worker.interrupt()
        worker.join(10_000)
        assertFalse(worker.isAlive)
        assertTrue(outcome.get() is IllegalStateException)
        assertEquals(true, interruptedAfter.get())
        assertWorkingRootEmpty()
    }

    @Test
    fun `close escalates to SIGTERM and SIGKILL when the runtime ignores shutdown`() {
        for (mode in listOf("ignore-stdin", "ignore-term")) {
            val session = GfVpnDesktopEngine(runtime(mode), workingRoot(), 20_000, 300).start(config)
            session.close()
            assertTrue(session.onExit!!.toCompletableFuture().get(2, TimeUnit.SECONDS) != 0, mode)
            assertWorkingRootEmpty()
        }
    }

    @Test
    fun `missing or non-executable runtime is rejected before launch`() {
        val missing = GfVpnDesktopEngine(temp.resolve("absent"), workingRoot())
        assertThrows(IllegalStateException::class.java) { missing.start(config) }
        val plain = temp.resolve("plain")
        Files.writeString(plain, "#!/bin/sh\n")
        assertThrows(IllegalStateException::class.java) { GfVpnDesktopEngine(plain, workingRoot()).start(config) }
        assertThrows(IllegalStateException::class.java) { GfVpnDesktopEngine(temp, workingRoot()).start(config) }
        assertFalse(Files.exists(workingRoot()))
    }

    @Test
    fun `config and timeouts are validated`() {
        val engine = GfVpnDesktopEngine(runtime("ready"), workingRoot())
        val invalid = listOf(
            "not json",
            "{}",
            JSONObject(config).put("extra", 1).toString(),
            JSONObject(config).put("options", 5).toString(),
            JSONObject(config).put("options", "auto|bogus").toString(),
            JSONObject(config).put("options", "x".repeat(5_000)).toString(),
        )
        invalid.forEach { source ->
            assertThrows(IllegalArgumentException::class.java, { engine.start(source) }, source.take(40))
        }
        assertThrows(IllegalStateException::class.java) {
            engine.start(JSONObject(config).put("country", "ru").toString())
        }
        assertWorkingRootEmpty()
        listOf(0L, 600_001L).forEach { value ->
            assertThrows(IllegalArgumentException::class.java) {
                GfVpnDesktopEngine(temp, temp, startupTimeoutMs = value)
            }
            assertThrows(IllegalArgumentException::class.java) {
                GfVpnDesktopEngine(temp, temp, shutdownTimeoutMs = value)
            }
        }
    }

    @Test
    fun `socks probe rejects listeners without a valid username-password exchange`() {
        val credentials = SocksCredentials("ozero", "secret")
        val replies = listOf(
            byteArrayOf() to null,
            byteArrayOf(0x05) to null,
            byteArrayOf(0x04, 0x02) to null,
            byteArrayOf(0x05, 0x00) to null,
            byteArrayOf(0x05, 0x02) to byteArrayOf(),
            byteArrayOf(0x05, 0x02) to byteArrayOf(0x05, 0x00),
            byteArrayOf(0x05, 0x02) to byteArrayOf(0x01, 0x01),
        )
        for ((methodReply, authReply) in replies) {
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
                val responder = Thread {
                    runCatching {
                        server.accept().use { client ->
                            client.getInputStream().readNBytes(3)
                            client.getOutputStream().write(methodReply)
                            if (authReply != null) {
                                val size = 3 + credentials.username.length + credentials.password.length
                                client.getInputStream().readNBytes(size)
                                client.getOutputStream().write(authReply)
                            }
                        }
                    }
                }.apply { start() }
                assertFalse(GfVpnDesktopEngine.probeAuthenticatedSocks(server.localPort, credentials))
                responder.join(5_000)
            }
        }
    }

    private fun fetchThroughSocks(socksPort: Int, credentials: SocksCredentials, targetPort: Int): String =
        Socket("127.0.0.1", socksPort).use { socket ->
            socket.soTimeout = 5_000
            val output = socket.getOutputStream()
            val input = socket.getInputStream()
            output.write(byteArrayOf(0x05, 0x01, 0x02))
            assertEquals(listOf<Byte>(0x05, 0x02), input.readNBytes(2).toList())
            val user = credentials.username.toByteArray()
            val pass = credentials.password.toByteArray()
            output.write(byteArrayOf(0x01, user.size.toByte()) + user + byteArrayOf(pass.size.toByte()) + pass)
            assertEquals(listOf<Byte>(0x01, 0x00), input.readNBytes(2).toList())
            output.write(
                byteArrayOf(0x05, 0x01, 0x00, 0x01, 127, 0, 0, 1, (targetPort shr 8).toByte(), targetPort.toByte()),
            )
            val reply = input.readNBytes(10)
            assertEquals(0x00.toByte(), reply[1])
            output.write(
                "GET /cdn-cgi/trace HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n"
                    .toByteArray(StandardCharsets.US_ASCII),
            )
            String(input.readAllBytes(), StandardCharsets.UTF_8)
        }
}
