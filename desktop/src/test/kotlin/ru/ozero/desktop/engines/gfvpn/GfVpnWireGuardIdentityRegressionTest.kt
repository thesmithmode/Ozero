package ru.ozero.desktop.engines.gfvpn

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopGfVpnController
import ru.ozero.desktop.settings.DesktopGfVpnSettingsStore
import java.io.ByteArrayInputStream
import java.net.URLEncoder
import java.nio.file.Path
import java.util.Base64

class GfVpnWireGuardIdentityRegressionTest {
    @TempDir
    lateinit var directory: Path

    private fun link(
        address: String,
        privateByte: Byte = 3,
        peerByte: Byte = 4,
    ): String {
        fun encode(value: String) = URLEncoder.encode(value, Charsets.UTF_8)
        val privateFixture = encode(Base64.getEncoder().encodeToString(ByteArray(32) { privateByte }))
        val peerFixture = encode(Base64.getEncoder().encodeToString(ByteArray(32) { peerByte }))
        return "wg://wg.example.invalid:2408?pk=$privateFixture&peer_pk=$peerFixture&address=${encode(address)}"
    }

    @Test
    fun `same name and endpoint retain separately selectable locally addressed variants`() {
        val six = link("2001:db8::1/128")
        val four = link("192.0.2.20/32")
        val nodes = GfVpnShareLinks.parseAll("$six\n$four")
        assertEquals(2, nodes.size)
        assertEquals(nodes[0].legacyKey, nodes[1].legacyKey)
        assertNotEquals(nodes[0].key, nodes[1].key)
        val reversed = GfVpnShareLinks.parseAll("$four\n$six")
        assertEquals(nodes.map { it.key }.toSet(), reversed.map { it.key }.toSet())
        assertEquals(listOf(nodes[0]), GfVpnNodeSelector.filter(nodes, nodes[0].legacyKey))
        assertEquals(listOf(reversed[0]), GfVpnNodeSelector.filter(reversed, nodes[0].legacyKey))
        assertEquals(listOf(reversed[1]), GfVpnNodeSelector.filter(reversed, nodes[0].key))
        assertEquals(nodes[0].key, GfVpnNodeSelector.canonicalSelection(nodes, nodes[0].legacyKey))

        val catalog = GfVpnV2Catalog()
        val cached =
            GfVpnV2Settings(
                manualLinks = six,
                subscriptionUrls = listOf("https://fixture.example.invalid/sub"),
                cachedLinks = listOf(GfVpnCachedLink(four, "sub:https://fixture.example.invalid/sub", "DE")),
            )
        assertEquals(nodes.map { it.key }, catalog.nodes(cached).map { it.key })
        assertEquals(1, GfVpnShareLinks.parseAll("$four\n$four").size)
    }

    @Test
    fun `identity excludes private material and is independent of address order`() {
        val one = GfVpnShareLinks.parse(link("192.0.2.20/32,2001:db8::1/128"))
        val reordered = GfVpnShareLinks.parse(link("2001:db8::1/128,192.0.2.20/32"))
        val changedPrivate = GfVpnShareLinks.parse(link("192.0.2.20/32,2001:db8::1/128", privateByte = 5))
        val changedPeer = GfVpnShareLinks.parse(link("192.0.2.20/32,2001:db8::1/128", peerByte = 5))
        assertEquals(one.key, reordered.key)
        assertEquals(one.key, changedPrivate.key)
        assertNotEquals(one.key, changedPeer.key)
        assertFalse(one.key.contains(one.secret))
        assertFalse(one.key.contains(one.publicKey))
        val proxy = GfVpnShareLinks.parse("trojan://fixture@host.example.invalid:443#Fixture")
        assertEquals("trojan://host.example.invalid:443#Fixture", proxy.key)
    }

    @Test
    fun `engine config round trip preserves countries explicit selection and old selector`() {
        val six = link("2001:db8::1/128")
        val four = link("192.0.2.20/32")
        val catalog = GfVpnV2Catalog()
        val settings =
            GfVpnV2Settings(
                subscriptionUrls = listOf("https://fixture.example.invalid/sub"),
                cachedLinks =
                listOf(
                    GfVpnCachedLink(six, "sub:https://fixture.example.invalid/sub", "DE"),
                    GfVpnCachedLink(four, "sub:https://fixture.example.invalid/sub", "NL"),
                ),
            )
        val original = catalog.nodes(settings)
        val engine = GfVpnV2Engine({ null }, directory)
        val config = catalog.engineConfig(settings.copy(selection = original[1].key))!!
        val (parsed, selection) = engine.parseConfig(config)
        assertEquals(original.map { it.key }, parsed.map { it.key })
        assertEquals(listOf("DE", "NL"), parsed.map { it.countryCode })
        assertEquals(original[1].key, selection)
        assertEquals(listOf(parsed[1]), GfVpnNodeSelector.filter(parsed, selection))

        val old = GfVpnV2Engine.configJson(listOf(six), original[0].legacyKey, mapOf(original[0].legacyKey to "GB"))
        val (legacy, legacySelection) = engine.parseConfig(old)
        assertEquals(listOf("GB"), legacy.map { it.countryCode })
        assertEquals(legacy, GfVpnNodeSelector.filter(legacy, legacySelection))
    }

