package ru.ozero.desktop.engines.gfvpn

import java.io.IOException
import java.util.concurrent.CancellationException
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GfVpnV2CatalogTest {
    private val uuid = "b831381d-6324-4d53-ad4f-8cda48b30811"
    private val manual = "vless://$uuid@m.example:443?security=tls#🇩🇪 Manual"
    private val subLink = "trojan://pw@s.example:443#Sub"
    private val backendLink = "hy2://pw@b.example:443#Backend"

    private fun catalog(subFails: Boolean = false, backendFails: Boolean = false) = GfVpnV2Catalog(
        GfVpnSubscriptionSource { _, _ -> if (subFails) throw IOException("offline") else subLink },
        GfVpnBackendSource { _, headers ->
            if (backendFails) throw IOException("401")
            assertEquals("key", headers["apikey"])
            "[{\"link\":\"$backendLink\",\"country\":\"nl\"}]"
        },
    )

    @Test
    fun mergesManualAndRefreshedSourcesAndBuildsEngineConfig() {
        val settings = GfVpnV2Settings(
            manualLinks = manual + "\n" + manual,
            subscriptionUrls = listOf("https://sub.example/a", " "),
            backendSpec = "https://api.example/get_config",
            backendApiKey = "key",
            selection = "country:NL",
        )
        val result = catalog().refresh(settings, nowMs = 42)
        assertTrue(result.errors.isEmpty())
        assertEquals(42, result.settings.lastRefreshMs)
        val nodes = catalog().nodes(result.settings)
        assertEquals(listOf("🇩🇪 Manual", "Sub", "Backend"), nodes.map { it.name })
        assertEquals("NL", nodes.last().country)
        val config = JSONObject(catalog().engineConfig(result.settings)!!)
        assertEquals(3, config.getJSONArray("links").length())
        assertEquals("country:NL", config.getString("selection"))
        val engine = GfVpnV2Engine({ null }, java.nio.file.Path.of("unused"))
        val (decoded, selection) = engine.parseConfig(config.toString())
        assertEquals(listOf("Backend"), GfVpnNodeSelector.filter(decoded, selection).map { it.name })
        assertEquals(listOf("m.example", "s.example", "b.example"), catalog().upstreamHosts(result.settings))
        assertEquals("GfVpnV2Settings(<redacted>)", settings.toString())
    }

    @Test
    fun failedSourcesKeepPreviousNodesAndReportErrors() {
        val previous = GfVpnV2Settings(
            subscriptionUrls = listOf("https://sub.example/a"),
            backendSpec = "https://api.example/get_config",
            cachedLinks = listOf(
                GfVpnCachedLink(subLink, GfVpnV2Catalog.SUBSCRIPTION + "https://sub.example/a"),
                GfVpnCachedLink(backendLink, GfVpnV2Catalog.BACKEND, "FI"),
                GfVpnCachedLink("broken://x", GfVpnV2Catalog.BACKEND),
            ),
        )
        val result = catalog(subFails = true, backendFails = true).refresh(previous, 1)
        assertEquals(2, result.errors.size)
        assertEquals("Подписка 1: не удалось загрузить серверы", result.errors[0])
        assertEquals("get_config: не удалось загрузить серверы", result.errors[1])
        assertEquals(previous.cachedLinks, result.settings.cachedLinks)
        assertEquals(listOf("Sub", "Backend"), catalog().nodes(result.settings).map { it.name })
        assertEquals("FI", catalog().nodes(result.settings).last().country)
    }

    @Test
    fun removedOrInvalidSourcesCannotContributeCachedEndpoints() {
        val valid = "https://sub.example/a"
        val invalid = "http://sub.example/invalid"
        val settings = GfVpnV2Settings(
            subscriptionUrls = listOf(valid, invalid),
            backendSpec = "invalid",
            cachedLinks = listOf(
                GfVpnCachedLink(subLink, GfVpnV2Catalog.SUBSCRIPTION + valid),
                GfVpnCachedLink(manual, GfVpnV2Catalog.SUBSCRIPTION + "https://sub.example/removed"),
                GfVpnCachedLink(manual, GfVpnV2Catalog.SUBSCRIPTION + invalid),
                GfVpnCachedLink(backendLink, GfVpnV2Catalog.BACKEND, "FI"),
            ),
        )
        assertEquals(listOf("Sub"), catalog().nodes(settings).map { it.name })
        assertEquals(listOf("s.example"), catalog().upstreamHosts(settings))
        val removed = settings.copy(subscriptionUrls = emptyList(), backendSpec = "")
        assertTrue(catalog().nodes(removed).isEmpty())
        assertNull(catalog().engineConfig(removed))
    }

    @Test
    fun emptySettingsHaveNoConfig() {
        assertNull(catalog().engineConfig(GfVpnV2Settings()))
        val expected = GfVpnRefreshResult(GfVpnV2Settings(lastRefreshMs = 5), emptyList())
        assertEquals(expected, catalog().refresh(GfVpnV2Settings(), 5))
        val generic = GfVpnV2Catalog(GfVpnSubscriptionSource { _, _ -> throw IllegalStateException() })
        val errors = generic.refresh(GfVpnV2Settings(subscriptionUrls = listOf("https://x.example")), 1).errors
        assertEquals("Подписка 1: не удалось загрузить серверы", errors.single())
    }

    @Test
    fun interruptedBackendRefreshDoesNotTryMirrorOrPublishStaleResult() {
        var requests = 0
        val backend = GfVpnBackendSource { _, _ ->
            requests++
            Thread.currentThread().interrupt()
            throw IOException("interrupted")
        }
        val settings = GfVpnV2Settings(backendSpec = "https://primary.example/cfg;mirror.example")
        try {
            assertThrows(CancellationException::class.java) {
                GfVpnV2Catalog(backend = backend).refresh(settings, 42)
            }
            assertEquals(1, requests)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun refreshPassesIpv4OnlyModeToBothSources() {
        val modes = mutableListOf<Boolean>()
        val http = object : GfVpnHttpGet {
            override fun get(uri: java.net.URI, headers: Map<String, String>): String = error("Mode required")

            override fun get(uri: java.net.URI, headers: Map<String, String>, ipv6Enabled: Boolean): String {
                modes += ipv6Enabled
                return "vless://b831381d-6324-4d53-ad4f-8cda48b30811@node.example:443?security=tls"
            }
        }
        val catalog = GfVpnV2Catalog(GfVpnSubscriptionSource(http), GfVpnBackendSource(http))
        val settings = GfVpnV2Settings(
            subscriptionUrls = listOf("https://sub.example"),
            backendSpec = "https://backend.example",
        )
        assertTrue(catalog.refresh(settings, 42, ipv6Enabled = false).errors.isEmpty())
        assertEquals(listOf(false, false), modes)
    }
}
