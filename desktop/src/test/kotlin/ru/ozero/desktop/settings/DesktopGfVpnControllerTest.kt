package ru.ozero.desktop.settings

import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.CancellationException
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.gfvpn.GfVpnBackendSource
import ru.ozero.desktop.engines.gfvpn.GfVpnCachedLink
import ru.ozero.desktop.engines.gfvpn.GfVpnLatencyProbe
import ru.ozero.desktop.engines.gfvpn.GfVpnNodeSelector
import ru.ozero.desktop.engines.gfvpn.GfVpnShareLinks
import ru.ozero.desktop.engines.gfvpn.GfVpnSubscriptionSource
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Catalog
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings

class DesktopGfVpnControllerTest {
    @TempDir
    lateinit var dir: Path

    private val fast = "trojan://pw@fast.example:443#🇩🇪 Fast"
    private val slow = "trojan://pw@slow.example:443#🇳🇱 Slow"
    private val down = "trojan://pw@down.example:443#Down"

    private fun runtime(os: String) = GfVpnV2Runtime(
        resourceOpener = { ByteArrayInputStream(byteArrayOf(1)) },
        createWorkspace = { Files.createTempDirectory(dir, "ws") },
        osName = os,
        architecture = "amd64",
    )

    private fun controller(
        store: DesktopGfVpnSettingsStore = DesktopGfVpnSettingsStore(dir.resolve("gfvpn.json")),
        subscription: String? = fast,
        os: String = "Linux",
        onFetch: (String) -> Unit = {},
    ) = DesktopGfVpnController(
        store = store,
        catalog = GfVpnV2Catalog(
            GfVpnSubscriptionSource { uri, _ ->
                onFetch(uri.toString())
                subscription ?: throw IOException("offline")
            },
            GfVpnBackendSource { uri, _ ->
                onFetch(uri.toString())
                "[]"
            },
        ),
        probe = GfVpnLatencyProbe { node ->
            when (node.host) {
                "192.0.2.1" -> 10L
                "192.0.2.2" -> 90L
                else -> null
            }
        },
        runtime = { runtime(os) },
        clock = { 7L },
        resolveIpv4 = { hosts ->
            hosts.mapNotNull { host ->
                when (host) {
                    "fast.example" -> host to listOf("192.0.2.1")
                    "slow.example" -> host to listOf("192.0.2.2")
                    else -> null
                }
            }.toMap()
        },
        resolveDual = { hosts ->
            hosts.mapNotNull { host ->
                when (host) {
                    "fast.example" -> host to listOf("192.0.2.1", "2001:db8::1")
                    "slow.example" -> host to listOf("192.0.2.2", "2001:db8::2")
                    else -> null
                }
            }.toMap()
        },
    )

    @Test
    fun `public list node addresses are restricted even after DNS resolution`() {
        val url = ru.ozero.desktop.engines.gfvpn.GfVpnPublicSource.URL
        val link = "trojan://test@node.example:443#Public"
        val settings = GfVpnV2Settings(
            subscriptionUrls = listOf(url),
            cachedLinks = listOf(GfVpnCachedLink(link, "sub:" + url)),
        )
        val safe = publicSourceSafeAddresses(
            settings,
            mapOf(
                "node.example" to listOf(
                    "127.0.0.1", "10.0.0.1", "255.255.255.255", "192.0.2.1", "::1", "fd00::1", "2001:db8::1", "8.8.8.8",
                ),
                "manual.example" to listOf("127.0.0.1"),
            )
        )
        assertEquals(listOf("8.8.8.8"), safe.getValue("node.example"))
        assertEquals(listOf("127.0.0.1"), safe.getValue("manual.example"))
        val localOnly = publicSourceSafeAddresses(settings, mapOf("node.example" to listOf("127.0.0.1")))
        assertFalse(localOnly.containsKey("node.example"))

        val cyberportalUrl = "https://warp-gen.cyb-portal.org/CP-002"
        val cyberportalSettings = GfVpnV2Settings(
            subscriptionUrls = listOf(cyberportalUrl),
            cachedLinks = listOf(GfVpnCachedLink(link, "sub:$cyberportalUrl")),
        )
        assertEquals(
            listOf("8.8.8.8"),
            publicSourceSafeAddresses(cyberportalSettings, mapOf("node.example" to listOf("127.0.0.1", "8.8.8.8")))
                .getValue("node.example"),
        )
    }

