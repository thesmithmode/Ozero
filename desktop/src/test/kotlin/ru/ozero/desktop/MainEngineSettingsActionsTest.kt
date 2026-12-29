package ru.ozero.desktop

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.gfvpn.GfVpnCachedLink
import ru.ozero.desktop.engines.gfvpn.GfVpnRefreshResult
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Catalog
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeState
import ru.ozero.desktop.settings.DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY
import ru.ozero.desktop.settings.DesktopGfVpnStartFailure
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController.State
import ru.ozero.shared.routingui.RoutingGroupAction

internal class MainEngineSettingsActionsTest : MainDesktopActionFixture() {
    @Test
    fun `blocked MASQUE profile change follows language changes`() {
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            masqueBusy = true
            clearMasqueProfile()
            assertEquals("Отключите VPN перед изменением MASQUE-профиля.", masqueError)
            DesktopStrings.SUPPORTED_TAGS.filter(String::isNotEmpty).forEach { tag ->
                userPreferences = userPreferences.copy(languageTag = tag)
                assertEquals(DesktopStrings.get("desktop_engine_masque_busy", tag), masqueError)
            }
            userPreferences = userPreferences.copy(languageTag = "ru")
            assertEquals("Отключите VPN перед изменением MASQUE-профиля.", masqueError)
        }
    }

    @Test
    fun `manual node selection survives reload and failed saves preserve the previous selection`() {
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            val settings = GfVpnV2Settings(manualLinks = "trojan://pw@node.example:443#Manual")
            gfVpnLatencies = mapOf("old" to 12L)
            saveGfVpnSettings(settings)
            assertEquals(settings, gfVpnController.load().getOrThrow())
            assertTrue(gfVpnLatencies.isEmpty())
            assertTrue(desktopEngineReadiness.gfVpnConfigured)
            assertEquals("Настройки gfVPN сохранены.", gfVpnMessage)
            val key = gfVpnNodes.single().key
            selectGfVpnNode(key)
            val selected = settings.copy(selection = key)
            assertEquals(selected, gfVpnController.load().getOrThrow())
            blockWrites(DesktopPaths.current.gfVpn()) {
                saveGfVpnSettings(settings)
                assertEquals("Не удалось сохранить настройки gfVPN.", gfVpnError)
                assertEquals(selected, gfVpnSettings)
            }
            assertEquals(selected, gfVpnController.load().getOrThrow())
        }
    }

    @Test
    fun `valid gfVPN subscription is configured before the first refresh without network requests`() {
        with(desktop) {
            gfVpnSettings = GfVpnV2Settings(subscriptionUrls = listOf("https://fixture.example.invalid/sub"))
            assertTrue(gfVpnNodes.isEmpty())
            assertTrue(desktopEngineReadiness.gfVpnConfigured)
            assertEquals(desktopEngineReadiness.gfVpnSupported, desktopEngineAvailable("GFVPN"))

            gfVpnSettings = GfVpnV2Settings(subscriptionUrls = listOf("not-a-url"))
            assertFalse(desktopEngineReadiness.gfVpnConfigured)
            gfVpnSettings = GfVpnV2Settings(backendSpec = "https://fixture.example.invalid/backend")
            assertTrue(desktopEngineReadiness.gfVpnConfigured)
            gfVpnSettings = GfVpnV2Settings(backendSpec = "http://fixture.example.invalid/backend")
            assertFalse(desktopEngineReadiness.gfVpnConfigured)
        }
    }

    @Test
    fun `initial start refresh preserves cache for next start and never replaces newer settings`() {
        with(desktop) {
            val original = GfVpnV2Settings(subscriptionUrls = listOf("https://fixture.example.invalid/sub"))
            val fresh = original.copy(
                cachedLinks = listOf(
                    GfVpnCachedLink(
                        "trojan://fixture@node.example:443#Fixture",
                        GfVpnV2Catalog.SUBSCRIPTION + original.subscriptionUrls.single()
                    ),
                ),
                lastRefreshMs = 10L,
            )
            val result = GfVpnRefreshResult(fresh, emptyList())
            gfVpnSettings = original
            val ipv6 = userPreferences.ipv6Enabled
            assertTrue(cacheInitialGfVpnRefresh(original, result, ipv6))
            assertEquals(fresh, gfVpnController.load().getOrThrow())
            assertEquals(fresh, gfVpnSettings)
            assertEquals("node.example", gfVpnNodes.single().host)

            val newer = fresh.copy(manualLinks = "trojan://fixture@new.example:443#New")
            saveGfVpnSettings(newer)
            assertFalse(cacheInitialGfVpnRefresh(original, result, ipv6))
            assertEquals(newer, gfVpnSettings)
            assertEquals(newer, gfVpnController.load().getOrThrow())
        }
    }

    @Test
    fun `refresh distinguishes invalid sources from storage failures without making network requests`() {
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            gfVpnLatencies = mapOf("old" to 12L)
            refreshGfVpn()
            awaitUi { !gfVpnBusy }
            assertEquals("Подписки обновлены: серверов — 0.", gfVpnMessage)
            assertNull(gfVpnError)
            assertTrue(gfVpnLatencies.isEmpty())
            assertTrue(gfVpnSettings.lastRefreshMs > 0)

            userPreferences = userPreferences.copy(languageTag = "en")
            assertEquals("Subscriptions updated. Servers: 0.", gfVpnMessage)
            gfVpnSettings = gfVpnSettings.copy(subscriptionUrls = listOf("/private/key", "http://example.org/private"))
            refreshGfVpn()
            awaitUi { !gfVpnBusy }
            DesktopStrings.SUPPORTED_TAGS.filter(String::isNotEmpty).forEach { tag ->
                userPreferences = userPreferences.copy(languageTag = tag)
                val invalid = DesktopStrings.get("desktop_engine_gfvpn_invalid", tag, 1)
                val insecure = DesktopStrings.get("desktop_engine_gfvpn_https", tag, 2)
                assertEquals("$invalid; $insecure", gfVpnError)
                assertFalse(checkNotNull(gfVpnError).contains("private"))
            }
            userPreferences = userPreferences.copy(languageTag = "ru")
            assertTrue(checkNotNull(gfVpnError).contains("Некорректный адрес источника"))
            assertEquals(gfVpnSettings, gfVpnController.load().getOrThrow())

            val saved = gfVpnSettings
            blockWrites(DesktopPaths.current.gfVpn()) {
                refreshGfVpn()
                awaitUi { !gfVpnBusy }
                assertNotNull(gfVpnError)
                assertNull(gfVpnMessage)
                assertEquals(saved, gfVpnSettings)
            }
            gfVpnLatencies = mapOf("old" to 12L)
            measureGfVpn()
            awaitUi { !gfVpnBusy }
            assertTrue(gfVpnLatencies.isEmpty())
            assertNull(gfVpnMessage)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["catalog", "address family"])
    fun `stale gfVPN refresh and latency results never replace a newer decision`(change: String) {
        with(desktop) {
            val original = GfVpnV2Settings(subscriptionUrls = listOf("invalid"))
            saveGfVpnSettings(original)
            SwingUtilities.invokeAndWait {
                refreshGfVpn()
                if (change == "catalog") {
                    saveGfVpnSettings(original.copy(subscriptionUrls = emptyList()))
                } else {
                    userPreferences = userPreferences.copy(ipv6Enabled = !userPreferences.ipv6Enabled)
                }
                gfVpnMessage = "newer refresh state"
            }
            awaitUi { !gfVpnBusy }
            assertEquals("newer refresh state", gfVpnMessage)
            assertNull(gfVpnError)
            assertEquals(gfVpnSettings, gfVpnController.load().getOrThrow())
            assertEquals(0L, gfVpnSettings.lastRefreshMs)

            SwingUtilities.invokeAndWait {
                measureGfVpn()
                if (change == "catalog") {
                    saveGfVpnSettings(original)
                } else {
                    userPreferences = userPreferences.copy(ipv6Enabled = !userPreferences.ipv6Enabled)
                }
                gfVpnLatencies = mapOf("newer" to 7L)
                gfVpnMessage = "newer measurement state"
            }
            awaitUi { !gfVpnBusy }
            assertEquals(mapOf("newer" to 7L), gfVpnLatencies)
            assertEquals("newer measurement state", gfVpnMessage)
        }
    }

    @Test
    fun `automatic gfVPN refresh waits for a prior user request and retries at bounded intervals`() {
        val now = 30_000_000L
        val interval = 6L * 60 * 60 * 1_000
        val source = GfVpnV2Settings(subscriptionUrls = listOf("https://fixture.example.invalid/sub"))
        assertFalse(gfVpnAutomaticRefreshDue(source, now, 0))
        assertFalse(gfVpnAutomaticRefreshDue(source.copy(lastRefreshMs = now - interval + 1), now, 0))
        val due = source.copy(lastRefreshMs = now - interval)
        assertTrue(gfVpnAutomaticRefreshDue(due, now, 0))
        assertFalse(gfVpnAutomaticRefreshDue(due, now, now - 60_000))
        assertTrue(gfVpnAutomaticRefreshDue(due, now, now - 15 * 60_000))
        assertFalse(gfVpnAutomaticRefreshDue(due.copy(subscriptionUrls = listOf("invalid")), now, 0))
        assertTrue(gfVpnAutomaticRefreshDue(due.copy(lastRefreshMs = now + 1), now, 0))
        val retry = 15L * 60 * 1_000
        val incomplete = source.copy(lastRefreshMs = now - retry, lastRefreshIncomplete = true)
        assertFalse(gfVpnAutomaticRefreshDue(incomplete, now - 1, 0))
        assertTrue(gfVpnAutomaticRefreshDue(incomplete, now, 0))
        assertFalse(gfVpnAutomaticRefreshDue(incomplete, now, now - 1))
        assertFalse(gfVpnAutomaticRefreshDue(incomplete.copy(lastRefreshIncomplete = false), now, 0))
    }

    @Test
    fun `a failed background subscription keeps cached nodes and retries after fifteen minutes even after reload`() {
        val requests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/sub") { exchange ->
                try {
                    if (requests.incrementAndGet() == 1) {
                        exchange.sendResponseHeaders(503, -1)
                    } else {
                        val body = "trojan://fixture@new.example.invalid:443#New".toByteArray()
                        exchange.sendResponseHeaders(200, body.size.toLong())
                        exchange.responseBody.use { it.write(body) }
                    }
                } finally {
                    exchange.close()
                }
            }
            start()
        }
        try {
            with(desktop) {
                if (!gfVpnController.supported) return
                val now = System.currentTimeMillis()
                val url = "http://127.0.0.1:${server.address.port}/sub"
                val original = GfVpnV2Settings(
                    subscriptionUrls = listOf(url),
                    cachedLinks = listOf(
                        GfVpnCachedLink(
                            "trojan://fixture@old.example.invalid:443#Old",
                            GfVpnV2Catalog.SUBSCRIPTION + url,
                        ),
                    ),
                    lastRefreshMs = now - 6L * 60 * 60 * 1_000,
                )
                SwingUtilities.invokeAndWait {
                    onboarding = false
                    saveGfVpnSettings(original)
                    refreshDueGfVpn(now)
                }
                awaitUi { !gfVpnAutoRefreshPending }
                assertEquals(1, requests.get())
                assertEquals("old.example.invalid", gfVpnNodes.single().host)
                assertNotNull(gfVpnAutoRefreshError)
                assertTrue(gfVpnSettings.lastRefreshIncomplete)
                val retryAt = gfVpnSettings.lastRefreshMs + 15L * 60 * 1_000
                SwingUtilities.invokeAndWait {
                    gfVpnSettings = gfVpnController.load().getOrThrow()
                    gfVpnLastAutoRefreshAttemptMs = 0L
                    refreshDueGfVpn(retryAt - 1)
                    assertFalse(gfVpnAutoRefreshPending)
                    refreshDueGfVpn(retryAt)
                }
                awaitUi { !gfVpnAutoRefreshPending }
                assertEquals(2, requests.get())
                assertEquals("new.example.invalid", gfVpnNodes.single().host)
                assertNull(gfVpnAutoRefreshError)
                assertFalse(gfVpnSettings.lastRefreshIncomplete)
                assertEquals(gfVpnSettings, gfVpnController.load().getOrThrow())
            }
        } finally {
            server.stop(0)
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `failed first source load is saved for background retry even when the primary or secondary VPN cannot start`(
        primary: Boolean,
    ) {
        val requests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/sub") { exchange ->
                requests.incrementAndGet()
                try {
                    exchange.sendResponseHeaders(503, -1)
                } finally {
                    exchange.close()
                }
            }
            start()
        }
        try {
            with(desktop) {
                val original = GfVpnV2Settings(
                    subscriptionUrls = listOf("http://127.0.0.1:${server.address.port}/sub"),
                )
                if (!gfVpnController.supported) {
                    assertTrue(gfVpnController.prepareStart(original).isFailure)
                    assertEquals(0, requests.get())
                    return
                }
                SwingUtilities.invokeAndWait {
                    onboarding = false
                    saveGfVpnSettings(original)
                }
                if (primary) {
                    val outcome = startGfVpnEngine(false).get(10, TimeUnit.SECONDS)
                    assertTrue(outcome is DesktopEngineStartOutcome.Failed)
                } else {
                    val target = configuredProxyTargetFactories(
                        setOf(GFVPN_ENGINE_ID), emptySet(), userPreferences.ipv6Enabled,
                    ).single()
                    assertThrows(DesktopGfVpnStartFailure::class.java) { target.create() }
                }
                awaitUi { gfVpnSettings.lastRefreshIncomplete }
                assertEquals(1, requests.get())
                assertTrue(gfVpnNodes.isEmpty())
                assertNull(policyRuntime.currentPolicySession)
                assertEquals(gfVpnSettings, gfVpnController.load().getOrThrow())
                val retryAt = gfVpnSettings.lastRefreshMs + 15L * 60 * 1_000
                assertFalse(gfVpnAutomaticRefreshDue(gfVpnSettings, retryAt - 1, 0))
                assertTrue(gfVpnAutomaticRefreshDue(gfVpnSettings, retryAt, 0))
            }
        } finally {
            server.stop(0)
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `background refresh is single flight and never restores removed sources`(replaceSource: Boolean) {
        val requests = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/sub") { exchange ->
                requests.incrementAndGet()
                entered.countDown()
                try {
                    check(release.await(5, TimeUnit.SECONDS))
                    val body = "trojan://fixture@new.example.invalid:443#New".toByteArray()
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                } finally {
                    exchange.close()
                }
            }
            start()
        }
        try {
            with(desktop) {
                val now = System.currentTimeMillis()
                val url = "http://127.0.0.1:${server.address.port}/sub"
                val original = GfVpnV2Settings(
                    subscriptionUrls = listOf(url),
                    cachedLinks = listOf(
                        GfVpnCachedLink(
                            "trojan://fixture@old.example.invalid:443#Old",
                            GfVpnV2Catalog.SUBSCRIPTION + url,
                        ),
                    ),
                    lastRefreshMs = now - 6L * 60 * 60 * 1_000,
                )
                SwingUtilities.invokeAndWait {
                    onboarding = false
                    saveGfVpnSettings(original)
                    refreshDueGfVpn(now)
                }
                if (!gfVpnController.supported) {
                    assertFalse(gfVpnAutoRefreshPending)
                    assertEquals(0, requests.get())
                    assertEquals(original, gfVpnSettings)
                    return
                }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                SwingUtilities.invokeAndWait {
                    assertTrue(gfVpnAutoRefreshPending)
                    assertFalse(gfVpnBusy)
                    assertTrue(desktopEngineReadiness.gfVpnConfigured)
                    assertEquals("old.example.invalid", gfVpnNodes.single().host)
                    refreshDueGfVpn(now)
                    refreshGfVpn()
                    if (replaceSource) saveGfVpnSettings(GfVpnV2Settings())
                }
                release.countDown()
                awaitUi { !gfVpnAutoRefreshPending }
                assertEquals(1, requests.get())
                assertEquals(gfVpnSettings, gfVpnController.load().getOrThrow())
                if (replaceSource) {
                    assertEquals(GfVpnV2Settings(), gfVpnSettings)
                    assertTrue(gfVpnNodes.isEmpty())
                } else {
                    assertEquals("new.example.invalid", gfVpnNodes.single().host)
                    assertTrue(gfVpnSettings.lastRefreshMs >= now)
                }
                assertNull(gfVpnAutoRefreshError)
            }
        } finally {
            release.countDown()
            server.stop(0)
        }
    }

    @Test
    fun `gfVPN priority changes are idempotent and preserve the last valid order on failure`() {
        with(desktop) {
            userPreferences = userPreferences.copy(engineAutoPriority = listOf("FPTN"), languageTag = "ru")
            setGfVpnAutoEnabled(true)
            setGfVpnAutoEnabled(true)
            assertEquals(listOf("FPTN", "GFVPN"), preferencesStore.load().engineAutoPriority)
            blockWrites(DesktopPaths.current.preferences()) {
                setGfVpnAutoEnabled(false)
                assertEquals("Не удалось сохранить Auto-приоритет gfVPN.", gfVpnError)
                assertEquals(listOf("FPTN", "GFVPN"), userPreferences.engineAutoPriority)
            }
            setGfVpnAutoEnabled(false)
            assertNull(gfVpnError)
            assertEquals(listOf("FPTN"), preferencesStore.load().engineAutoPriority)
            userPreferences = userPreferences.copy(engineAutoPriority = listOf("GFVPN"))
            setGfVpnAutoEnabled(false)
            assertEquals(DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY, preferencesStore.load().engineAutoPriority)
        }
    }

    @Test
    fun `pending gfVPN preparation prevents edits and can be cancelled without starting policy`() {
        with(desktop) {
            val original = GfVpnV2Settings(manualLinks = "trojan://pw@node.example:443#Manual")
            gfVpnSettings = original
            val owner = requireNotNull(engineSwitch.registerCancellation("GFVPN"))
            gfVpnStartOwner = owner
            gfVpnStartInputs = gfVpnAttemptInputs()
            assertFalse(gfVpnAttemptInputsChanged(owner))
            userPreferences = userPreferences.copy(ipv6Enabled = !userPreferences.ipv6Enabled)
            assertTrue(gfVpnAttemptInputsChanged(owner))
            userPreferences = userPreferences.copy(ipv6Enabled = !userPreferences.ipv6Enabled)
            val entered = CountDownLatch(1)
            val started = AtomicBoolean(false)
            val preparation = prepareGfVpnStart(
                attempt = owner,
                prepare = {
                    entered.countDown()
                    try {
                        CountDownLatch(1).await()
                        Result.success(Unit)
                    } catch (failure: InterruptedException) {
                        Thread.currentThread().interrupt()
                        Result.failure(failure)
                    }
                },
                start = {
                    started.set(true)
                    CompletableFuture.completedFuture(DesktopEngineStartOutcome.Started)
                },
                failure = {
                    CompletableFuture.completedFuture(DesktopEngineStartOutcome.Rejected)
                },
            )
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals(State.STARTING, gfVpnConnectionState)
            assertTrue(gfVpnOperationPending)
            saveGfVpnSettings(original.copy(manualLinks = "changed"))
            assertEquals(original, gfVpnSettings)
            refreshDueGfVpn(Long.MAX_VALUE)
            assertFalse(gfVpnAutoRefreshPending)
            cancelGfVpnStart(owner)
            assertEquals(DesktopEngineStartOutcome.Cancelled, preparation.get(5, TimeUnit.SECONDS))
            assertFalse(started.get())
            engineSwitch.releaseCancellation(owner)
            gfVpnStartOwner = null
            assertFalse(gfVpnOperationPending)
            assertEquals(State.STOPPED, gfVpnConnectionState)
        }
    }

    @Test
    fun `secondary gfVPN reports the shared policy without taking primary ownership`() {
        with(desktop) {
            val idle = proxyConnectionSnapshot.copy(engineId = "singbox")
            proxyConnectionSnapshot = idle.copy(
                state = State.VERIFIED,
                liveEngineIds = listOf("singbox", GFVPN_ENGINE_ID),
            )
            assertTrue(gfVpnSharedPolicyOwned)
            assertFalse(gfVpnSessionActive)
            assertEquals(State.VERIFIED, gfVpnConnectionState)
            proxyConnectionSnapshot = idle.copy(state = State.VERIFIED, liveEngineIds = listOf("singbox"))
            assertFalse(gfVpnSharedPolicyOwned)
            assertEquals(State.STOPPED, gfVpnConnectionState)
            assertTrue(routingEditor.setFinal(RoutingGroupAction.engine(GFVPN_ENGINE_ID)))
            proxyConnectionSnapshot = idle.copy(
                state = State.STARTING, operationPending = true, reservedEngineIds = listOf("singbox", GFVPN_ENGINE_ID),
            )
            assertTrue(gfVpnSharedPolicyOwned)
            assertTrue(gfVpnOperationPending)
            assertEquals(State.STARTING, gfVpnConnectionState)
            assertTrue(routingEditor.setFinal(RoutingGroupAction.Auto))
            proxyConnectionSnapshot = idle.copy(
                state = State.FAILED, reservedEngineIds = listOf("singbox", GFVPN_ENGINE_ID),
            )
            assertTrue(gfVpnSharedPolicyOwned)
            assertEquals(State.FAILED, gfVpnConnectionState)
            proxyConnectionSnapshot = idle
            assertFalse(gfVpnSharedPolicyOwned)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["gfvpn", "fptn"])
    fun `only the owning engine exposes the proxy transition`(id: String) {
        with(desktop) {
            val idle = proxyConnectionSnapshot.copy(engineId = id)
            fun verify(expected: State, pending: Boolean) {
                val gfVpn = id == "gfvpn"
                assertEquals(if (gfVpn) expected else State.STOPPED, gfVpnConnectionState)
                assertEquals(gfVpn && pending, gfVpnOperationPending)
            }
            proxyConnectionSnapshot = idle.copy(operationPending = true)
            verify(State.STARTING, true)
            proxyConnectionSnapshot = idle.copy(state = State.ACTIVE_UNVERIFIED, operationPending = true)
            verify(State.ACTIVE_UNVERIFIED, true)
            proxyConnectionSnapshot = idle.copy(state = State.VERIFIED)
            verify(State.VERIFIED, false)
            proxyConnectionSnapshot = idle.copy(state = State.VERIFIED, disconnecting = true)
            verify(State.STOPPING, false)
        }
    }

    @Test
    fun `MASQUE refuses profile changes during registration and session transitions`() {
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            val initial = masqueSettings
            val idle = proxyConnectionSnapshot
            val blocked = "Отключите VPN перед изменением MASQUE-профиля."
            for (snapshot in listOf(idle.copy(state = State.VERIFIED), idle.copy(operationPending = true))) {
                proxyConnectionSnapshot = snapshot
                masqueError = null
                clearMasqueProfile()
                assertEquals(blocked, masqueError)
                assertFalse(masqueBusy)
            }
            proxyConnectionSnapshot = idle
            masqueBusy = true
            masqueError = null
            registerMasqueProfile()
            clearMasqueProfile()
            saveMasqueTransport(initial.transport)
            assertEquals(blocked, masqueError)
            assertEquals(initial, masqueSettings)
            assertTrue(masqueBusy)
        }
    }

    @Test
    fun `readiness waits for WARP support`() {
        with(desktop) {
            userPreferences = userPreferences.copy(manualEngineId = "WARP")
            warpRuntimeSupport = warpRuntimeSupport.copy(state = DesktopWarpRuntimeState.CHECKING)
            assertTrue(awaitingWarp)
            assertNull(engineUnavailableReason)
        }
    }
}
