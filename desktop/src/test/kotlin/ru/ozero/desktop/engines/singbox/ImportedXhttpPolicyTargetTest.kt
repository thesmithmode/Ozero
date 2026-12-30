package ru.ozero.desktop.engines.singbox

import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.gfvpn.GfVpnRuntimeConfigsTest
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Engine
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.engines.gfvpn.StagedGfVpnV2Engine
import ru.ozero.singboxfmt.V2RayFmt
import ru.ozero.desktop.vpn.core.ProxyEngineSession

class ImportedXhttpPolicyTargetTest {
    private val hosts = listOf("192.0.2.10", "192.0.2.11")
    private val link = "vless://b831381d-6324-4d53-ad4f-8cda48b30811@node.example:443" +
        "?type=xhttp&security=tls&sni=front.example"

    @Test
    fun `automatic target is accepted only after its running session passes the probe`() {
        var closed = 0
        val session = ProxyEngineSession("127.0.0.1", 1234) { closed++ }
        var seen: ProxyEngineSession? = null
        assertThrows(IllegalStateException::class.java) {
            verifyAutomaticXhttpSession(session) {
                seen = it
                false
            }
        }
        assertTrue(seen === session)
        assertEquals(1, closed)
        val next = ProxyEngineSession("127.0.0.1", 1235) { closed++ }
        assertTrue(verifyAutomaticXhttpSession(next) { true } === next)
        assertEquals(1, closed)
    }

    @Test
    fun `ipv6 and mixed endpoints are rejected before creating a workspace when ipv6 is disabled`(
        @TempDir temp: Path,
    ) {
        var workspaces = 0
        val runtime = GfVpnV2Runtime(
            { ByteArrayInputStream(byteArrayOf(1)) },
            {
                workspaces++
                Files.createTempDirectory(temp, "staged-")
            },
            "Linux",
            "amd64",
        )
        for (addresses in listOf(listOf("2001:4860:4860::8888"), listOf(hosts[0], "2001:4860:4860::8888"))) {
            assertThrows(IllegalArgumentException::class.java) {
                ImportedXhttpDesktopEngine.create(runtime, V2RayFmt.parseVLESS(link), addresses, false)
            }
        }
        assertEquals(0, workspaces)
    }

    @Test
    fun `selected upstream and authenticated socks reach policy target`(@TempDir temp: Path) {
        val binary = GfVpnRuntimeConfigsTest.binary("ozero.gfvpn.xray", "xray")
        assumeTrue(binary != null, "Xray runtime is not staged")
        var probes = 0
        val workspace = Files.createDirectory(temp.resolve("staged"))
        val runtime = GfVpnV2Engine(
            binaries = { binary },
            workingRoot = workspace.resolve("sessions"),
            ipv4Hosts = mapOf("node.example" to hosts),
            trafficProbe = { _, _ -> ++probes > 1 },
        )
        val engine = ImportedXhttpDesktopEngine(
            V2RayFmt.parseVLESS(link), hosts, StagedGfVpnV2Engine(runtime, workspace),
        )
        val target = PolicyTunTargetProxy.startOwned(engine, "", hosts)
        try {
            assertEquals("singbox", target.engineId)
            assertEquals(listOf(hosts[1]), target.upstreamHosts)
            val outbound = target.outboundJson()
            assertEquals("socks", outbound.getString("type"))
            assertEquals("engine", outbound.getString("tag"))
            assertTrue(outbound.getString("username").isNotEmpty())
            assertTrue(outbound.getString("password").isNotEmpty())
        } finally {
            target.close()
        }
        assertFalse(Files.exists(workspace))
    }

    @Test
    fun `mismatched bypass or routing identity fails before startup and closes owner`(@TempDir temp: Path) {
        for (
            (index, parameters) in listOf(
                Triple(listOf(hosts[0]), "singbox", ""),
                Triple(hosts, "gfvpn", ""),
                Triple(hosts, "singbox", "{}"),
            ).withIndex()
        ) {
            val workspace = Files.createDirectory(temp.resolve("staged-$index"))
            var staging = 0
            val runtime = GfVpnV2Engine(
                binaries = {
                    staging++
                    null
                },
                workingRoot = workspace.resolve("sessions"),
            )
            val engine = ImportedXhttpDesktopEngine(
                V2RayFmt.parseVLESS(link), hosts, StagedGfVpnV2Engine(runtime, workspace),
            )
            assertThrows(IllegalArgumentException::class.java) {
                PolicyTunTargetProxy.startOwned(engine, parameters.third, parameters.first, parameters.second)
            }
            assertEquals(0, staging)
            assertFalse(Files.exists(workspace))
        }
    }

    @Test
    fun `startup failure never opens another profile and releases staging`(@TempDir temp: Path) {
        val workspace = Files.createDirectory(temp.resolve("staged"))
        var staging = 0
        val runtime = GfVpnV2Engine(
            binaries = {
                staging++
                null
            },
            workingRoot = workspace.resolve("sessions"),
            ipv4Hosts = mapOf("node.example" to hosts),
        )
        val engine = ImportedXhttpDesktopEngine(
            V2RayFmt.parseVLESS(link), hosts, StagedGfVpnV2Engine(runtime, workspace),
        )
        assertThrows(IllegalStateException::class.java) {
            PolicyTunTargetProxy.startOwned(engine, "", hosts)
        }
        assertTrue(staging > 0)
        assertFalse(Files.exists(workspace))
    }

    @Test
    fun `actual upstream outside admitted bypass is rejected and cleaned`(@TempDir temp: Path) {
        val binary = GfVpnRuntimeConfigsTest.binary("ozero.gfvpn.xray", "xray")
        assumeTrue(binary != null, "Xray runtime is not staged")
        val workspace = Files.createDirectory(temp.resolve("staged"))
        val runtime = GfVpnV2Engine(
            binaries = { binary },
            workingRoot = workspace.resolve("sessions"),
            ipv4Hosts = mapOf("node.example" to listOf("192.0.2.12")),
            trafficProbe = { _, _ -> true },
        )
        val engine = ImportedXhttpDesktopEngine(
            V2RayFmt.parseVLESS(link), hosts, StagedGfVpnV2Engine(runtime, workspace),
        )
        assertThrows(IllegalArgumentException::class.java) {
            PolicyTunTargetProxy.startOwned(engine, "", hosts)
        }
        assertFalse(Files.exists(workspace))
    }
}
