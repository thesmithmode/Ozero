package ru.ozero.desktop.engines.gfvpn

import java.io.DataInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.core.SocksCredentials

/**
 * Real end-to-end check: starts the official Xray-core as a local VLESS server, then gfVPN v2 starts
 * Xray as a client from a vless:// share link, and bytes are proven to flow through its SOCKS5 listener
 * to a local echo server. No mocks: both ends are the real Xray binary.
 */
class GfVpnV2EngineXrayEndToEndTest {
    @TempDir
    lateinit var tempDir: Path

    private val cleanup = mutableListOf<AutoCloseable>()

    @AfterEach
    fun tearDown() {
        cleanup.asReversed().forEach { runCatching { it.close() } }
    }

    @Test
    fun vlessShareLinkCarriesBytesThroughSocks5() {
        val xray = xrayBinary()
        assumeTrue(xray != null && isLinux(), "Xray runtime is staged only on Linux x64")
        val echo = startEcho()
        val uuid = UUID.randomUUID().toString()
        val serverPort = freePort()
        startXrayServer(xray!!, serverPort, uuid)

        val engine = GfVpnV2Engine(
            binaries = { kind -> if (kind == GfVpnRuntimeKind.XRAY) xray else null },
            workingRoot = tempDir.resolve("client"),
        )
        val link = "vless://" + uuid + "@127.0.0.1:" + serverPort + "?type=tcp&security=none#E2E%20Local"
        val session = engine.start(GfVpnV2Engine.configJson(listOf(link)))
        cleanup += session

        assertEquals("127.0.0.1", session.host)
        val payload = ("ozero-gfvpn-v2-" + UUID.randomUUID()).toByteArray(StandardCharsets.UTF_8)
        val echoed = socksRoundTrip(session.port, session.socksCredentials!!, echo, payload)
        assertArrayEquals(payload, echoed)
        assertEquals("E2E Local", engine.activeNode?.name)
    }

    private fun startXrayServer(xray: Path, port: Int, uuid: String) {
        val config = tempDir.resolve("server.json")
        Files.writeString(
            config,
            """
            {"log":{"loglevel":"warning"},
             "inbounds":[{"listen":"127.0.0.1","port":$port,"protocol":"vless",
               "settings":{"clients":[{"id":"$uuid"}],"decryption":"none"},
               "streamSettings":{"network":"tcp","security":"none"}}],
             "outbounds":[{"protocol":"freedom",
               "settings":{"finalRules":[{"action":"allow","ip":["127.0.0.0/8"]}]}}]}
            """.trimIndent(),
        )
        val process = ProcessBuilder(xray.toString(), "run", "-c", config.toString())
            .redirectErrorStream(true)
            .redirectOutput(tempDir.resolve("server.log").toFile())
            .start()
        cleanup += AutoCloseable {
            process.destroy()
            process.waitFor(3, TimeUnit.SECONDS)
            process.destroyForcibly()
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (System.nanoTime() < deadline) {
            if (runCatching { Socket("127.0.0.1", port).close() }.isSuccess) return
            check(process.isAlive) { "Xray server exited: " + Files.readString(tempDir.resolve("server.log")) }
            Thread.sleep(100)
        }
        error("Xray server did not start")
    }

    private fun startEcho(): Int {
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        cleanup += server
        Thread {
            while (!server.isClosed) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                Thread {
                    client.use { socket ->
                        val buffer = ByteArray(4096)
                        val input = socket.getInputStream()
                        val output = socket.getOutputStream()
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            output.flush()
                        }
                    }
                }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true }.start()
        return server.localPort
    }

    private fun socksRoundTrip(
        socksPort: Int,
        credentials: SocksCredentials,
        targetPort: Int,
        payload: ByteArray,
    ): ByteArray {
        Socket().use { socket ->
            socket.soTimeout = 15_000
            socket.connect(InetSocketAddress("127.0.0.1", socksPort), 5_000)
            val out = socket.getOutputStream()
            val input = DataInputStream(socket.getInputStream())
            out.write(byteArrayOf(5, 1, 2))
            out.flush()
            val method = ByteArray(2).also(input::readFully)
            assertArrayEquals(byteArrayOf(5, 2), method)
            val user = credentials.username.toByteArray()
            val pass = credentials.password.toByteArray()
            out.write(byteArrayOf(1, user.size.toByte()) + user + byteArrayOf(pass.size.toByte()) + pass)
            out.flush()
            assertArrayEquals(byteArrayOf(1, 0), ByteArray(2).also(input::readFully))
            out.write(
                byteArrayOf(5, 1, 0, 1, 127, 0, 0, 1, (targetPort shr 8).toByte(), (targetPort and 0xff).toByte()),
            )
            out.flush()
            val reply = ByteArray(10).also(input::readFully)
            assertEquals(0, reply[1].toInt(), "SOCKS5 CONNECT through gfVPN v2 must succeed")
            out.write(payload)
            out.flush()
            return ByteArray(payload.size).also(input::readFully)
        }
    }

    private fun freePort(): Int = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

    private fun isLinux(): Boolean = System.getProperty("os.name").startsWith("Linux", ignoreCase = true)

    private fun xrayBinary(): Path? {
        val candidates = listOfNotNull(
            System.getProperty("ozero.gfvpn.xray"),
            System.getenv("OZERO_GFVPN_XRAY"),
            "src/main/resources/native/gfvpn/linux-x86_64/xray",
        )
        return candidates.map { Paths.get(it).toAbsolutePath() }.firstOrNull { Files.isExecutable(it) }
    }
}
