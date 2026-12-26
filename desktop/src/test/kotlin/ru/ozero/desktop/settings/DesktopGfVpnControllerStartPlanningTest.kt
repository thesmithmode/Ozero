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
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.gfvpn.GfVpnBackendSource
import ru.ozero.desktop.engines.gfvpn.GfVpnCachedLink
import ru.ozero.desktop.engines.gfvpn.GfVpnLatencyProbe
import ru.ozero.desktop.engines.gfvpn.GfVpnShareLinks
import ru.ozero.desktop.engines.gfvpn.GfVpnSubscriptionSource
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Catalog
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings

class DesktopGfVpnControllerStartPlanningTest {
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
        ipv4Address: String = "192.0.2.1",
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
                    "fast.example" -> host to listOf(ipv4Address)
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
    fun firstCyberportalRefreshUsesOnlySelectedPacksWithoutCreatingEngine() {
        val urls = listOf("https://warp-gen.cyb-portal.org/CP-001", "https://warp-gen.cyb-portal.org/CP-002")
        val requested = mutableListOf<String>()
        val original = GfVpnV2Settings(subscriptionUrls = urls)
        val controller = controller(onFetch = { synchronized(requested) { requested += it } })
        val refresh = checkNotNull(controller.initialCyberportalRefresh(original, true).getOrThrow())
        assertEquals(urls.toSet(), requested.toSet())
        assertEquals(urls.toSet(), refresh.settings.subscriptionUrls.toSet())
        assertTrue(refresh.errors.isEmpty())
        assertNull(controller.initialCyberportalRefresh(original.copy(manualLinks = fast), true).getOrThrow())
        assertNull(controller.initialCyberportalRefresh(original.copy(lastRefreshMs = 1), true).getOrThrow())
        assertNull(
            controller.initialCyberportalRefresh(
                original.copy(subscriptionUrls = urls + "https://example.com/other"), true,
            ).getOrThrow(),
        )
    }

    @Test
    fun failedFirstCyberportalRefreshDoesNotAuthorizeHandover() {
        val settings = GfVpnV2Settings(subscriptionUrls = listOf("https://warp-gen.cyb-portal.org/CP-001"))
        assertTrue(controller(subscription = null).initialCyberportalRefresh(settings, true).isFailure)
    }

    @Test
    fun partialCyberportalRefreshRetainsWarningsAndIsNotRepeatedAfterHandover() {
        val urls = (1..3).map { "https://warp-gen.cyb-portal.org/CP-00$it" }
        val requested = java.util.Collections.synchronizedList(mutableListOf<String>())
        val controller = controller(ipv4Address = "8.8.8.8", onFetch = { url ->
            requested += url
            if (!url.endsWith("CP-001")) throw IOException("offline")
        })
        val original = GfVpnV2Settings(subscriptionUrls = urls)
        val refresh = checkNotNull(controller.initialCyberportalRefresh(original, false).getOrThrow())
        assertTrue(refresh.errors.isNotEmpty())
        assertTrue(refresh.settings.lastRefreshIncomplete)
        assertEquals(urls.toSet(), requested.toSet())
        val plan = controller.prepareStart(refresh.settings, false, refresh).getOrThrow()
        assertEquals(listOf("8.8.8.8"), plan.upstreamHosts)
        assertEquals(3, requested.size)
        assertTrue(controller.prepareStart(original, false, refresh).isFailure)
    }

    @Test
    fun unavailableOrIncompatibleCyberportalPacksCannotReleaseKaring() {
        val urls = (1..3).map { "https://warp-gen.cyb-portal.org/CP-00$it" }
        val settings = GfVpnV2Settings(subscriptionUrls = urls)
        assertTrue(controller(subscription = null).initialCyberportalRefresh(settings, false).isFailure)
        val ipv6Only = "trojan://fixture@[2001:db8::1]:443?security=tls#Node"
        assertTrue(controller(subscription = ipv6Only).initialCyberportalRefresh(settings, false).isFailure)
        assertTrue(controller(os = "Unsupported").initialCyberportalRefresh(settings, false).isFailure)
        assertTrue(
            controller().initialCyberportalRefresh(settings.copy(selection = "country:NL"), false).isFailure,
        )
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
            assertEquals(1, config.getJSONArray("links").length())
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
    fun cancelledResolutionDoesNotWriteSelectionOrReturnAStartPlan() {
        val store = DesktopGfVpnSettingsStore(dir.resolve("cancelled-selection.json"))
        val catalog = GfVpnV2Catalog()
        val original = GfVpnV2Settings(manualLinks = "$fast\n$slow", selection = "reliability")
        val manual = original.copy(selection = catalog.nodes(original).last().key)
        store.save(manual)
        var cancel = true
        val resolver: (List<String>) -> Map<String, List<String>> = { hosts ->
            if (cancel) Thread.currentThread().interrupt()
            hosts.associateWith { listOf("192.0.2.1") }
        }
        val controller = DesktopGfVpnController(
            store = store,
            catalog = catalog,
            runtime = { runtime("Linux") },
            resolveIpv4 = resolver,
            resolveDual = resolver,
        )
        try {
            val result = controller.prepareStart(manual)
            assertTrue(result.exceptionOrNull() is CancellationException)
            assertEquals(manual, store.load())
        } finally {
            Thread.interrupted()
        }
        cancel = false
        val plan = controller.prepareStart(manual).getOrThrow()
        assertEquals(manual.selection, JSONObject(plan.configJson).getString("selection"))
        assertEquals(1, JSONObject(plan.configJson).getJSONArray("links").length())
        assertEquals(manual, store.load())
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
    fun ipv4StartSkipsIpv6LiteralsBeforeTheCandidateLimitAndHonoursExplicitChoice() {
        val ipv6 = (1..DesktopGfVpnController.MAX_START_CANDIDATES).map {
            "trojan://fixture@[2001:db8::$it]:443#Node$it"
        }
        val settings = GfVpnV2Settings(manualLinks = (ipv6 + fast).joinToString("\n"))
        val controller = controller()
        val plan = controller.prepareStart(settings, ipv6Enabled = false).getOrThrow()
        assertEquals(listOf("192.0.2.1"), plan.upstreamHosts)
        val manual = settings.copy(selection = GfVpnShareLinks.parse(ipv6.first()).key)
        assertTrue(controller.prepareStart(manual, ipv6Enabled = false).isFailure)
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
