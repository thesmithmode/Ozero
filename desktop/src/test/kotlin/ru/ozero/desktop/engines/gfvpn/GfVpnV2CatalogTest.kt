package ru.ozero.desktop.engines.gfvpn

import java.io.IOException
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

open class GfVpnV2CatalogFixtures {
    protected val uuid = "b831381d-6324-4d53-ad4f-8cda48b30811"
    protected val manual = "vless://$uuid@m.example:443?security=tls#🇩🇪 Manual"
    protected val subLink = "trojan://pw@s.example:443#Sub"
    protected val backendLink = "hy2://pw@b.example:443#Backend"
}

class GfVpnV2CatalogTest : GfVpnV2CatalogFixtures() {


    private fun catalog(subFails: Boolean = false, backendFails: Boolean = false) = GfVpnV2Catalog(
        GfVpnSubscriptionSource { _, _ -> if (subFails) throw IOException("offline") else subLink },
        GfVpnBackendSource { _, headers ->
            if (backendFails) throw IOException("401")
            assertEquals("key", headers["apikey"])
            "[{\"link\":\"$backendLink\",\"country\":\"nl\"}]"
        },
    )

    @Test
    fun publicSourceUsesNoCredentialsAndDiscardsUnsafeTransportModes() {
        val unencrypted = "vless://$uuid@plain.example:443?security=none#Plain"
        val insecure = "trojan://pw@bad.example:443?allowInsecure=1#Bad"
        val safe = "trojan://pw@safe.example:443?security=tls#Safe"
        val calls = mutableListOf<String>()
        val catalogue = GfVpnV2Catalog(
            GfVpnSubscriptionSource { uri, headers ->
                calls += uri.toString()
                assertTrue(headers.isEmpty())
                listOf(unencrypted, insecure, safe).joinToString("\n")
            }
        )
        val input = GfVpnV2Settings(subscriptionUrls = listOf(GfVpnPublicSource.URL))
        val result = catalogue.refresh(input, nowMs = 42)
        assertTrue(result.errors.isEmpty())
        assertEquals(listOf(GfVpnPublicSource.URL), calls)
        assertEquals(listOf("Safe"), catalogue.nodes(result.settings).map { it.name })
        val poisoned = result.settings.copy(
            cachedLinks = result.settings.cachedLinks +
                GfVpnCachedLink(insecure, GfVpnPublicSource.CACHE_SOURCE)
        )
        assertEquals(listOf("Safe"), catalogue.nodes(poisoned).map { it.name })
    }

    @Test
    fun equivalentPawdroidUrlKeepsPublicFilteringOnFetchAndCacheReload() {
        val url = "https://RAW.GITHUBUSERCONTENT.COM:443/Pawdroid/Free-servers/main/sub"
        val unsafe = "trojan://pw@bad.example:443?allowInsecure=1#Bad"
        val safe = "trojan://pw@safe.example:443?security=tls#Safe"
        val source = GfVpnSubscriptionSource { _, _ -> "$unsafe\n$safe" }
        assertEquals(listOf(safe), source.fetch(url).map { it.link })
        val saved = GfVpnV2Settings(
            subscriptionUrls = listOf(url),
            cachedLinks = listOf(
                GfVpnCachedLink(unsafe, GfVpnV2Catalog.SUBSCRIPTION + url),
                GfVpnCachedLink(safe, GfVpnV2Catalog.SUBSCRIPTION + url),
            ),
        )
        assertEquals(listOf(safe), GfVpnV2Catalog().nodes(saved).map { it.link })
    }

