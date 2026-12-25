package ru.ozero.desktop.engines.gfvpn

import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

internal class GfVpnBindRecoveryTest {
    @Test
    fun `classifies bounded output even across chunks and never includes raw diagnostics`() {
        val limit = 128 * 1024
        val cases = listOf(
            "a".repeat(2030) + " 127.0.0.1:56001: BIND: ADDRESS ALREADY IN USE" to GfVpnExitCause.LOCAL_BIND,
            "127.0.0.1:56001: address already in use" to GfVpnExitCause.LOCAL_BIND,
            "listen tcp 127.0.0.1:56001: bind: Only one usage of each socket address is normally permitted" to
                GfVpnExitCause.LOCAL_BIND,
            "127.0.0.1:56002: bind: address already in use" to null,
            "127.0.0.1:560012: bind: address already in use" to null,
            "1127.0.0.1:56001: bind: address already in use" to null,
            "::127.0.0.1:56001: bind: address already in use" to null,
            "permission denied" to GfVpnExitCause.PERMISSION,
            "x509: certificate signed by unknown authority" to GfVpnExitCause.CERTIFICATE,
            "vless without TLS or other encryption is prohibited unless the server address is a private IP or domain" to
                GfVpnExitCause.VLESS_SECURITY,
            "x".repeat(limit) + "permission denied" to null,
            "permission denied\n127.0.0.1:56001: bind: address already in use" to GfVpnExitCause.LOCAL_BIND,
        )
        for ((content, expected) in cases) {
            val input = ByteArrayInputStream(("secret=value " + content + " private-token").toByteArray())
            val output = GfVpnStartupOutput(56001) { input }
            val failure = output.failure(11)
            assertEquals(expected, failure.kind)
            assertTrue(failure.safeDescription.startsWith("Runtime завершился при запуске: код 11"))
            assertFalse(failure.safeDescription.contains("secret"))
            assertFalse(failure.safeDescription.contains("private"))
            assertEquals(0, input.available())
        }
    }

    @Test
    fun `numeric status survives a descendant holding inherited output open`() {
        val release = CountDownLatch(1)
        val out = GfVpnStartupOutput(32) {
            release.await(5, TimeUnit.SECONDS)
            ByteArrayInputStream(byteArrayOf())
        }
        try {
            assertNull(out.failure(17).kind)
        } finally {
            release.countDown()
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `real bind collision selects a different port once without advancing to another node`(@TempDir root: Path) {
        var held: ServerSocket? = null
        val ports = mutableListOf<Int>()
        val child = """
            import socket, sys
            s = socket.socket()
            port = int(sys.argv[1])
            try:
                s.bind(('127.0.0.1', port))
            except OSError as error:
                print(f'127.0.0.1:{port}: bind: {error.strerror}', file=sys.stderr, flush=True)
                sys.exit(23)
            sys.exit(24)
        """.trimIndent()
        val engine = GfVpnV2Engine(
            binaries = { Path.of("/bin/true") },
            workingRoot = root,
            latencyProbe = GfVpnLatencyProbe { 1L },
            maxAttempts = 1,
            processStarter = { builder ->
                val cfg = JSONObject(Files.readString(builder.directory().toPath().resolve("config.json")))
                val port = cfg.getJSONArray("inbounds").getJSONObject(0).getInt("port")
                ports.add(port)
                if (ports.size == 1) held = ServerSocket(port, 1, InetAddress.getByName("127.0.0.1"))
                ProcessBuilder("python3", "-c", child, port.toString()).redirectErrorStream(true).start()
            },
        )
        try {
            val failure = assertThrows(IllegalStateException::class.java) {
                val link = "vless://b831381d-6324-4d53-ad4f-8cda48b30811@127.0.0.1:9"
                engine.start(GfVpnV2Engine.configJson(listOf(link)))
            }
            assertEquals(2, ports.size)
            assertNotEquals(ports.first(), ports.last())
            assertTrue(failure.message.orEmpty().endsWith("код 24"), failure.message)
            assertTrue(Files.list(root).use { it.findAny().isEmpty })
        } finally {
            held?.close()
            engine.closeOwnedProcess()
        }
    }
}
