package ru.ozero.desktop.engines.gfvpn

import java.io.IOException
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GfVpnV2CatalogSnapshotTest : GfVpnV2CatalogFixtures() {
    @Test
    fun malformedMixedSnapshotKeepsLastCache() {
        val url = "https://sub.example/a"
        val old = GfVpnCachedLink(subLink, GfVpnV2Catalog.SUBSCRIPTION + url)
        val invalid = "vless://$uuid@broken:443?type=xhttp&mode"
        val catalog = GfVpnV2Catalog(GfVpnSubscriptionSource { _, _ -> "$manual\n$invalid" })
        val result = catalog.refresh(GfVpnV2Settings(subscriptionUrls = listOf(url), cachedLinks = listOf(old)), 42)
        assertEquals(listOf(old), result.settings.cachedLinks)
        assertTrue(result.errors.isNotEmpty())
    }

    @Test
    fun smallerReorderedSnapshotRequiresConfirmation() {
        val url = "https://sub.example/a"
        val source = GfVpnV2Catalog.SUBSCRIPTION + url
        val previous = (1..15).map { "trojan://pw@h$it.example:443#node" }
        val cached = previous.map { GfVpnCachedLink(it, source) }
        var requests = 0
        val catalog = GfVpnV2Catalog(
            GfVpnSubscriptionSource { _, _ ->
                requests++
                if (requests == 1) previous.drop(5).reversed().joinToString("\n") else throw IOException("offline")
            },
        )
        val result = catalog.refresh(GfVpnV2Settings(subscriptionUrls = listOf(url), cachedLinks = cached), 42)
        assertEquals(2, requests)
        assertEquals(cached, result.settings.cachedLinks)
        assertTrue(result.errors.isNotEmpty())
    }

    @Test
    fun smallerSnapshotWithChangedSniRequiresConfirmation() {
        val url = "https://sub.example/a"
        val source = GfVpnV2Catalog.SUBSCRIPTION + url
        val first = "vless://$uuid@x.example:443?type=xhttp&sni=old.example#node"
        val cached = listOf(first, subLink).map { GfVpnCachedLink(it, source) }
        var requests = 0
        val catalog = GfVpnV2Catalog(
            GfVpnSubscriptionSource { _, _ ->
                requests++
                if (requests == 1) first.replace("old.example", "new.example") else throw IOException("offline")
            },
        )
        val result = catalog.refresh(GfVpnV2Settings(subscriptionUrls = listOf(url), cachedLinks = cached), 42)
        assertEquals(2, requests)
        assertEquals(cached, result.settings.cachedLinks)
        assertTrue(result.errors.isNotEmpty())
    }

    @Test
    fun repeatedShortWorkingPrefixWithUnsupportedXhttpReplacesPreviousCache() {
        val url = "https://sub.example/a"
        val source = GfVpnV2Catalog.SUBSCRIPTION + url
        val previous = (1..772).map { "trojan://pw@h$it.example:443#node" }
        val cached = previous.map { GfVpnCachedLink(it, source) }
        val unsupported = "vless://$uuid@x.example:443?type=xhttp&extra=%7B%22unknown%22%3Atrue%7D"
        val response = (previous.take(12) + unsupported).joinToString("\n")
        var requests = 0
        val catalog = GfVpnV2Catalog(
            GfVpnSubscriptionSource { _, _ ->
                requests++
                response
            },
        )
        val settings = GfVpnV2Settings(subscriptionUrls = listOf(url), cachedLinks = cached)
        val result = catalog.refresh(settings, 42)
        assertEquals(2, requests)
        assertEquals(previous.take(12) + unsupported, result.settings.cachedLinks.map { it.link })
        assertTrue(result.errors.isEmpty())
    }

    @Test
    fun subscriptionConfirmationRequestsFreshResponse() {
        val url = "https://sub.example/a"
        val source = GfVpnV2Catalog.SUBSCRIPTION + url
        val previous = listOf(subLink, manual)
        val headers = mutableListOf<Map<String, String>>()
        val catalog = GfVpnV2Catalog(
            GfVpnSubscriptionSource { _, requestHeaders ->
                headers += requestHeaders
                subLink
            },
        )
        val settings = GfVpnV2Settings(
            subscriptionUrls = listOf(url),
            cachedLinks = previous.map { GfVpnCachedLink(it, source) },
        )
        val result = catalog.refresh(settings, 42)
        assertEquals(listOf(null, "no-cache"), headers.map { it["Cache-Control"] })
        assertEquals(listOf(subLink), result.settings.cachedLinks.map { it.link })
    }

    @Test
    fun backendConfirmationRequestsFreshResponseIncludingMirrorAndCredentials() {
        val previous = listOf(subLink, manual)
        val headers = mutableListOf<Map<String, String>>()
        val backend = GfVpnBackendSource { uri, requestHeaders ->
            headers += requestHeaders
            if (uri.host == "primary.example" && headers.size > 1) throw IOException("offline")
            subLink
        }
        val settings = GfVpnV2Settings(
            backendSpec = "https://primary.example/config;mirror.example",
            backendApiKey = "test-key",
            cachedLinks = previous.map { GfVpnCachedLink(it, GfVpnV2Catalog.BACKEND) },
        )
        val result = GfVpnV2Catalog(backend = backend).refresh(settings, 42)
        assertEquals(listOf(null, "no-cache", "no-cache"), headers.map { it["Cache-Control"] })
        assertTrue(headers.all { it["apikey"] == "test-key" && it["Authorization"] == "Bearer test-key" })
        assertEquals(listOf(subLink), result.settings.cachedLinks.map { it.link })
    }

    @Test
    fun unconfirmedShortSnapshotKeepsPreviousCache() {
        val url = "https://sub.example/a"
        val source = GfVpnV2Catalog.SUBSCRIPTION + url
        val previous = (1..15).map { "trojan://pw@h$it.example:443#node" }
        val cached = previous.map { GfVpnCachedLink(it, source) }
        val settings = GfVpnV2Settings(subscriptionUrls = listOf(url), cachedLinks = cached)
        for (second in listOf(previous.take(1).joinToString("\n"), "", null)) {
            var requests = 0
            val catalog = GfVpnV2Catalog(
                GfVpnSubscriptionSource { _, _ ->
                    requests++
                    if (requests == 1) previous.take(2).joinToString("\n") else second ?: throw IOException("offline")
                },
            )
            val result = catalog.refresh(settings, 42)
            assertEquals(2, requests)
            assertEquals(cached, result.settings.cachedLinks)
            assertTrue(result.errors.isNotEmpty())
        }
    }

    @Test
    fun confirmationMustIncludeSameUnsupportedLinks() {
        val url = "https://sub.example/a"
        val source = GfVpnV2Catalog.SUBSCRIPTION + url
        val previous = listOf(subLink, manual)
        val cached = previous.map { GfVpnCachedLink(it, source) }
        val unsupported = "vless://$uuid@x.example:443?type=xhttp&extra=%7B%22unknown%22%3Atrue%7D"
        var requests = 0
        val catalog = GfVpnV2Catalog(
            GfVpnSubscriptionSource { _, _ ->
                requests++
                if (requests == 1) "$subLink\n$unsupported" else subLink
            },
        )
        val result = catalog.refresh(GfVpnV2Settings(subscriptionUrls = listOf(url), cachedLinks = cached), 42)
        assertEquals(2, requests)
        assertEquals(cached, result.settings.cachedLinks)
        assertTrue(result.errors.isNotEmpty())
    }

    @Test
    fun duplicateProfilesDoNotFillStorageBeforeDistinctWorkingNode() {
        val url = "https://sub.example/a"
        val duplicates = (0 until GfVpnShareLinks.MAX_NODES).joinToString("\n") {
            "trojan://pw@s.example:443?unused=$it#Sub"
        }
        val catalog = GfVpnV2Catalog(GfVpnSubscriptionSource { _, _ -> "$duplicates\n$manual" })
        val result = catalog.refresh(GfVpnV2Settings(subscriptionUrls = listOf(url)), 42)
        assertTrue(result.settings.cachedLinks.any { it.link == manual })
    }

    @Test
    fun unsupportedOnlySnapshotKeepsWorkingCache() {
        val url = "https://sub.example/a"
        val old = GfVpnCachedLink(subLink, GfVpnV2Catalog.SUBSCRIPTION + url)
        val unsupported = "vless://$uuid@x.example:443?type=xhttp&extra=%7B%22unknown%22%3Atrue%7D"
        val catalog = GfVpnV2Catalog(GfVpnSubscriptionSource { _, _ -> unsupported })
        val settings = GfVpnV2Settings(subscriptionUrls = listOf(url), cachedLinks = listOf(old))
        val result = catalog.refresh(settings, 42)
        assertEquals(listOf(old), result.settings.cachedLinks)
        assertTrue(result.errors.isNotEmpty())
    }

    @Test
    fun unsupportedOnlyBackendSnapshotKeepsWorkingCache() {
        val old = GfVpnCachedLink(backendLink, GfVpnV2Catalog.BACKEND)
        val unsupported = "vless://$uuid@x.example:443?type=xhttp&extra=%7B%22unknown%22%3Atrue%7D"
        val response = org.json.JSONArray().put(JSONObject().put("link", unsupported)).toString()
        val catalog = GfVpnV2Catalog(backend = GfVpnBackendSource { _, _ -> response })
        val settings = GfVpnV2Settings(backendSpec = "https://backend.example/config", cachedLinks = listOf(old))
        val result = catalog.refresh(settings, 42)
        assertEquals(listOf(old), result.settings.cachedLinks)
        assertTrue(result.errors.isNotEmpty())
    }

    @Test
    fun unsupportedProfilesDoNotDisplaceWorkingBackendNode() {
        val response = org.json.JSONArray()
        repeat(GfVpnShareLinks.MAX_NODES) { index ->
            val link = "vless://$uuid@x$index.example:443?type=xhttp&extra=%7B%22unknown%22%3Atrue%7D"
            response.put(JSONObject().put("link", link))
        }
        response.put(JSONObject().put("link", backendLink))
        val catalog = GfVpnV2Catalog(backend = GfVpnBackendSource { _, _ -> response.toString() })
        val result = catalog.refresh(GfVpnV2Settings(backendSpec = "https://backend.example/config"), 42)
        assertTrue(result.settings.cachedLinks.any { it.link == backendLink })
    }

    @Test
    fun malformedMixedBackendSnapshotKeepsLastCache() {
        val old = GfVpnCachedLink(subLink, GfVpnV2Catalog.BACKEND)
        val invalid = "vless://$uuid@broken:443?type=xhttp&mode"
        val response = org.json.JSONArray().put(JSONObject().put("link", backendLink))
            .put(JSONObject().put("link", invalid)).toString()
        val catalog = GfVpnV2Catalog(backend = GfVpnBackendSource { _, _ -> response })
        val settings = GfVpnV2Settings(backendSpec = "https://backend.example/config", cachedLinks = listOf(old))
        val result = catalog.refresh(settings, 42)
        assertEquals(listOf(old), result.settings.cachedLinks)
        assertTrue(result.errors.isNotEmpty())
    }

    @Test
    fun unsupportedOrdinaryLinkDoesNotBlockSubscriptionRefresh() {
        val url = "https://sub.example/a"
        val old = GfVpnCachedLink(subLink, GfVpnV2Catalog.SUBSCRIPTION + url)
        val unsupported = "vless://$uuid@x.example:443?encryption=custom"
        val catalog = GfVpnV2Catalog(GfVpnSubscriptionSource { _, _ -> "$unsupported\n$manual" })
        val settings = GfVpnV2Settings(subscriptionUrls = listOf(url), cachedLinks = listOf(old))
        val result = catalog.refresh(settings, 42)
        assertTrue(result.errors.isEmpty())
        assertEquals(listOf(manual), result.settings.cachedLinks.map { it.link })
    }

    @Test
    fun unsupportedOrdinaryLinkDoesNotBlockBackendRefresh() {
        val unsupported = "vless://$uuid@x.example:443?encryption=custom"
        val response = org.json.JSONArray().put(JSONObject().put("link", unsupported))
            .put(JSONObject().put("link", backendLink)).toString()
        val catalog = GfVpnV2Catalog(backend = GfVpnBackendSource { _, _ -> response })
        val old = GfVpnCachedLink(subLink, GfVpnV2Catalog.BACKEND)
        val settings = GfVpnV2Settings(backendSpec = "https://backend.example/config", cachedLinks = listOf(old))
        val result = catalog.refresh(settings, 42)
        assertTrue(result.errors.isEmpty())
        assertEquals(listOf(backendLink), result.settings.cachedLinks.map { it.link })
    }

    @Test
    fun refreshStoresOnlyCurrentUnsupportedXhttpWithoutAdmittingIt() {
        val url = "https://sub.example/a"
        val unsupported = "vless://$uuid@x.example:443?type=xhttp&extra=%7B%22downloadSettings%22%3A%7B%7D%7D"
        val stored = GfVpnCachedLink(unsupported, GfVpnV2Catalog.SUBSCRIPTION + url)
        val currentUnsupported = "trojan://pw@new.example:443?type=xhttp" +
            "&extra=%7B%22downloadSettings%22%3A%7B%7D%7D"
        val catalogue = GfVpnV2Catalog(GfVpnSubscriptionSource { _, _ -> "$subLink\n$currentUnsupported" })
        val settings = GfVpnV2Settings(subscriptionUrls = listOf(url), cachedLinks = listOf(stored))
        val result = catalogue.refresh(settings, 42)
        assertFalse(stored in result.settings.cachedLinks)
        assertTrue(result.settings.cachedLinks.any { it.link == currentUnsupported })
        assertEquals(listOf(subLink), catalogue.nodes(result.settings).map { it.link })
        assertEquals(listOf(subLink), catalogue.startNodes(result.settings).map { it.link })
    }

    @Test
    fun backendSnapshotStoresUnsupportedXhttpButDoesNotRunIt() {
        val unsupported = "vmess://$uuid@x.example:443?type=xhttp&extra=%7B%22downloadSettings%22%3A%7B%7D%7D"
        val response = org.json.JSONArray().put(JSONObject().put("link", backendLink))
            .put(JSONObject().put("link", unsupported)).toString()
        val catalogue = GfVpnV2Catalog(backend = GfVpnBackendSource { _, _ -> response })
        val settings = GfVpnV2Settings(backendSpec = "https://backend.example/config")
        val result = catalogue.refresh(settings, 42)
        assertTrue(result.settings.cachedLinks.any { it.link == unsupported })
        assertEquals(listOf(backendLink), catalogue.startNodes(result.settings).map { it.link })
    }

    @Test
    fun backendMixedSnapshotIgnoresUnknownSchemesAndUpdatesCache() {
        val response = org.json.JSONArray().put(JSONObject().put("link", backendLink))
            .put(JSONObject().put("link", "ss://unsupported@example.test:443")).toString()
        val catalogue = GfVpnV2Catalog(backend = GfVpnBackendSource { _, _ -> response })
        val settings = GfVpnV2Settings(backendSpec = "https://backend.example/config")
        val result = catalogue.refresh(settings, 42)
        assertTrue(result.errors.isEmpty())
        assertEquals(listOf(backendLink), result.settings.cachedLinks.map { it.link })
    }
}