    @Test
    fun cyberportalRefreshAndReloadKeepAdmissibleEntriesBesideOneInsecureEntry() {
        val publicUrl = "https://warp-gen.cyb-portal.org/CP-002"
        val accepted = "vless://$uuid@tls.example:443?security=tls#TLS"
        val rejected = "vless://$uuid@insecure.example:443?security=tls&allowInsecure=1#Insecure"
        val catalogue = GfVpnV2Catalog(
            GfVpnSubscriptionSource { uri, headers ->
                assertEquals(publicUrl, uri.toString())
                assertTrue(headers.isEmpty())
                "$accepted\n$rejected"
            },
        )
        val initial = GfVpnV2Settings(subscriptionUrls = listOf(publicUrl))
        val refreshed = catalogue.refresh(initial, nowMs = 42)

        assertTrue(refreshed.errors.isEmpty())
        assertEquals(listOf("TLS"), catalogue.nodes(refreshed.settings).map { it.name })
        val withRejectedCachedEntry = refreshed.settings.copy(
            cachedLinks = refreshed.settings.cachedLinks +
                GfVpnCachedLink(rejected, "sub:$publicUrl"),
        )
        assertEquals(listOf("TLS"), GfVpnV2Catalog().nodes(withRejectedCachedEntry).map { it.name })
        assertEquals(1, refreshed.settings.cachedLinks.size)
    }

    @Test
    fun publicSubscriptionFiltersBeforeDeduplicationAndNodeLimit() {
        val blocked = "trojan://pw@s.example:443?allowInsecure=1#Untrusted"
        val body = buildString {
            appendLine(blocked)
            repeat(GfVpnShareLinks.MAX_NODES) { index ->
                appendLine("vless://$uuid@$index.example:443?security=none")
            }
            appendLine(subLink)
        }
        val source = GfVpnSubscriptionSource { _, _ -> body }
        val nodes = source.fetch(GfVpnPublicSource.URL)
        assertEquals(listOf(subLink), nodes.map { it.link })
        assertFalse(nodes.single().insecure)
        assertEquals(GfVpnShareLinks.MAX_NODES, source.fetch("https://sub.example").size)
    }

    @Test
    fun publicVmessJsonRejectsDisabledCertificateVerificationOnRefreshAndReload() {
        fun vmess(flag: Any): String {
            val body = JSONObject().put("add", "vmess.example").put("port", 443).put("id", uuid)
                .put("ps", "VMess").put("tls", "tls").put("skip-cert-verify", flag)
            return "vmess://" + Base64.getEncoder().encodeToString(body.toString().toByteArray())
        }
        val insecure = vmess(true)
        val safe = vmess(false)
        val source = GfVpnSubscriptionSource { _, _ -> "$insecure\n$safe" }
        val catalog = GfVpnV2Catalog(source)
        val settings = GfVpnV2Settings(subscriptionUrls = listOf(GfVpnPublicSource.URL))
        val result = catalog.refresh(settings, nowMs = 42)

        assertTrue(result.errors.isEmpty())
        assertEquals(listOf(safe), catalog.nodes(result.settings).map { it.link })
        val poisoned = result.settings.copy(
            cachedLinks = listOf(
                GfVpnCachedLink(insecure, GfVpnPublicSource.CACHE_SOURCE),
                GfVpnCachedLink(safe, GfVpnPublicSource.CACHE_SOURCE),
            ),
        )
        assertEquals(listOf(safe), GfVpnV2Catalog().nodes(poisoned).map { it.link })
        assertTrue(GfVpnShareLinks.parse(vmess("true")).insecure)
    }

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
    fun repeatedUiReadsReuseParsedNodesAndSourceEditsInvalidateTheCache() {
        val url = "https://source.example/sub"
        val entries = (1..GfVpnShareLinks.MAX_NODES).map { index ->
            GfVpnCachedLink("trojan://pw@node$index.example:443#Node$index", "sub:$url")
        }.toMutableList()
        val settings = GfVpnV2Settings(subscriptionUrls = listOf(url), cachedLinks = entries)
        val catalogue = GfVpnV2Catalog()
        val first = catalogue.nodes(settings)
        assertEquals(GfVpnShareLinks.MAX_NODES, first.size)
        repeat(100) { assertSame(first, catalogue.nodes(settings)) }
        assertSame(first, catalogue.nodes(settings.copy(selection = first.last().key, lastRefreshMs = 123)))
        // Even callers that supplied mutable lists cannot keep stale nodes in the cache.
        entries.removeAt(entries.lastIndex)
        assertEquals(GfVpnShareLinks.MAX_NODES - 1, catalogue.nodes(settings).size)
        assertTrue(catalogue.nodes(settings.copy(subscriptionUrls = emptyList())).isEmpty())
        assertEquals(GfVpnShareLinks.MAX_NODES - 1, catalogue.nodes(settings).size)
    }

