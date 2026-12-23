package ru.ozero.desktop.vpn.linux

import java.io.IOException
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedStartRequest
import ru.ozero.desktop.vpn.forwarder.HevRuntimeIdentity
import ru.ozero.desktop.vpn.forwarder.HevRuntimePlatform
import ru.ozero.desktop.vpn.forwarder.HevRuntimeResolver
import ru.ozero.desktop.vpn.forwarder.HevSocksTunnelConfig
import ru.ozero.desktop.vpn.forwarder.SocksEndpoint

class LinuxHevRequestBoundaryTest {
    @Test
    fun `Linux provider refuses other operating systems before contacting helper`() {
        assumeFalse(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        val request = HevPrivilegedStartRequest(
            runtime = HevRuntimeIdentity("2.20.0-ozero.1", HevRuntimePlatform.LINUX_X86_64, "a".repeat(64), null),
            proxyEndpoint = SocksEndpoint("127.0.0.1", 1080),
            tunnel = HevSocksTunnelConfig(),
            socketMark = 438,
        )
        var launches = 0
        val provider = LinuxHevPrivilegedProvider { _, _, _ ->
            launches++
            error("Unexpected helper launch")
        }
        assertThrows(IllegalStateException::class.java) { provider.start(request) }
        assertEquals(0, launches)
    }

    @Test
    fun `foreign runtimes and unsafe tunnel addresses are rejected before contacting helper`() {
        assumeLinuxX64()
        val request = validRequest()
        val runtime = request.runtime
        val differentHash = if (runtime.executableSha256[0] == '0') '1' else '0'
        val foreignLinux = runtime.copy(executableSha256 = differentHash + runtime.executableSha256.drop(1))
        val foreignWindows = runtime.copy(
            version = "2.20.0",
            platform = HevRuntimePlatform.WINDOWS_X86_64,
            wintunDllSha256 = "a".repeat(64),
        )
        val invalid = buildList {
            add(request.copy(runtime = foreignLinux))
            add(request.copy(runtime = foreignWindows, socketMark = null))
            add(request.copy(proxyEndpoint = SocksEndpoint("127.0.0.1", 1023)))
            for (address in listOf("0.0.0.0", "127.255.0.1", "224.0.0.1", "239.255.255.255")) {
                add(request.copy(tunnel = HevSocksTunnelConfig(ipv4Address = address)))
            }
            for (address in listOf("::", "::1", "ff02::1", "ff0e::1234")) {
                add(request.copy(tunnel = HevSocksTunnelConfig(ipv6Address = address)))
            }
        }
        var launches = 0
        val provider = LinuxHevPrivilegedProvider { _, _, _ ->
            launches++
            error("Unexpected helper launch")
        }
        invalid.forEach { candidate ->
            assertThrows(IllegalArgumentException::class.java) { provider.start(candidate) }
        }
        assertEquals(0, launches)
    }

    @Test
    fun `valid boundary endpoints reach helper with the expected request`() {
        assumeLinuxX64()
        val request = validRequest()
        val cases = listOf(
            request.copy(proxyEndpoint = SocksEndpoint("127.255.255.254", 1024)),
            request.copy(
                proxyEndpoint = SocksEndpoint("::1", 65_535),
                tunnel = HevSocksTunnelConfig(ipv6Address = null),
            ),
        )
        cases.forEach { candidate ->
            val failure = IOException("helper unavailable")
            val messages = mutableListOf<JSONObject>()
            val provider = LinuxHevPrivilegedProvider { _, payload, _ ->
                messages.add(payload)
                throw failure
            }
            assertSame(failure, assertThrows(IOException::class.java) { provider.start(candidate) })
            val payload = messages.single()
            assertEquals(candidate.proxyEndpoint.host, payload.getString("socksHost"))
            assertEquals(candidate.proxyEndpoint.port, payload.getInt("socksPort"))
            assertEquals(candidate.runtime.executableSha256, payload.getString("runtimeSha256"))
            assertEquals(438, payload.getInt("fwmark"))
            assertEquals(candidate.tunnel.ipv6Address == null, payload.isNull("ipv6Address"))
        }
    }

    private fun validRequest() = HevPrivilegedStartRequest(
        runtime = HevRuntimeResolver.current(),
        proxyEndpoint = SocksEndpoint("127.0.0.1", 1080),
        tunnel = HevSocksTunnelConfig(),
        socketMark = 438,
    )

    private fun assumeLinuxX64() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        assumeTrue(System.getProperty("os.arch") in setOf("amd64", "x86_64"))
    }
}
