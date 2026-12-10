package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.SocksCredentials
import ru.ozero.desktop.vpn.routing.RoutePlan
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID

class WindowsHevTunnelServiceBackendTest {
    @Test
    fun `HEV startup and recovery reject non Windows hosts before touching service state`() {
        val backend = WindowsHevTunnelServiceBackend()
        val previous = System.getProperty("os.name")
        try {
            System.setProperty("os.name", "Linux")
            val startFailure = assertThrows(IllegalStateException::class.java) {
                backend.start(startRequest())
            }
            assertTrue(startFailure.message.orEmpty().contains("only on Windows"))
            val recoveryFailure = assertThrows(IllegalStateException::class.java) {
                backend.recoverBeforeNetworkRestoration()
            }
            assertTrue(recoveryFailure.message.orEmpty().contains("only on Windows"))
        } finally {
            if (previous == null) System.clearProperty("os.name") else System.setProperty("os.name", previous)
        }
    }

    @Test
    fun `HEV YAML includes optional IPv6 and SOCKS credentials and escapes quoted strings`() {
        val backend = WindowsHevTunnelServiceBackend()
        val request = startRequest(
            proxyHost = "proxy'host",
            ipv6Address = "fd00::1/128",
            credentials = SocksCredentials("user'name", "pa'ss"),
            udp = true,
        )

        val yaml = backend.invokePrivate("buildYaml", request) as String

        assertTrue(yaml.contains("name: 'ozeroTest'"))
        assertTrue(yaml.contains("ipv6: 'fd00::1/128'"))
        assertTrue(yaml.contains("address: 'proxy''host'"))
        assertTrue(yaml.contains("username: 'user''name'"))
        assertTrue(yaml.contains("password: 'pa''ss'"))
        assertTrue(yaml.contains("udp: udp"))
        assertTrue(yaml.contains("wintun-ring-capacity: 1048576"))
    }

    @Test
    fun `HEV YAML omits optional fields and selects TCP mode`() {
        val yaml = WindowsHevTunnelServiceBackend().invokePrivate("buildYaml", startRequest()) as String

        assertTrue(yaml.contains("udp: tcp"))
        assertFalse(yaml.contains("ipv6:"))
        assertFalse(yaml.contains("username:"))
        assertFalse(yaml.contains("password:"))
    }

    @Test
    fun `pinned resource digest accepts only exact SHA-256 identity`() {
        val backend = WindowsHevTunnelServiceBackend()
        val bytes = "pinned fixture".toByteArray()
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        backend.invokePrivate("verifySha256", bytes, digest, "fixture")
        val failure = assertThrows(IOException::class.java) {
            backend.invokePrivate("verifySha256", bytes, digest.uppercase(), "fixture")
        }
        assertTrue(failure.message.orEmpty().contains("did not match"))
    }

    @Test
    fun `runtime tree deletion handles absent nested paths and refuses symlink roots`() {
        val backend = WindowsHevTunnelServiceBackend()
        val root = Files.createTempDirectory("hev-delete-test")
        try {
            val nested = Files.createDirectories(root.resolve("lease").resolve("nested"))
            Files.writeString(nested.resolve("config"), "data")
            backend.invokePrivate("deleteTree", root.resolve("lease"))
            assertFalse(Files.exists(root.resolve("lease")))
            backend.invokePrivate("deleteTree", root.resolve("already-removed"))

            val target = Files.createDirectory(root.resolve("target"))
            val link = root.resolve("link")
            Files.createSymbolicLink(link, target.fileName)
            val failure = assertThrows(IllegalArgumentException::class.java) {
                backend.invokePrivate("deleteTree", link)
            }
            assertTrue(failure.message.orEmpty().contains("Refusing to delete"))
        } finally {
            Files.deleteIfExists(root.resolve("link"))
            Files.deleteIfExists(root.resolve("target"))
            Files.deleteIfExists(root)
        }
    }

    private fun startRequest(
        proxyHost: String = "127.0.0.1",
        ipv6Address: String? = null,
        credentials: SocksCredentials? = null,
        udp: Boolean = false,
    ) = WindowsNetworkBrokerProtocol.Request.StartHev(
        requestId = UUID.randomUUID(),
        leaseId = UUID.randomUUID(),
        proxyHost = proxyHost,
        proxyPort = 1080,
        socksCredentials = credentials,
        interfaceName = "ozeroTest",
        mtu = 1400,
        ipv4Address = "10.20.30.40/32",
        ipv6Address = ipv6Address,
        udpMode = udp,
        wintunRingCapacityBytes = 1_048_576,
        startupGraceMillis = 100,
        routePlan = RoutePlan(
            interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
            fwmark = null,
            tunnelRoutes = listOf("0.0.0.0/0"),
            bypassRoutes = emptyList(),
        ),
    )

    private fun Any.invokePrivate(name: String, vararg args: Any): Any? {
        val method = javaClass.declaredMethods.single { it.name == name && it.parameterCount == args.size }
        method.isAccessible = true
        return try {
            method.invoke(this, *args)
        } catch (failure: java.lang.reflect.InvocationTargetException) {
            throw failure.targetException
        }
    }
}