    @Test
    fun refreshCannotDisplaceAnExactSavedNodeStillPresentInAnotherSource() {
        val sourceA = "https://source-a.example/sub"
        val sourceB = "https://source-b.example/sub"
        var size = GfVpnShareLinks.MAX_NODES - 1
        val catalogue = GfVpnV2Catalog(
            GfVpnSubscriptionSource { uri, _ ->
                if (uri.host == "source-a.example") {
                    (1..size).joinToString("\n") { "trojan://pw@node$it.example:443#Node$it" }
                } else {
                    subLink
                }
            }
        )
        val settings = GfVpnV2Settings(subscriptionUrls = listOf(sourceA, sourceB))
        val initial = catalogue.refresh(settings, 1).settings
        val selected = catalogue.nodes(initial).last().key
        val configured = initial.copy(selection = selected)
        size++
        val refreshed = catalogue.refresh(configured, 2).settings
        val visible = catalogue.nodes(refreshed)
        assertEquals(GfVpnShareLinks.MAX_NODES, visible.size)
        assertEquals(selected, visible.last().key)
        assertSame(visible, catalogue.nodes(refreshed))
        val (decoded, selection) = GfVpnV2Engine({ null }, java.nio.file.Path.of("unused"))
            .parseConfig(checkNotNull(catalogue.engineConfig(refreshed)))
        assertEquals(selected, GfVpnNodeSelector.filter(decoded, selection).single().key)
        assertFalse(catalogue.nodes(refreshed.copy(selection = GfVpnNodeSelector.AUTO)).any { it.key == selected })
        val removed = refreshed.withEditedSources("", listOf(sourceA), "", "")
        assertFalse(catalogue.nodes(removed).any { it.key == selected })
    }

    @Test
    fun failedSourcesKeepPreviousNodesAndReportErrors() {
        val previous = GfVpnV2Settings(
            subscriptionUrls = listOf("https://sub.example/a"),
            backendSpec = "https://api.example/get_config",
            backendApiKey = "key",
            cachedLinks = listOf(
                GfVpnCachedLink(subLink, GfVpnV2Catalog.SUBSCRIPTION + "https://sub.example/a"),
                GfVpnCachedLink(backendLink, GfVpnV2Catalog.BACKEND, "FI"),
                GfVpnCachedLink("broken://x", GfVpnV2Catalog.BACKEND),
            ),
        )
        val result = catalog(subFails = true, backendFails = true).refresh(previous, 1)
        assertEquals(2, result.errors.size)
        assertEquals(GfVpnRefreshError.Subscription(1), result.errors[0])
        assertEquals(GfVpnRefreshError.Backend, result.errors[1])
        assertEquals(previous.cachedLinks, result.settings.cachedLinks)
        assertTrue(result.settings.lastRefreshIncomplete)
        assertEquals(setOf("sub:https://sub.example/a", GfVpnV2Catalog.BACKEND), result.failedSources)
        assertFalse(result.toString().contains("https://sub.example/a"))
        val recovered = catalog().refresh(result.settings, 2)
        assertFalse(recovered.settings.lastRefreshIncomplete)
        assertTrue(recovered.errors.isEmpty())
        assertTrue(recovered.failedSources.isEmpty())
        assertEquals(listOf("Sub", "Backend"), catalog().nodes(result.settings).map { it.name })
        assertEquals("FI", catalog().nodes(result.settings).last().country)
    }