    @Test
    fun publicNodesNeverProbeOrAddPrivateAddressesToTheStartPlan() {
        val url = ru.ozero.desktop.engines.gfvpn.GfVpnPublicSource.URL
        val entries = listOf("bad.example", "good.example").map { host ->
            GfVpnCachedLink("trojan://test@$host:443?security=tls#$host", "sub:" + url)
        }
        val settings = GfVpnV2Settings(subscriptionUrls = listOf(url), cachedLinks = entries, lastRefreshMs = 1)
        val probed = mutableListOf<String>()
        val addresses: (List<String>) -> Map<String, List<String>> = { hosts ->
            hosts.associateWith { host -> if (host == "bad.example") listOf("127.0.0.1") else listOf("8.8.8.8") }
        }
        val controller = DesktopGfVpnController(
            store = DesktopGfVpnSettingsStore(dir.resolve("gfvpn-public.json")),
            runtime = { runtime("Linux") },
            probe = GfVpnLatencyProbe { node ->
                probed += node.host
                1
            },
            resolveDual = addresses,
            resolveIpv4 = addresses,
        )
        controller.measure(settings)
        assertEquals(listOf("8.8.8.8"), probed)
        val plan = controller.prepareStart(settings).getOrThrow()
        assertEquals(listOf("8.8.8.8"), plan.upstreamHosts)
    }

    @Test
    fun savesLoadsRefreshesAndPersistsCachedSubscriptionNodes() {
        val controller = controller()
        assertEquals(GfVpnV2Settings(), controller.load().getOrThrow())
        val settings = GfVpnV2Settings(manualLinks = slow, subscriptionUrls = listOf("https://sub.example/a"))
        assertEquals(settings, controller.save(settings).getOrThrow())
        assertEquals(settings, controller.load().getOrThrow())
        assertEquals(listOf("🇳🇱 Slow"), controller.nodes(settings).map { it.name })

        val (refreshed, errors) = controller.refresh(settings).getOrThrow()
        assertTrue(errors.isEmpty())
        assertEquals(7L, refreshed.lastRefreshMs)
        assertEquals(listOf("🇳🇱 Slow", "🇩🇪 Fast"), controller.nodes(refreshed).map { it.name })
        assertEquals(refreshed, controller.load().getOrThrow())
    }

    @Test
    fun individuallyValidLargeSourcesFitTheStoreAndKeepTheExactSelectedServer() {
        val path = dir.resolve("bounded-gfvpn.json")
        val urls = (1..3).map { "https://source$it.example/list" }
        val longPath = "p".repeat(2500)
        fun link(source: String, index: Int) =
            "trojan://pw@n$index.$source:443?type=ws&path=/$longPath#Node$index"
        val selected = GfVpnShareLinks.parse(link("source3.example", 600))
        val catalogue = GfVpnV2Catalog(
            GfVpnSubscriptionSource { uri, _ ->
                (1..600).joinToString("\n") { link(uri.host, it) }.also {
                    assertTrue(it.toByteArray(Charsets.UTF_8).size <= 2 * 1024 * 1024)
                }
            }
        )
        val controller = DesktopGfVpnController(
            store = DesktopGfVpnSettingsStore(path),
            catalog = catalogue,
            clock = { 7L },
        )
        val requested = GfVpnV2Settings(subscriptionUrls = urls, selection = selected.key)
        val (result, warnings) = controller.refresh(requested).getOrThrow()
        assertTrue(warnings.single().contains("Кэш gfVPN ограничен"))
        assertTrue(Files.size(path) <= 4L * 1024 * 1024)
        assertTrue(result.cachedLinks.size < 1800)
        assertEquals(urls.map { "sub:$it" }.toSet(), result.cachedLinks.map { it.source }.toSet())
        assertEquals(selected.key, GfVpnNodeSelector.filter(controller.nodes(result), selected.key).single().key)
        assertEquals(result, controller.load().getOrThrow())
        assertFalse(result.lastRefreshIncomplete)
    }

