package ru.ozero.enginewarp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DnsPresetsTest {

    @Test
    fun `all supported presets keep their ids and server lists`() {
        assertEquals(
            listOf(
                DnsPreset(
                    "cf",
                    "Cloudflare",
                    listOf("1.1.1.1", "1.0.0.1", "2606:4700:4700::1111", "2606:4700:4700::1001"),
                ),
                DnsPreset("cf_warp", "CF WARP", listOf("162.159.36.1", "162.159.46.1")),
                DnsPreset(
                    "google",
                    "Google",
                    listOf("8.8.8.8", "8.8.4.4", "2001:4860:4860::8888", "2001:4860:4860::8844"),
                ),
                DnsPreset("yandex", "Yandex", listOf("77.88.8.8", "77.88.8.1")),
                DnsPreset("adguard", "AdGuard", listOf("94.140.14.14", "94.140.15.15")),
                DnsPreset("quad9", "Quad9", listOf("9.9.9.9", "149.112.112.112")),
                DnsPreset(
                    "malw",
                    "dns.malw.link",
                    listOf("84.21.189.133", "2a12:bec4:1460:d5::2", "64.188.98.242", "2a01:ecc0:2c1:2::2"),
                ),
                DnsPreset(
                    "xbox_dns",
                    "xbox-dns.ru",
                    listOf("111.88.96.50", "111.88.96.51", "2a00:ab00:1233:26::50", "2a00:ab00:1233:26::51"),
                ),
                DnsPreset("astracat", "astracat", listOf("77.239.113.0", "108.165.164.201")),
                DnsPreset("geohide", "geohide", listOf("95.182.120.241", "45.155.204.190", "2a0c:9300:0:54::1")),
            ),
            DnsPresets.ALL,
        )
    }

    @Test
    fun `all presets have unique ids and nonempty fields with deduplicated servers`() {
        val presets = DnsPresets.ALL

        assertTrue(presets.isNotEmpty())
        assertEquals(presets.size, presets.map { it.id }.toSet().size)
        presets.forEach { preset ->
            assertTrue(preset.id.isNotBlank())
            assertTrue(preset.name.isNotBlank())
            assertTrue(preset.servers.isNotEmpty())
            assertTrue(preset.servers.all(String::isNotBlank))
            assertEquals(preset.servers.size, preset.servers.toSet().size, "Duplicate server in ${preset.id}")
        }
    }

    @Test
    fun `dns preset exposes components and supports copying with defaults`() {
        val preset = DnsPreset("custom", "Custom DNS", listOf("192.0.2.1", "2001:db8::1"))
        val (id, name, servers) = preset

        assertEquals("custom", id)
        assertEquals("Custom DNS", name)
        assertEquals(listOf("192.0.2.1", "2001:db8::1"), servers)
        assertEquals(preset, preset.copy())
        assertEquals("custom", preset.copy(name = "Other").id)
        assertEquals("Other", preset.copy(name = "Other").name)
        assertEquals(listOf("192.0.2.2"), preset.copy(servers = listOf("192.0.2.2")).servers)
    }

    @Test
    fun `dns preset equality uses all fields and has a readable representation`() {
        val preset = DnsPreset("custom", "Custom DNS", listOf("192.0.2.1"))
        val equalPreset = DnsPreset("custom", "Custom DNS", listOf("192.0.2.1"))

        assertEquals(preset, equalPreset)
        assertEquals(preset.hashCode(), equalPreset.hashCode())
        assertFalse(preset.equals("custom"))
        assertNotEquals(preset, preset.copy(id = "other"))
        assertNotEquals(preset, preset.copy(name = "Other"))
        assertNotEquals(preset, preset.copy(servers = listOf("192.0.2.2")))
        assertTrue(preset.toString().contains("custom"))
        assertTrue(preset.toString().contains("Custom DNS"))
        assertTrue(preset.toString().contains("192.0.2.1"))
    }

    @Test
    @Suppress("EqualsNullCall")
    fun `dns preset equals returns false for null`() {
        val preset = DnsPreset("custom", "Custom DNS", listOf("192.0.2.1"))

        assertFalse(preset.equals(null))
    }
}