    @Test
    fun invalidSourcesReportErrorsWithoutAcceleratingOtherSources() {
        val result = catalog().refresh(
            GfVpnV2Settings(subscriptionUrls = listOf("https://sub.example/a", "not-a-url"), backendSpec = "invalid"),
            1,
        )
        assertEquals(2, result.errors.size)
        assertFalse(result.settings.lastRefreshIncomplete)
        assertEquals(listOf("Sub"), catalog().nodes(result.settings).map { it.name })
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
        assertEquals(GfVpnRefreshError.Subscription(1), errors.single())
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
    fun independentSourcesRefreshConcurrentlyWithBoundedWorkersAndStableOrder() {
        val initial = CountDownLatch(4)
        val release = CountDownLatch(1)
        val fifth = CountDownLatch(1)
        val sources = (1..5).map { "https://source$it.example/sub" }
        val catalogue = GfVpnV2Catalog(
            GfVpnSubscriptionSource { uri, _ ->
                if (uri.host == "source5.example") {
                    fifth.countDown()
                } else {
                    initial.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                }
                "trojan://pw@${uri.host}:443#${uri.host}"
            }
        )
        val caller = Executors.newSingleThreadExecutor()
        try {
            val refresh = caller.submit<GfVpnRefreshResult> {
                catalogue.refresh(GfVpnV2Settings(subscriptionUrls = sources), 22)
            }
            assertTrue(initial.await(10, TimeUnit.SECONDS), "Four independent sources should already be loading")
            assertFalse(fifth.await(100, TimeUnit.MILLISECONDS), "The fifth request must wait for a worker")
            release.countDown()
            val result = refresh.get(10, TimeUnit.SECONDS)
            assertTrue(result.errors.isEmpty())
            assertEquals(
                sources.map {
                    GfVpnV2Catalog.SUBSCRIPTION + it
                },
                result.settings.cachedLinks.map { it.source }
            )
            assertEquals(22, result.settings.lastRefreshMs)
        } finally {
            release.countDown()
            caller.shutdownNow()
        }
    }

    @Test
    fun cancellingRefreshInterruptsAllInFlightSourcesAndDoesNotReturnPartialCache() {
        val entered = CountDownLatch(2)
        val finished = CountDownLatch(2)
        val release = CountDownLatch(1)
        val catalogue = GfVpnV2Catalog(
            GfVpnSubscriptionSource { _, _ ->
                entered.countDown()
                try {
                    check(release.await(10, TimeUnit.SECONDS))
                    subLink
                } catch (failure: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("interrupted", failure)
                } finally {
                    finished.countDown()
                }
            }
        )
        val outcome = AtomicReference<Throwable?>()
        val interrupted = AtomicBoolean()
        val caller = Thread {
            outcome.set(
                runCatching {
                    catalogue.refresh(
                        GfVpnV2Settings(subscriptionUrls = listOf("https://one.example", "https://two.example")), 22,
                    )
                }.exceptionOrNull()
            )
            interrupted.set(Thread.currentThread().isInterrupted)
        }
        try {
            caller.start()
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            caller.interrupt()
            caller.join(10_000)
            assertFalse(caller.isAlive)
            assertTrue(outcome.get() is CancellationException)
            assertTrue(interrupted.get())
            assertTrue(finished.await(10, TimeUnit.SECONDS), "Both source workers must be interrupted")
        } finally {
            release.countDown()
            caller.interrupt()
            caller.join(10_000)
        }
    }

    @Test
    fun cancelledSourceCancelsOtherSourcesWithoutWaitingForTheirTimeout() {
        val entered = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val catalogue = GfVpnV2Catalog(
            GfVpnSubscriptionSource { uri, _ ->
                if (uri.host == "cancel.example") {
                    check(entered.await(10, TimeUnit.SECONDS))
                    throw CancellationException("source cancelled")
                }
                entered.countDown()
                try {
                    check(release.await(10, TimeUnit.SECONDS))
                    subLink
                } catch (failure: InterruptedException) {
                    interrupted.countDown()
                    Thread.currentThread().interrupt()
                    throw IOException("interrupted", failure)
                }
            }
        )
        try {
            val failure = assertThrows(CancellationException::class.java) {
                catalogue.refresh(
                    GfVpnV2Settings(subscriptionUrls = listOf("https://slow.example", "https://cancel.example")), 22,
                )
            }
            assertEquals("source cancelled", failure.message)
            assertTrue(interrupted.await(10, TimeUnit.SECONDS))
        } finally {
            release.countDown()
        }
    }

    @Test
    fun refreshPassesIpv4OnlyModeToBothSources() {
        val modes = Collections.synchronizedList(mutableListOf<Boolean>())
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