    @Test
    fun oversizedRefreshKeepsAllPreviousNodesFromFailedSourcesBeforeNewEntries() {
        val path = dir.resolve("retained-gfvpn.json")
        val urls = (1..3).map { "https://source$it.example/list" }
        var failed = false
        val payload = "p".repeat(2500)
        val catalogue = GfVpnV2Catalog(
            GfVpnSubscriptionSource { uri, _ ->
                if (failed && uri.host != "source3.example") throw IOException("synthetic offline")
                (1..600).joinToString("\n") { "trojan://pw@n$it.${uri.host}:443?type=ws&path=/$payload#Node$it" }
            }
        )
        val controller = DesktopGfVpnController(
            store = DesktopGfVpnSettingsStore(path), catalog = catalogue, clock = { 7L },
        )
        val original = controller.refresh(GfVpnV2Settings(subscriptionUrls = urls.take(2))).getOrThrow().first
        assertEquals(1200, original.cachedLinks.size)
        failed = true
        val (bounded, errors) = controller.refresh(original.copy(subscriptionUrls = urls)).getOrThrow()
        assertEquals(original.cachedLinks, bounded.cachedLinks.filter { it.source != "sub:${urls[2]}" })
        assertTrue(bounded.cachedLinks.any { it.source == "sub:${urls[2]}" })
        assertTrue(bounded.cachedLinks.size < 1800)
        assertTrue(bounded.lastRefreshIncomplete)
        assertEquals(3, errors.size)
        assertEquals(bounded, controller.load().getOrThrow())
        assertTrue(Files.size(path) <= 4L * 1024 * 1024)
    }

    @Test
    fun initialSourceCanStartBeforeCacheAndExposesRefreshWithoutOverwritingStore() {
        val fetched = mutableListOf<String>()
        val controller = controller(onFetch = { fetched += it })
        val settings = GfVpnV2Settings(subscriptionUrls = listOf("https://sub.example/a"))
        controller.save(settings).getOrThrow()
        assertTrue(controller.hasStartInput(settings, emptyList()))
        assertTrue(fetched.isEmpty())
        assertFalse(controller.hasStartInput(GfVpnV2Settings(subscriptionUrls = listOf("invalid")), emptyList()))
        val plan = controller.prepareStart(settings).getOrThrow()
        val refreshed = checkNotNull(plan.initialRefresh)
        assertEquals(listOf("https://sub.example/a"), fetched)
        assertEquals(listOf("fast.example"), controller.nodes(refreshed.settings).map { it.host })
        assertEquals(settings, controller.load().getOrThrow())
        controller.save(refreshed.settings).getOrThrow()
        assertNull(controller.prepareStart(refreshed.settings).getOrThrow().initialRefresh)
        assertEquals(1, fetched.size)
    }

    @Test
    fun failedInitialSourcePreservesRetryMetadataWithoutWritingOnTheWorker() {
        val controller = controller(subscription = null)
        val settings = GfVpnV2Settings(subscriptionUrls = listOf("https://sub.example/a"))
        controller.save(settings).getOrThrow()
        val failure = assertInstanceOf(
            DesktopGfVpnStartFailure::class.java,
            controller.prepareStart(settings).exceptionOrNull(),
        )
        assertEquals("Не удалось загрузить серверы gfVPN. Проверьте подписку и сеть.", failure.message)
        assertEquals(7L, failure.initialRefresh.settings.lastRefreshMs)
        assertTrue(failure.initialRefresh.settings.lastRefreshIncomplete)
        assertTrue(failure.initialRefresh.settings.cachedLinks.isEmpty())
        assertEquals(1, failure.initialRefresh.errors.size)
        assertEquals(settings, controller.load().getOrThrow())
    }

