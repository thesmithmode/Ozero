package ru.ozero.commonvpn

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class NativeHevTunnelGatewayConfigTest : NativeHevTunnelGatewayFixture() {

    @Test
    fun `written config contains custom socks host port and mtu`(@TempDir tmp: File) {
        var capturedPath: String? = null
        val gateway = NativeHevTunnelGateway(
            cacheDir = tmp,
            loader = loader,
            nativeStart = { path, _ ->
                capturedPath = path
                0
            },
            nativeStop = {},
        )

        gateway.start(
            HevTunnelConfig(
                tunPfd = pfd(5),
                socksAddress = "10.0.0.2",
                socksPort = 2080,
                tunMtu = 1400,
            ),
        )

        val yaml = File(assertNotNull(capturedPath)).readText()
        assertTrue(yaml.contains("address: 10.0.0.2"))
        assertTrue(yaml.contains("port: 2080"))
        assertTrue(yaml.contains("mtu: 1400"))
    }

    @Test
    fun `written config uses stable file name and default udp mode`(@TempDir tmp: File) {
        var capturedPath: String? = null
        val gateway = NativeHevTunnelGateway(
            cacheDir = tmp,
            loader = loader,
            nativeStart = { path, _ ->
                capturedPath = path
                0
            },
            nativeStop = {},
        )

        gateway.start(HevTunnelConfig(tunPfd = pfd(15), socksAddress = "127.0.0.1", socksPort = 1080))

        val configFile = File(assertNotNull(capturedPath))
        assertEquals("hev-socks5-tunnel.yaml", configFile.name)
        assertEquals(tmp.absoluteFile, configFile.parentFile?.absoluteFile)
        val yaml = configFile.readText()
        assertTrue(yaml.contains("udp: udp"))
        assertTrue(yaml.endsWith("\n"))
    }

    @Test
    fun `start creates missing cache directory before writing config`(@TempDir tmp: File) {
        val cacheDir = File(tmp, "nested-cache")
        var capturedPath: String? = null
        val gateway = NativeHevTunnelGateway(
            cacheDir = cacheDir,
            loader = loader,
            nativeStart = { path, _ ->
                capturedPath = path
                0
            },
            nativeStop = {},
        )

        val rc = gateway.start(HevTunnelConfig(tunPfd = pfd(17), socksAddress = "127.0.0.1", socksPort = 1080))

        assertEquals(0, rc)
        assertTrue(cacheDir.isDirectory)
        assertTrue(File(assertNotNull(capturedPath)).isFile)
    }
}
