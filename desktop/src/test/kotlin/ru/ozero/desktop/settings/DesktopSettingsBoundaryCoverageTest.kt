package ru.ozero.desktop.settings

import java.io.ByteArrayInputStream
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.gfvpn.GfVpnBackendSource
import ru.ozero.desktop.engines.gfvpn.GfVpnSubscriptionSource
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Catalog
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings

class DesktopSettingsBoundaryCoverageTest {
    @TempDir
    lateinit var directory: Path

    private fun wireguard(address: String): String {
        val privateFixture = Base64.getEncoder().encodeToString(ByteArray(32) { 3 })
        val peerFixture = Base64.getEncoder().encodeToString(ByteArray(32) { 4 })
        fun encode(s: String) = URLEncoder.encode(s, Charsets.UTF_8)
        return "wg://wg.example.invalid:2408?pk=${encode(privateFixture)}" +
            "&peer_pk=${encode(peerFixture)}&address=${encode(address)}"
    }

    @Test
    fun `IPv4 only plan omits IPv6 only WireGuard candidates before resolving endpoints`() {
        val requests = mutableListOf<List<String>>()
        val controller = DesktopGfVpnController(
            store = DesktopGfVpnSettingsStore(directory.resolve("gf.json")),
            runtime = {
                GfVpnV2Runtime(
                    resourceOpener = { ByteArrayInputStream(byteArrayOf(1)) },
                    createWorkspace = { error("Planning must not start a runtime") },
                    osName = "Linux",
                    architecture = "amd64",
                )
            },
            catalog = GfVpnV2Catalog(
                GfVpnSubscriptionSource { _, _ -> error("Unexpected fetch") },
                GfVpnBackendSource { _, _ -> error("Unexpected fetch") },
            ),
            resolveIpv4 = { hosts ->
                requests += hosts
                hosts.associateWith { listOf("192.0.2.10") }
            },
        )
        val ipv6 = wireguard("2001:db8::1/128")
        val ipv4 = wireguard("192.0.2.20/32").replace("wg.example.invalid", "wg4.example.invalid")
        val proxy = "trojan://fixture@proxy.example.invalid:443#Fixture"
        val v6Only = controller.prepareStart(
            GfVpnV2Settings(manualLinks = ipv6, subscriptionUrls = listOf(" ")),
            ipv6Enabled = false,
        )
        assertTrue(v6Only.isFailure)
        assertEquals("Нет серверов gfVPN для выбранного режима IP.", v6Only.exceptionOrNull()?.message)
        assertTrue(requests.isEmpty(), "An IPv6-only candidate must be rejected before endpoint resolution")
        val mixed = controller.prepareStart(
            GfVpnV2Settings(manualLinks = "$ipv6\n$ipv4\n$proxy"),
            ipv6Enabled = false,
        ).getOrThrow()
        assertEquals(listOf("wg4.example.invalid", "proxy.example.invalid"), requests.last())
        assertEquals(listOf("192.0.2.10"), mixed.upstreamHosts)
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `Windows simulated registration preserves malformed absolute command and accepts rooted old install`() {
        val launcher = Files.writeString(directory.resolve("Ozero"), "fixture")
        Files.setPosixFilePermissions(launcher, PosixFilePermissions.fromString("rwx------"))
        val registry = LocalRunRegistry()
        val manager = DesktopAutoStartManager("Windows", { launcher }, windowsRunRegistry = registry)
        for (custom in listOf("\"\"", "\"C:Ozero.exe\"", "\"1:\\Ozero.exe\"", "\"C!\\Ozero.exe\"")) {
            registry.value = custom
            assertFalse(manager.isRegisteredForCurrentLauncher())
            manager.enable()
            assertEquals(custom, registry.value)
        }
        registry.value = "\"/old/Ozero.exe\""
        manager.enable()
        assertEquals("\"$launcher\"", registry.value)
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `XDG relocation handles carriage return in canonical entry and preserves unrelated sections`() {
        val old = Files.createDirectory(directory.resolve("old\rcarriage"))
        var launcher = Files.writeString(old.resolve("Ozero"), "fixture")
        Files.setPosixFilePermissions(launcher, PosixFilePermissions.fromString("rwx------"))
        val manager = DesktopAutoStartManager("Linux", { launcher }, { directory })
        manager.enable()
        val entry = directory.resolve("autostart/ozero.desktop")
        val baseline = Files.readString(entry)
        assertTrue(baseline.contains("\\r"))
        launcher = Files.move(launcher, directory.resolve("Ozero"))
        manager.enable()
        assertTrue(manager.isRegisteredForCurrentLauncher())
        Files.writeString(entry, "[Other Entry]\nX-Ozero-Managed=true\n")
        assertFalse(manager.isEnabled())
        assertFalse(manager.isRegisteredForCurrentLauncher())
    }

    @Test
    fun `diagnostic handling rejects malformed authority without revealing host or user path`() {
        val raw = "bad=https://fixture_invalid/path; file=fixture:///" +
            "private-looking-name; value=trojan://placeholder@host.invalid:443"
        val output = DesktopLogStore.sanitizeNetworkOutput(raw)
        assertFalse(output.contains("fixture_invalid"))
        assertFalse(output.contains("private-looking-name"))
        assertFalse(output.contains("placeholder"))
        assertTrue(output.contains("<redacted-uri>"))
    }

    private class LocalRunRegistry : WindowsRunRegistry {
        var value: String? = null
        override fun put(name: String, command: String) {
            value = command
        }
        override fun remove(name: String) {
            value = null
        }
        override fun contains(name: String) = value != null
        override fun get(name: String) = value
    }
}