    @Test
    fun removingLastSourcePersistsNoCachedEndpointOrAutoStartPlan() {
        val controller = controller()
        val initial = GfVpnV2Settings(subscriptionUrls = listOf("https://sub.example/a"))
        val cached = controller.refresh(initial).getOrThrow().first
        assertEquals(listOf("fast.example"), controller.nodes(cached).map { it.host })
        controller.save(cached.withEditedSources("", emptyList(), "", "")).getOrThrow()
        val reloaded = controller.load().getOrThrow()
        assertTrue(controller.nodes(reloaded).isEmpty())
        assertEquals(
            DesktopGfVpnController.MISSING_NODES_MESSAGE,
            controller.prepareStart(reloaded).exceptionOrNull()?.message,
        )
    }

    @Test
    fun backendCacheBelongsToTheSameSourceAndCredentialsOnly() {
        val backend = "https://api.example/config"
        val url = "https://sub.example/a"
        val subscribed = GfVpnCachedLink(slow, GfVpnV2Catalog.SUBSCRIPTION + url)
        val fetched = GfVpnCachedLink(fast, GfVpnV2Catalog.BACKEND)
        val initial = GfVpnV2Settings(
            subscriptionUrls = listOf(url), backendSpec = backend, backendApiKey = "old",
            cachedLinks = listOf(subscribed, fetched),
        )
        assertEquals(initial.cachedLinks, initial.withEditedSources(down, listOf(url), backend, "old").cachedLinks)
        for ((spec, key) in listOf(backend to "new", "https://other.example" to "old", "" to "old")) {
            val edited = initial.withEditedSources("", listOf(url), spec, key)
            assertEquals(listOf(subscribed), edited.cachedLinks)
            assertEquals(listOf("slow.example"), controller().nodes(edited).map { it.host })
        }
    }

    @Test
    fun refreshReportsFailingSourcesWithoutDroppingSavedNodes() {
        val settings = GfVpnV2Settings(manualLinks = slow, subscriptionUrls = listOf("https://sub.example/a"))
        val (refreshed, errors) = controller(subscription = null).refresh(settings).getOrThrow()
        assertEquals(1, errors.size)
        assertEquals(listOf("🇳🇱 Slow"), controller().nodes(refreshed).map { it.name })
    }

    @Test
    fun storageFailuresAreReturnedAsResults() {
        val blocker = Files.writeString(dir.resolve("blocker"), "file")
        val broken = controller(store = DesktopGfVpnSettingsStore(blocker.resolve("gfvpn.json")))
        assertTrue(broken.save(GfVpnV2Settings(manualLinks = fast)).isFailure)
        assertTrue(broken.refresh(GfVpnV2Settings(manualLinks = fast)).isFailure)

        val corrupt = Files.writeString(dir.resolve("corrupt.json"), "{not json")
        assertTrue(controller(store = DesktopGfVpnSettingsStore(corrupt)).load().isFailure)
    }

    @Test
    fun measureMapsEveryNodeToItsLatencyOrNullWhenUnreachable() {
        val settings = GfVpnV2Settings(manualLinks = listOf(slow, fast, down).joinToString(separator = "\n"))
        val latencies = controller().measure(settings)
        val keys = controller().nodes(settings).associate { it.name to it.key }
        assertEquals(10L, latencies[keys.getValue("🇩🇪 Fast")])
        assertEquals(90L, latencies[keys.getValue("🇳🇱 Slow")])
        assertTrue(keys.getValue("Down") in latencies)
        assertNull(latencies[keys.getValue("Down")])
    }

    @Test
    fun validateStartChecksSettingsWithoutCreatingRuntimeWorkspace() {
        var workspaceCreated = false
        val runtime = GfVpnV2Runtime(
            resourceOpener = { ByteArrayInputStream(byteArrayOf(1)) },
            createWorkspace = {
                workspaceCreated = true
                Files.createTempDirectory(dir, "ws")
            },
            osName = "Linux",
            architecture = "amd64",
        )
        val controller = DesktopGfVpnController(runtime = { runtime })
        assertTrue(controller.validateStart(GfVpnV2Settings(manualLinks = fast)).isSuccess)
        assertEquals(
            DesktopGfVpnController.MISSING_NODES_MESSAGE,
            controller.validateStart(GfVpnV2Settings()).exceptionOrNull()?.message,
        )
        assertFalse(workspaceCreated)
        assertTrue(controller.validateStart(GfVpnV2Settings(manualLinks = fast, selection = "missing")).isFailure)

        val missingRuntime = DesktopGfVpnController(runtime = {
            GfVpnV2Runtime(
                resourceOpener = { null },
                createWorkspace = { error("Validation must not allocate a workspace") },
                osName = "Linux",
                architecture = "amd64",
            )
        })
        assertTrue(missingRuntime.validateStart(GfVpnV2Settings(manualLinks = fast)).isFailure)
    }

