package ru.ozero.desktop.engines.gfvpn

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GfVpnV2CatalogIdentityTest : GfVpnV2CatalogFixtures() {
    @Test
    fun xhttpVariantsRemainDistinctAndLegacySelectionNeverChoosesAmbiguously() {
        val first = "vless://$uuid@x.example:443?type=xhttp&mode=packet-up#same"
        val second = "vless://$uuid@x.example:443?type=xhttp&mode=stream-up" +
            "&extra=%7B%22noSSEHeader%22%3Atrue%7D#same"
        val nodes = GfVpnV2Catalog().startNodes(GfVpnV2Settings(manualLinks = "$first\n$second"))
        assertEquals(2, nodes.size)
        assertFalse(nodes[0].key == nodes[1].key)
        assertFalse(nodes[1].key.contains("noSSEHeader"))
        assertEquals(nodes[0].key, GfVpnNodeSelector.canonicalSelection(listOf(nodes[0]), nodes[0].legacyKey))
        assertTrue(GfVpnNodeSelector.filter(nodes, nodes[0].legacyKey).isEmpty())
        val tcp = GfVpnShareLinks.parse("vless://$uuid@x.example:443?type=tcp#same")
        assertTrue(GfVpnNodeSelector.filter(listOf(tcp, nodes[0]), nodes[0].legacyKey).isEmpty())
        assertEquals(1, GfVpnNodeSelector.filter(nodes, nodes[1].key).size)
        val credentials = ru.ozero.desktop.vpn.core.SocksCredentials("u", "p")
        val runtime = JSONObject(GfVpnRuntimeConfigs.xray(nodes[1], 1080, credentials))
        assertTrue(
            runtime.getJSONArray("outbounds").getJSONObject(0).getJSONObject("streamSettings")
                .getJSONObject("xhttpSettings").getBoolean("noSSEHeader"),
        )
    }

    @Test
    fun xhttpIdentityIncludesConnectionParametersAndCredentials() {
        val base = "vless://$uuid@x.example:443?type=xhttp&security=tls#same"
        val variants = listOf(
            base, base.replace("#same", "&path=%2Fa#same"), base.replace("#same", "&host=cdn.example#same"),
            base.replace("security=tls", "security=none"), base.replace("#same", "&sni=cdn.example#same"),
            base.replace(uuid, "f831381d-6324-4d53-ad4f-8cda48b30811"),
        )
        val nodes = GfVpnV2Catalog().startNodes(GfVpnV2Settings(manualLinks = variants.joinToString("\n")))
        assertEquals(variants.size, nodes.size)
        assertEquals(variants.size, nodes.map { it.key }.distinct().size)
        assertTrue(nodes.none { it.key.contains(uuid) })
    }

    @Test
    fun defaultAndExplicitAutoHaveSameXhttpIdentity() {
        val implicit = "vless://$uuid@x.example:443?type=xhttp#same"
        val explicit = "vless://$uuid@x.example:443?type=xhttp&mode=auto#same"
        assertEquals(GfVpnShareLinks.parse(implicit).key, GfVpnShareLinks.parse(explicit).key)
    }

    @Test
    fun xhttpRenamePreservesSelectionAndMigratesOldKeys() {
        val first = GfVpnShareLinks.parse("vless://$uuid@x.example:443?type=xhttp#old")
        val renamed = GfVpnShareLinks.parse("vless://$uuid@x.example:443?type=xhttp#new")
        assertEquals(first.key, renamed.key)
        assertEquals(listOf(renamed), GfVpnNodeSelector.filter(listOf(renamed), first.key))
        assertEquals(first.key, GfVpnNodeSelector.canonicalSelection(listOf(first), first.legacyKey))
        val oldXhttpKey = first.legacyKey + ":xh:" + first.key.substringAfterLast(":xh:")
        assertEquals(first.key, GfVpnNodeSelector.canonicalSelection(listOf(first), oldXhttpKey))
        assertEquals(renamed.key, GfVpnNodeSelector.canonicalSelection(listOf(renamed), oldXhttpKey))
    }

    @Test
    fun legacySelectionRemainsAmbiguousAcrossSourceAndLimitBoundary() {
        val first = "vless://$uuid@x.example:443?type=xhttp&mode=packet-up#same"
        val second = "vless://$uuid@x.example:443?type=xhttp&mode=stream-up#same"
        val filler = (1 until GfVpnShareLinks.MAX_NODES).joinToString("\n") { "trojan://pw@h$it.example:443#n" }
        val source = GfVpnV2Catalog.SUBSCRIPTION + "https://sub.example/a"
        val selection = GfVpnShareLinks.parse(first).legacyKey
        val settings = GfVpnV2Settings(
            manualLinks = "$first\n$filler", subscriptionUrls = listOf("https://sub.example/a"),
            cachedLinks = listOf(GfVpnCachedLink(second, source)), selection = selection,
        )
        assertTrue(GfVpnV2Catalog().startNodes(settings).isEmpty())
    }
}
