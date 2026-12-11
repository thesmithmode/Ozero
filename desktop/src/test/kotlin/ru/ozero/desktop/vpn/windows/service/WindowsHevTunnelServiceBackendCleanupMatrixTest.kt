package ru.ozero.desktop.vpn.windows.service

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.SocksCredentials
import ru.ozero.desktop.vpn.forwarder.HevRuntimeIdentity
import ru.ozero.desktop.vpn.forwarder.HevRuntimePlatform
import ru.ozero.desktop.vpn.routing.RoutePlan

class WindowsHevTunnelServiceBackendCleanupMatrixTest {
    @Test
    fun `runtime tree cleanup rejects nested links and keeps their targets intact`() {
        val backend = WindowsHevTunnelServiceBackend()
        val root = Files.createTempDirectory("hev-cleanup-links")
        val runtime = Files.createDirectory(root.resolve("lease"))
        val target = Files.writeString(root.resolve("outside"), "preserve")
        val link = runtime.resolve("linked-file")
        try {
            Files.createSymbolicLink(link, target)

            val failure = assertThrows(IllegalArgumentException::class.java) {
                backend.deleteTree(runtime)
            }

            assertTrue(failure.message.orEmpty().contains("Refusing to delete"))
            assertTrue(Files.exists(runtime))
            assertTrue(Files.isSymbolicLink(link))
            assertTrue(Files.exists(target))
            assertArrayEquals("preserve".toByteArray(), Files.readAllBytes(target))
        } finally {
            Files.deleteIfExists(link)
            Files.deleteIfExists(runtime)
            Files.deleteIfExists(target)
            Files.deleteIfExists(root)
        }
    }

    @Test
    fun `runtime tree cleanup removes regular files and nested directories`() {
        val backend = WindowsHevTunnelServiceBackend()
        val root = Files.createTempDirectory("hev-cleanup-tree")
        val runtime = Files.createDirectories(root.resolve("lease/a/b"))
        Files.writeString(runtime.resolve("config"), "sensitive config")

        backend.deleteTree(root.resolve("lease"))

        assertFalse(Files.exists(root.resolve("lease")))
        Files.deleteIfExists(root)
    }

    @Test
    fun `bounded resource reader preserves caller stream ownership on success and read failure`() {
        val backend = WindowsHevTunnelServiceBackend()
        var closed = false
        val source = object : ByteArrayInputStream(byteArrayOf(4, 5, 6)) {
            override fun close() {
                closed = true
                super.close()
            }
        }

        assertArrayEquals(byteArrayOf(4, 5, 6), backend.readResource(source, 3))
        assertFalse(closed)
        source.close()
        assertTrue(closed)

        var failedStreamClosed = false
        val failing = object : InputStream() {
            private var firstRead = true
            override fun read(): Int {
                if (firstRead) {
                    firstRead = false
                    return 1
                }
                throw IOException("simulated packaged-resource read failure")
            }

            override fun close() {
                failedStreamClosed = true
            }
        }
        val failure = assertThrows(IOException::class.java) { backend.readResource(failing, 8) }
        assertTrue(failure.message.orEmpty().contains("simulated"))
        assertFalse(failedStreamClosed)
        failing.close()
        assertTrue(failedStreamClosed)
    }

    @Test
    fun `service HEV interface validation enforces the exact safe name boundary`() {
        val backend = WindowsHevTunnelServiceBackend()
        val runtime = HevRuntimeIdentity(
            version = "2.20.0",
            platform = HevRuntimePlatform.WINDOWS_X86_64,
            executableSha256 = "a".repeat(64),
            wintunDllSha256 = "b".repeat(64),
        )

        backend.validateStartRequest(startRequest("OZERO" + "x".repeat(9)), runtime)
        listOf("ozero" + "x".repeat(10), "ozero name", "ozeroé").forEach { name ->
            assertThrows(IllegalArgumentException::class.java) {
                backend.validateStartRequest(startRequest(name), runtime)
            }
        }
    }

    private fun startRequest(interfaceName: String) = WindowsNetworkBrokerProtocol.Request.StartHev(
        requestId = UUID.randomUUID(),
        leaseId = UUID.randomUUID(),
        proxyHost = "127.0.0.1",
        proxyPort = 1080,
        socksCredentials = SocksCredentials("u", "p"),
        interfaceName = interfaceName,
        mtu = 1400,
        ipv4Address = "10.20.30.40/32",
        ipv6Address = null,
        udpMode = false,
        wintunRingCapacityBytes = 1_048_576,
        startupGraceMillis = 100,
        routePlan = RoutePlan(
            interfaceName = interfaceName,
            fwmark = null,
            tunnelRoutes = listOf("0.0.0.0/0"),
            bypassRoutes = listOf("198.51.100.8/32"),
        ),
    )
}
