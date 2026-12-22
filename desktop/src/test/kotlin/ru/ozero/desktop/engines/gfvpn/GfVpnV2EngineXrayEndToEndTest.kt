package ru.ozero.desktop.engines.gfvpn

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * Real end-to-end check: starts the official Xray-core as a local VLESS server, then gfVPN v2 starts
 * Xray as a client from a vless:// share link, and bytes are proven to flow through its SOCKS5 listener
 * to a local echo server. No mocks: both ends are the real Xray binary.
 */
class GfVpnV2EngineXrayEndToEndTest {
    @TempDir
    lateinit var tempDir: Path

    private val support = GfVpnE2eSupport()

    @AfterEach
    fun tearDown() = support.close()

    @Test
    fun vlessShareLinkCarriesBytesThroughSocks5() {
        val xray = GfVpnRuntimeConfigsTest.binary("ozero.gfvpn.xray", "xray")
        assumeTrue(xray != null, "Xray runtime is staged only on Linux x64")
        val echo = support.startEcho()
        val uuid = UUID.randomUUID().toString()
        val serverPort = support.freePort()
        Files.writeString(
            tempDir.resolve("server.json"),
            """
            {"log":{"loglevel":"warning"},
             "inbounds":[{"listen":"127.0.0.1","port":$serverPort,"protocol":"vless",
               "settings":{"clients":[{"id":"$uuid"}],"decryption":"none"},
               "streamSettings":{"network":"tcp","security":"none"}}],
             "outbounds":[{"protocol":"freedom",
               "settings":{"finalRules":[{"action":"allow","ip":["127.0.0.0/8"]}]}}]}
            """.trimIndent(),
        )
        support.startProcess(
            listOf(xray.toString(), "run", "-c", "server.json"),
            tempDir.resolve("server.log"),
            tempDir,
        ) { support.tcpOpen(serverPort) }

        var probes = 0
        val localProbe = support.localTrafficProbe(echo)
        val engine = GfVpnV2Engine(
            binaries = { kind -> if (kind == GfVpnRuntimeKind.XRAY) xray else null },
            workingRoot = tempDir.resolve("client"),
            latencyProbe = GfVpnLatencyProbe { node -> if (node.name == "First") 1L else 2L },
            trafficProbe = { port, credentials ->
                probes++
                probes > 1 && localProbe(port, credentials)
            },
        )
        val link = "vless://" + uuid + "@127.0.0.1:" + serverPort + "?type=tcp&security=none#E2E%20Local"
        val first = link.substringBefore('#') + "#First"
        val session = engine.start(GfVpnV2Engine.configJson(listOf(first, link)))
        support.register(session)

        assertEquals("127.0.0.1", session.host)
        val payload = ("ozero-gfvpn-v2-" + UUID.randomUUID()).toByteArray(StandardCharsets.UTF_8)
        assertArrayEquals(payload, support.socksRoundTrip(session.port, session.socksCredentials!!, echo, payload))
        assertEquals("E2E Local", engine.activeNode?.name)
        assertEquals(2, probes)
    }
}
