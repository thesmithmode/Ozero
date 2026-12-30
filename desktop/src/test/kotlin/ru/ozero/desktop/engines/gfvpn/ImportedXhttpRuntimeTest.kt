package ru.ozero.desktop.engines.gfvpn

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.singboxfmt.V2RayFmt

class ImportedXhttpRuntimeTest {
    private val id = "b831381d-6324-4d53-ad4f-8cda48b30811"
    private val link = "vless://$id@node.example:443?type=xhttp&security=tls&sni=front.example"

    @Test
    fun unsupportedBeanFailsBeforeStaging(@TempDir temp: Path) {
        var staging = 0
        val engine = GfVpnV2Engine(binaries = {
            staging++
            null
        }, workingRoot = temp)
        val bean = V2RayFmt.parseVLESS(link).apply { flow = "xtls-rprx-vision" }
        assertThrows(IllegalArgumentException::class.java) { engine.startImported(bean) }
        assertEquals(0, staging)
    }

    @Test
    fun startsOnlySelectedBeanAndCleansUpAfterLaunchFailure(@TempDir temp: Path) {
        val binary = Files.writeString(temp.resolve("xray"), "test")
        binary.toFile().setExecutable(true)
        val work = temp.resolve("work")
        var launches = 0
        var config: JSONObject? = null
        val engine = GfVpnV2Engine(
            binaries = { binary },
            workingRoot = work,
            ipv4Hosts = mapOf("node.example" to listOf("192.0.2.10")),
            processStarter = { builder ->
                launches++
                config = JSONObject(Files.readString(Path.of(builder.command().last())))
                throw IOException("launch failed")
            },
        )
        assertThrows(IllegalStateException::class.java) { engine.startImported(V2RayFmt.parseVLESS(link)) }
        assertEquals(1, launches)
        val outbound = config!!.getJSONArray("outbounds").getJSONObject(0)
        val server = outbound.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
        assertEquals("192.0.2.10", server.getString("address"))
        assertEquals(id, server.getJSONArray("users").getJSONObject(0).getString("id"))
        assertEquals(
            "front.example",
            outbound.getJSONObject("streamSettings").getJSONObject("tlsSettings").getString("serverName"),
        )
        assertFalse(Files.list(work).use { it.findAny().isPresent })
    }

    @Test
    fun missingAdmittedAddressDoesNotLaunch(@TempDir temp: Path) {
        var staging = 0
        val engine = GfVpnV2Engine(binaries = {
            staging++
            null
        }, workingRoot = temp, ipv4Hosts = emptyMap())
        assertThrows(IllegalArgumentException::class.java) { engine.startImported(V2RayFmt.parseVLESS(link)) }
        assertEquals(0, staging)
    }

    @Test
    fun packagedXrayPublishesAuthenticatedSocksAndReleasesResources(@TempDir temp: Path) {
        val xray = GfVpnRuntimeConfigsTest.binary("ozero.gfvpn.xray", "xray")
        assumeTrue(xray != null, "Xray runtime is not staged")
        val work = temp.resolve("work")
        val engine = GfVpnV2Engine(
            binaries = { xray }, workingRoot = work,
            ipv4Hosts = mapOf("node.example" to listOf("192.0.2.10")),
            trafficProbe = { _, _ -> true },
        )
        val session = engine.startImported(V2RayFmt.parseVLESS(link))
        try {
            assertTrue(session.isAlive())
            assertTrue(GfVpnV2Engine.probeAuthenticatedSocks(session.port, session.socksCredentials!!))
            assertEquals(listOf("192.0.2.10"), engine.policyUpstreamHosts(listOf("192.0.2.10")))
        } finally {
            session.close()
        }
        assertNull(engine.activeNode)
        assertFalse(Files.list(work).use { it.findAny().isPresent })
    }

    @Test
    fun retriesAnotherAdmittedAddressOfSameProfile(@TempDir temp: Path) {
        val xray = GfVpnRuntimeConfigsTest.binary("ozero.gfvpn.xray", "xray")
        assumeTrue(xray != null, "Xray runtime is not staged")
        val attempts = mutableListOf<String>()
        var probes = 0
        val engine = GfVpnV2Engine(
            binaries = { xray }, workingRoot = temp.resolve("work"),
            ipv4Hosts = mapOf("node.example" to listOf("192.0.2.10", "192.0.2.11")),
            processStarter = { builder ->
                val config = JSONObject(Files.readString(Path.of(builder.command().last())))
                val server = config.getJSONArray("outbounds").getJSONObject(0)
                    .getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
                assertEquals(id, server.getJSONArray("users").getJSONObject(0).getString("id"))
                attempts += server.getString("address")
                builder.start()
            },
            trafficProbe = { _, _ -> ++probes > 1 },
        )
        val session = engine.startImported(V2RayFmt.parseVLESS(link))
        try {
            assertEquals(listOf("192.0.2.10", "192.0.2.11"), attempts)
            assertEquals(listOf("192.0.2.11"), engine.policyUpstreamHosts(attempts))
        } finally {
            session.close()
        }
        assertFalse(Files.list(temp.resolve("work")).use { it.findAny().isPresent })
    }
}