    @Test
    fun prepareStartBuildsEngineConfigAndUpstreamHostsOnSupportedPlatforms() {
        val settings = GfVpnV2Settings(manualLinks = fast + "\n" + slow, selection = "country:NL")
        val controller = controller()
        assertTrue(controller.supported)
        val plan = controller.prepareStart(settings).getOrThrow()
        plan.engine.use {
            val config = JSONObject(plan.configJson)
            assertEquals("country:NL", config.getString("selection"))
            assertEquals(2, config.getJSONArray("links").length())
            assertEquals(listOf("192.0.2.2", "2001:db8::2"), plan.upstreamHosts)
        }
    }

    @Test
    fun firstStartLoadsAnUncachedSubscriptionWithoutAllocatingDuringValidation() {
        val controller = controller()
        val settings = GfVpnV2Settings(subscriptionUrls = listOf("https://sub.example/private"))
        assertTrue(controller.validateStart(settings).isSuccess)
        val plan = controller.prepareStart(settings).getOrThrow()
        plan.engine.use {
            assertEquals(listOf("192.0.2.1", "2001:db8::1"), plan.upstreamHosts)
            assertEquals(1, JSONObject(plan.configJson).getJSONArray("links").length())
        }
        assertEquals(GfVpnV2Settings(), controller.load().getOrThrow())
    }

    @Test
    fun selectedManualNodeStartsWithoutReadingUnrelatedSources() {
        val requests = mutableListOf<String>()
        val controller = controller(onFetch = { requests += it })
        val settings = GfVpnV2Settings(
            manualLinks = slow,
            subscriptionUrls = listOf("https://sub.example/new"),
            backendSpec = "https://backend.example/config",
        )
        val selected = settings.copy(selection = controller.nodes(settings).single().key)
        assertTrue(controller.validateStart(selected).isSuccess)
        val plan = controller.prepareStart(selected).getOrThrow()
        assertEquals(listOf("192.0.2.2", "2001:db8::2"), plan.upstreamHosts)
        assertTrue(requests.isEmpty(), requests.toString())
    }

    @Test
    fun unknownKeyAndGroupSelectionsStillLoadAnUncachedSubscriptionEvenWithManualNodes() {
        val requests = mutableListOf<String>()
        val controller = controller(onFetch = { requests += it })
        val subscription = "https://sub.example/new"
        val settings = GfVpnV2Settings(manualLinks = slow, subscriptionUrls = listOf(subscription))
        val fastKey = controller.nodes(GfVpnV2Settings(manualLinks = fast)).single().key
        val fastHosts = setOf("192.0.2.1", "2001:db8::1")
        val slowHosts = setOf("192.0.2.2", "2001:db8::2")
        val cases = mapOf(fastKey to fastHosts, "auto" to (fastHosts + slowHosts), "country:NL" to slowHosts)
        for ((selection, expected) in cases) {
            requests.clear()
            val plan = controller.prepareStart(settings.copy(selection = selection)).getOrThrow()
            assertEquals(listOf(subscription), requests, selection)
            assertEquals(expected, plan.upstreamHosts.toSet(), selection)
        }
    }