    @Test
    fun `IPv4-only planning resolves usable same-endpoint variant but legacy selection will not silently change`() {
        val six = link("2001:db8::1/128")
        val four = link("192.0.2.20/32")
        val settings = GfVpnV2Settings(manualLinks = "$six\n$four")
        val catalog = GfVpnV2Catalog()
        val nodes = catalog.nodes(settings)
        val controller =
            DesktopGfVpnController(
                store = DesktopGfVpnSettingsStore(directory.resolve("gf.json")),
                catalog = catalog,
                runtime = {
                    GfVpnV2Runtime(
                        resourceOpener = { ByteArrayInputStream(byteArrayOf(1)) },
                        createWorkspace = { error("Planning must not start a process") },
                        osName = "Linux",
                        architecture = "amd64",
                    )
                },
                resolveIpv4 = { hosts -> hosts.associateWith { listOf("192.0.2.10") } },
            )
        assertEquals(
            listOf("192.0.2.10"),
            controller.prepareStart(settings, ipv6Enabled = false).getOrThrow().upstreamHosts,
        )
        assertTrue(controller.prepareStart(settings.copy(selection = nodes[1].key), ipv6Enabled = false).isSuccess)
        assertTrue(
            controller.prepareStart(settings.copy(selection = nodes[0].legacyKey), ipv6Enabled = false).isFailure,
        )
        assertFalse(nodes[0].supportsAddressFamily(false))
        assertTrue(nodes[1].supportsAddressFamily(false))
    }

    @Test
    fun `native engine rejects incompatible legacy WireGuard variant before touching runtime`() {
        val six = link("2001:db8::1/128")
        val four = link("192.0.2.20/32")
        val nodes = GfVpnShareLinks.parseAll("$six\n$four")
        var runtimeLookups = 0
        val engine =
            GfVpnV2Engine(
                binaries = {
                    runtimeLookups++
                    null
                },
                workingRoot = directory,
                latencyProbe = GfVpnLatencyProbe { 1L },
                ipv4Hosts = mapOf("wg.example.invalid" to listOf("192.0.2.10")),
                ipv6Enabled = false,
            )
        val legacy = GfVpnV2Engine.configJson(listOf(six, four), nodes[0].legacyKey)
        val legacyFailure = assertThrows(IllegalStateException::class.java) { engine.start(legacy) }
        assertEquals("Нет доступных серверов gfVPN для выбранного режима", legacyFailure.message)
        assertEquals(0, runtimeLookups)

        val selected = GfVpnV2Engine.configJson(listOf(six, four), nodes[1].key)
        val selectedFailure = assertThrows(IllegalStateException::class.java) { engine.start(selected) }
        assertTrue(selectedFailure.message.orEmpty().contains("Runtime singbox отсутствует в пакете"))
        assertEquals(1, runtimeLookups)
    }

    @Test
    fun `manual legacy selection does not trigger unrelated unrefreshed subscription`() {
        val manual = link("192.0.2.20/32")
        val node = GfVpnShareLinks.parse(manual)
        var fetches = 0
        val controller =
            DesktopGfVpnController(
                store = DesktopGfVpnSettingsStore(directory.resolve("gf.json")),
                catalog =
                GfVpnV2Catalog(
                    GfVpnSubscriptionSource { _, _ ->
                        fetches++
                        error("Unexpected fetch")
                    },
                    GfVpnBackendSource { _, _ -> error("Unexpected fetch") },
                ),
                runtime = {
                    GfVpnV2Runtime(
                        resourceOpener = { ByteArrayInputStream(byteArrayOf(1)) },
                        createWorkspace = { error("Planning must not start a process") },
                        osName = "Linux",
                        architecture = "amd64",
                    )
                },
                resolveIpv4 = { hosts -> hosts.associateWith { listOf("192.0.2.10") } },
            )
        val settings =
            GfVpnV2Settings(
                manualLinks = manual,
                subscriptionUrls = listOf("https://fixture.invalid/subscription"),
                selection = node.legacyKey,
            )
        assertTrue(controller.prepareStart(settings, ipv6Enabled = false).isSuccess)
        assertEquals(0, fetches)
    }

    @Test
    fun `diagnostic descriptions never include profile credentials or private subscription sources`() {
        val node =
            GfVpnNode(
                protocol = GfVpnProtocol.TROJAN,
                name = "private-display-name",
                host = "private-host.invalid",
                port = 443,
                secret = "fixture-private-secret",
                link = "trojan://fixture-private-secret@private-host.invalid:443",
            )
        val cached = GfVpnCachedLink(node.link, "https://fixture.invalid/private-source")
        assertEquals("GfVpnNode(protocol=TROJAN, <redacted>)", node.toString())
        assertEquals("GfVpnCachedLink(<redacted>)", cached.toString())
        assertFalse(listOf(node, cached).toString().contains("private-"))
    }
}