    @Test
    fun cachedExplicitSelectionStartsWithoutRefreshingAnUnrelatedSource() {
        val requests = mutableListOf<String>()
        val controller = controller(onFetch = { requests += it })
        val loaded = "https://sub.example/loaded"
        val settings = GfVpnV2Settings(
            subscriptionUrls = listOf(loaded, "https://sub.example/unrelated"),
            cachedLinks = listOf(GfVpnCachedLink(fast, GfVpnV2Catalog.SUBSCRIPTION + loaded)),
        )
        val selected = settings.copy(selection = controller.nodes(settings).single().key)
        assertTrue(controller.validateStart(selected).isSuccess)
        val plan = controller.prepareStart(selected).getOrThrow()
        assertEquals(listOf("192.0.2.1", "2001:db8::1"), plan.upstreamHosts)
        assertNull(plan.initialRefresh)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun cachedKeyFromRemovedSourceCannotBypassRefresh() {
        val requests = mutableListOf<String>()
        val controller = controller(subscription = slow, onFetch = { requests += it })
        val subscription = "https://sub.example/new"
        val settings = GfVpnV2Settings(
            subscriptionUrls = listOf(subscription),
            cachedLinks = listOf(GfVpnCachedLink(fast, "sub:https://sub.example/old")),
        )
        assertTrue(controller.nodes(settings).isEmpty())
        val removedKey = controller.nodes(GfVpnV2Settings(manualLinks = fast)).single().key
        val selected = settings.copy(selection = removedKey)
        assertTrue(controller.prepareStart(selected).isFailure)
        assertEquals(listOf(subscription), requests)
        requests.clear()
        val withoutSource = selected.copy(subscriptionUrls = emptyList())
        assertFalse(controller.hasStartInput(withoutSource, controller.nodes(withoutSource)))
        assertTrue(controller.prepareStart(withoutSource).isFailure)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun unavailableExplicitSelectionNeverFallsBackToAnotherNode() {
        val settings = GfVpnV2Settings(manualLinks = fast + "\n" + down)
        val controller = DesktopGfVpnController(
            store = DesktopGfVpnSettingsStore(dir.resolve("unavailable-selected-node.json")),
            runtime = { runtime("Linux") },
            resolveIpv4 = { hosts -> hosts.filter { it == "fast.example" }.associateWith { listOf("8.8.8.8") } },
            resolveDual = { hosts -> hosts.filter { it == "fast.example" }.associateWith { listOf("8.8.8.8") } },
        )
        val selectedKey = GfVpnShareLinks.parse(down).key

        val result = controller.prepareStart(settings.copy(selection = selectedKey))

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("Нет доступных адресов"))
    }

    @Test
    fun unsupportedPlatformDoesNotReadSources() {
        val requests = mutableListOf<String>()
        val controller = controller(os = "Mac OS X", onFetch = { requests += it })
        val settings = GfVpnV2Settings(subscriptionUrls = listOf("https://sub.example/new"))
        assertEquals(GfVpnV2Runtime.UNSUPPORTED_MESSAGE, controller.prepareStart(settings).exceptionOrNull()?.message)
        assertTrue(requests.isEmpty(), requests.toString())
    }

    @Test
    fun prepareStartInIpv4ModeUsesOnlyResolvedIpv4Addresses() {
        val plan = controller().prepareStart(GfVpnV2Settings(manualLinks = fast), ipv6Enabled = false).getOrThrow()
        plan.engine.use {
            assertEquals(listOf("192.0.2.1"), plan.upstreamHosts)
        }
    }

    @Test
    fun largeCatalogSkipsUnresolvedNodesAndKeepsEngineCandidatesAndRouteAddressesBoundedTogether() {
        val manual = (0 until 293).joinToString("\n") { index ->
            "trojan://pw@n$index.example:443#Node$index"
        }
        val resolvedCounts = mutableListOf<Int>()
        val resolve: (List<String>) -> Map<String, List<String>> = { hosts ->
            resolvedCounts += hosts.size
            hosts.mapNotNull { host ->
                val index = host.removePrefix("n").substringBefore('.').toInt()
                if (index < 5) {
                    null
                } else {
                    host to listOf("8.${index % 200 + 1}.1.1", "9.${index % 200 + 1}.1.1")
                }
            }.toMap()
        }
        val limitedController = DesktopGfVpnController(
            store = DesktopGfVpnSettingsStore(dir.resolve("large-catalog.json")),
            runtime = { runtime("Linux") },
            resolveIpv4 = resolve,
            resolveDual = resolve,
        )

        val plan = limitedController.prepareStart(GfVpnV2Settings(manualLinks = manual)).getOrThrow()

        assertEquals(DesktopGfVpnController.MAX_UPSTREAM_ADDRESSES, plan.upstreamHosts.size)
        assertEquals(listOf(DesktopGfVpnController.MAX_START_CANDIDATES), resolvedCounts)
        assertEquals(plan.upstreamHosts.distinct().size, plan.upstreamHosts.size)
        val config = JSONObject(plan.configJson)
        val links = config.getJSONArray("links")
        assertEquals(64, links.length())
        assertTrue(
            (0 until links.length()).all {
                GfVpnShareLinks.parse(links.getString(it)).host.removePrefix("n").substringBefore('.').toInt() >= 5
            },
        )
    }

    @Test
    fun duplicateResolvedAddressesDoNotConsumeTheRouteBudgetTwice() {
        val manual = (0 until 128).joinToString("\n") { index ->
            "trojan://pw@alias$index.example:443#Alias$index"
        }
        val resolve: (List<String>) -> Map<String, List<String>> = { hosts ->
            hosts.associateWith { listOf("8.8.8.8") }
        }
        val controller = DesktopGfVpnController(
            store = DesktopGfVpnSettingsStore(dir.resolve("duplicate-addresses.json")),
            runtime = { runtime("Linux") },
            resolveIpv4 = resolve,
            resolveDual = resolve,
        )

        val plan = controller.prepareStart(GfVpnV2Settings(manualLinks = manual)).getOrThrow()

        assertEquals(listOf("8.8.8.8"), plan.upstreamHosts)
        assertEquals(128, JSONObject(plan.configJson).getJSONArray("links").length())
    }

    @Test
    fun ipv4StartFiltersOutOfFamilyWireGuardNodesBeforeApplyingCandidateLimit() {
        fun encodedKey(value: Int): String = URLEncoder.encode(
            Base64.getEncoder().encodeToString(ByteArray(32) { value.toByte() }),
            Charsets.UTF_8,
        )
        fun wireGuard(host: String, address: String, identity: Int): String =
            "wg://$host:2408?pk=${encodedKey(identity)}&peer_pk=${encodedKey(200)}&address=" +
                URLEncoder.encode(address, Charsets.UTF_8)

        val ipv6Nodes = (0 until DesktopGfVpnController.MAX_START_CANDIDATES + 2).map { index ->
            wireGuard("v6-$index.example", "2001:db8::$index/128", index)
        }
        val ipv4Nodes = (0 until 3).map { index ->
            wireGuard("v4-$index.example", "192.0.2.${index + 1}/32", index + 130)
        }
        val resolvedHosts = mutableListOf<String>()
        val controller = DesktopGfVpnController(
            store = DesktopGfVpnSettingsStore(dir.resolve("ipv4-candidate-order.json")),
            runtime = { runtime("Linux") },
            resolveIpv4 = { hosts ->
                resolvedHosts += hosts
                hosts.associateWith { listOf("8.8.8.8") }
            },
            resolveDual = { hosts -> hosts.associateWith { listOf("8.8.8.8") } },
        )

        controller.prepareStart(
            GfVpnV2Settings(manualLinks = (ipv6Nodes + ipv4Nodes).joinToString("\n")),
            ipv6Enabled = false,
        ).getOrThrow()

        assertEquals((0 until 3).map { "v4-$it.example" }, resolvedHosts)
    }

    @Test
    fun measureResolvesAndComparesTheFullCatalogBeyondStartupLimit() {
        val manual = (0 until 293).joinToString("\n") { index ->
            "trojan://pw@measure-$index.example:443#Node$index"
        }
        val resolvedHosts = mutableListOf<String>()
        val controller = DesktopGfVpnController(
            store = DesktopGfVpnSettingsStore(dir.resolve("measure-all.json")),
            probe = GfVpnLatencyProbe { 10L },
            runtime = { runtime("Linux") },
            resolveIpv4 = { hosts ->
                resolvedHosts += hosts
                hosts.associateWith { listOf("8.8.8.8") }
            },
            resolveDual = { hosts -> hosts.associateWith { listOf("8.8.8.8") } },
        )

        val measured = controller.measure(GfVpnV2Settings(manualLinks = manual), ipv6Enabled = false)

        assertEquals(293, resolvedHosts.size)
        assertEquals(293, measured.size)
    }

    @Test
    fun autoStartAdvancesBoundedWindowsAfterUnresolvedCatalogCandidates() {
        val manual = (0 until 293).joinToString("\n") { index ->
            "trojan://pw@window-$index.example:443#Node$index"
        }
        val resolvedWindows = mutableListOf<List<String>>()
        val historyPath = dir.resolve("candidate-window.json")
        val resolve: (List<String>) -> Map<String, List<String>> = { hosts ->
            resolvedWindows += hosts
            hosts.filter { it == "window-292.example" }.associateWith { listOf("8.8.8.8") }
        }
        val controller = DesktopGfVpnController(
            store = DesktopGfVpnSettingsStore(historyPath),
            runtime = { runtime("Linux") },
            resolveIpv4 = resolve,
            resolveDual = resolve,
        )
        val settings = GfVpnV2Settings(manualLinks = manual)

        assertTrue(controller.prepareStart(settings).isFailure)
        assertTrue(controller.prepareStart(settings).isFailure)
        val plan = controller.prepareStart(settings).getOrThrow()

        assertEquals(3, resolvedWindows.size)
        assertEquals(DesktopGfVpnController.MAX_START_CANDIDATES, resolvedWindows[0].size)
        assertEquals("window-0.example", resolvedWindows[0].first())
        assertEquals("window-127.example", resolvedWindows[0].last())
        assertEquals("window-128.example", resolvedWindows[1].first())
        assertEquals("window-255.example", resolvedWindows[1].last())
        assertTrue("window-292.example" in resolvedWindows[2])
        assertTrue(resolvedWindows.all { it.size <= DesktopGfVpnController.MAX_START_CANDIDATES })
        assertEquals(listOf("8.8.8.8"), plan.upstreamHosts)
        val links = JSONObject(plan.configJson).getJSONArray("links")
        assertEquals("window-292.example", GfVpnShareLinks.parse(links.getString(0)).host)
        assertFalse(Files.exists(historyPath), "Candidate history must remain in memory")
    }

    @Test
    fun cancellationDoesNotAdvanceTheNextAutomaticCandidateWindow() {
        val manual = (0 until 293).joinToString("\n") { index ->
            "trojan://pw@cancel-$index.example:443#Node$index"
        }
        val resolvedWindows = mutableListOf<List<String>>()
        var cancelFirstCall = true
        val resolve: (List<String>) -> Map<String, List<String>> = { hosts ->
            resolvedWindows += hosts
            if (cancelFirstCall) {
                cancelFirstCall = false
                throw CancellationException("synthetic cancellation")
            }
            hosts.associateWith { listOf("8.8.8.8") }
        }
        val controller = DesktopGfVpnController(
            store = DesktopGfVpnSettingsStore(dir.resolve("cancel-candidate-window.json")),
            runtime = { runtime("Linux") },
            resolveIpv4 = resolve,
            resolveDual = resolve,
        )
        val settings = GfVpnV2Settings(manualLinks = manual)

        assertTrue(controller.prepareStart(settings).exceptionOrNull() is CancellationException)
        assertTrue(controller.prepareStart(settings).isSuccess)

        assertEquals(2, resolvedWindows.size)
        assertEquals(resolvedWindows[0], resolvedWindows[1])
        assertEquals("cancel-0.example", resolvedWindows[1].first())
    }

    @Test
    fun prepareStartExplainsMissingNodesAndUnsupportedPlatforms() {
        val missing = controller().prepareStart(GfVpnV2Settings())
        assertEquals(DesktopGfVpnController.MISSING_NODES_MESSAGE, missing.exceptionOrNull()?.message)

        val windows = controller(os = "Windows 11")
        assertTrue(windows.supported)
        assertTrue(windows.prepareStart(GfVpnV2Settings(manualLinks = fast)).isSuccess)
    }
}
