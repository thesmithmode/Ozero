package ru.ozero.desktop

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.fptn.FptnDesktopConnection
import ru.ozero.desktop.engines.gfvpn.GfVpnCachedLink
import ru.ozero.desktop.engines.gfvpn.GfVpnRefreshError
import ru.ozero.desktop.engines.gfvpn.GfVpnRefreshResult
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Catalog
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.FptnDesktopServerSelection
import ru.ozero.desktop.vpn.core.DesktopVpnController.State
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.swing.SwingUtilities

internal class DesktopConnectDecisionRegressionTest : MainDesktopActionFixture() {
    private val resolutionEntered = CountDownLatch(1)
    private val resolutionRelease = CountDownLatch(1)
    private val resolutions = AtomicInteger()

    override fun createFptnConnection() =
        FptnDesktopConnection(resolveServerIpv4 = {
            resolutions.incrementAndGet()
            resolutionEntered.countDown()
            resolutionRelease.await(5, TimeUnit.SECONDS)
            throw IOException("controlled offline resolver")
        })

    @Test
    fun `coordinator cancellation owns the exact FPTN attempt while resolution is running`() {
        saveLocalFptnToken()
        with(desktop) {
            physicalNetwork = { listOf("fixture-network") }
            userPreferences = userPreferences.copy(manualEngineId = "FPTN")
            try {
                SwingUtilities.invokeAndWait { connectDesktopEngine() }
                assertTrue(resolutionEntered.await(5, TimeUnit.SECONDS))
                assertTrue(autoConnectPending)
                assertTrue(autoConnectCoordinator.cancel())
            } finally {
                resolutionRelease.countDown()
            }
            awaitUi { !autoConnectPending }
            assertEquals(1, resolutions.get())
            assertNull(activeEngineId)
            assertNull(policyRuntime.currentPolicySession)
            assertFalse(cancelEngineStart("FPTN"))
            assertNull(profileError)
        }
    }

    @Test
    fun `FPTN start is rejected when physical network changes after selection`() {
        saveLocalFptnToken()
        val reads = AtomicInteger()
        with(desktop) {
            physicalNetwork = {
                listOf(if (reads.incrementAndGet() == 1) "network-a" else "network-b")
            }
            userPreferences = userPreferences.copy(manualEngineId = "FPTN")
            SwingUtilities.invokeAndWait { connectDesktopEngine() }
            awaitUi { !autoConnectPending }
            assertTrue(reads.get() >= 2)
            assertEquals(0, resolutions.get())
            assertNull(activeEngineId)
            assertNull(policyRuntime.currentPolicySession)
        }
    }

    @Test
    fun `replacement metadata publication retains the newer owner even with the same generation`() =
        runBlocking {
            val publication = AtomicReference<DesktopIpMetadataLookup?>()
            val earlier = launch(start = CoroutineStart.LAZY) { error("retired lookup must not execute") }
            val replacement = launch(start = CoroutineStart.LAZY) {}
            val latest = DesktopIpMetadataLookup(replacement, "FPTN")
            assertFalse(
                publishDesktopIpLookup(DesktopIpMetadataLookup(earlier, "FPTN"), publication, { true }) {
                    publication.set(latest)
                },
            )
            assertTrue(earlier.isCancelled)
            assertSame(latest, publication.get())
            replacement.cancel()
        }

    @Test
    fun `metadata generation is checked again after claiming the publication`() =
        runBlocking {
            val published = AtomicReference<DesktopIpMetadataLookup?>()
            val job = launch(start = CoroutineStart.LAZY) { error("stale lookup must not execute") }
            var reads = 0
            assertFalse(
                publishDesktopIpLookup(DesktopIpMetadataLookup(job, "FPTN"), published, { ++reads == 1 }) {
                    error("A stale generation must not be announced")
                },
            )
            assertTrue(job.isCancelled)
            assertNull(published.get())
            assertEquals(2, reads)
        }

    @Test
    fun `secondary FPTN owner blocks token replacement and Auto preference until ownership is released`() {
        saveLocalFptnToken()
        with(desktop) {
            val saved = checkNotNull(fptnTokenStore.load())
            val server = saved.token.servers.single()
            selectFptnServer(server)
            val selectedId = FptnDesktopServerSelection.serverId(server)
            val idle = proxyConnectionSnapshot
            for (snapshot in listOf(
                idle.copy(engineId = "singbox", state = State.STARTING, reservedEngineIds = listOf("fptn")),
                idle.copy(engineId = "singbox", state = State.VERIFIED, liveEngineIds = listOf("fptn")),
            )) {
                proxyConnectionSnapshot = snapshot
                assertFalse(saveFptnTokenText(saved.rawToken))
                selectAutomaticFptnServer()
                assertNotNull(fptnImportError)
                assertNotNull(fptnServerPreferenceError)
                assertEquals(selectedId, preferencesStore.load().fptnServerId)
                assertEquals(saved.rawToken, fptnTokenStore.load()?.rawToken)
            }
            proxyConnectionSnapshot = idle
            selectAutomaticFptnServer()
            assertNull(preferencesStore.load().fptnServerId)
            assertNull(fptnServerPreferenceError)
            assertEquals(server, selectedFptnServer)
            assertEquals(listOf(server), fptnServerCandidates)
        }
    }

    @Test
    fun `FPTN rejects a multibyte token exceeding the byte budget without changing the selected server`() {
        saveLocalFptnToken()
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            val previous = checkNotNull(fptnTokenStore.load())
            val huge = "я".repeat((MAX_FPTN_TOKEN_BYTES / 2 + 1).toInt())
            assertTrue(huge.length <= MAX_FPTN_TOKEN_BYTES)
            assertFalse(saveFptnTokenText(huge))
            assertEquals("Токен слишком большой.", fptnImportError)
            assertEquals(previous.rawToken, fptnTokenStore.load()?.rawToken)
            assertEquals(previous.token.servers.single(), selectedFptnServer)
        }
    }

    @Test
    fun `token picker cannot supersede another import job which gained ownership while it was open`() {
        saveLocalFptnToken()
        with(desktop) {
            val previous = checkNotNull(fptnTokenStore.load())
            val newer = Job()
            try {
                ui =
                    DesktopAppUiOverrides(chooseFptnTokenFile = {
                        fptnTokenImportJob = newer
                        home.resolve("replacement.txt").toFile()
                    })
                SwingUtilities.invokeAndWait {
                    startFptnTokenImport { error("The newer importer owns the file read") }
                }
                assertSame(newer, fptnTokenImportJob)
                assertTrue(newer.isActive)
                assertEquals(previous.rawToken, fptnTokenStore.load()?.rawToken)
                assertEquals(previous.token.servers.single(), selectedFptnServer)
            } finally {
                newer.cancel()
                fptnTokenImportJob = null
            }
        }
    }

    @Test
    fun `initial gfVPN cache preserves restored or changed settings and retries failed storage`() {
        with(desktop) {
            val source = "https://fixture.example.invalid/sub"
            val original = GfVpnV2Settings(subscriptionUrls = listOf(source))
            saveGfVpnSettings(original)
            val updated =
                original.copy(
                    cachedLinks =
                    listOf(
                        GfVpnCachedLink(
                            "trojan://fixture@node.example.invalid:443#Fixture",
                            GfVpnV2Catalog.SUBSCRIPTION + source,
                        ),
                    ),
                    lastRefreshMs = 42L,
                )
            userPreferences = userPreferences.copy(languageTag = "ru")
            val refresh = GfVpnRefreshResult(updated, listOf(GfVpnRefreshError.Subscription(3)))
            val ipv6 = userPreferences.ipv6Enabled
            gfVpnLatencies = mapOf("previous" to 10L)
            desktopBackupRestoring = true
            assertFalse(cacheInitialGfVpnRefresh(original, refresh, ipv6))
            desktopBackupRestoring = false
            assertFalse(cacheInitialGfVpnRefresh(original, refresh, !ipv6))
            assertEquals(original, gfVpnController.load().getOrThrow())
            assertEquals(mapOf("previous" to 10L), gfVpnLatencies)
            blockWrites(DesktopPaths.current.gfVpn()) {
                assertFalse(cacheInitialGfVpnRefresh(original, refresh, ipv6))
                assertEquals("Не удалось сохранить загруженные серверы gfVPN.", gfVpnError)
                assertEquals(original, gfVpnSettings)
                assertEquals(mapOf("previous" to 10L), gfVpnLatencies)
            }
            assertTrue(cacheInitialGfVpnRefresh(original, refresh, ipv6))
            assertEquals(updated, gfVpnController.load().getOrThrow())
            assertEquals(updated, gfVpnSettings)
            assertEquals("Подписка 3: не удалось загрузить серверы", gfVpnError)
            assertTrue(gfVpnLatencies.isEmpty())
        }
    }

    @Test
    fun `backup restore blocks destructive MASQUE and gfVPN settings actions and new starts`() {
        saveLocalMasqueProfile()
        with(desktop) {
            val oldMasque = masqueSettings
            val oldGf = GfVpnV2Settings(manualLinks = "trojan://fixture@old.example.invalid:443#Old")
            saveGfVpnSettings(oldGf)
            gfVpnLatencies = mapOf("old" to 9L)
            profileError = "restoring"
            desktopBackupRestoring = true
            try {
                SwingUtilities.invokeAndWait {
                    clearMasqueProfile()
                    registerMasqueProfile()
                    saveMasqueTransport(oldMasque.transport)
                    saveGfVpnSettings(GfVpnV2Settings())
                    refreshGfVpn()
                    measureGfVpn()
                    connectDesktopEngine()
                }
                assertFalse(masqueBusy)
                assertFalse(gfVpnBusy)
                assertFalse(autoConnectPending)
                assertEquals("restoring", profileError)
                assertEquals(oldMasque.profile?.exportJson(), masqueProfileStore.load().profile?.exportJson())
                assertEquals(oldGf, gfVpnController.load().getOrThrow())
                assertEquals(oldGf, gfVpnSettings)
                assertEquals(mapOf("old" to 9L), gfVpnLatencies)
                assertNull(activeEngineId)
            } finally {
                desktopBackupRestoring = false
            }
        }
    }

    @Test
    fun `failed background gfVPN cache write retains current nodes and permits a bounded retry`() {
        assumeTrue(desktop.gfVpnController.supported)
        val requests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/fixture") { exchange ->
                requests.incrementAndGet()
                val body = "trojan://fixture@new.example.invalid:443#New".toByteArray()
                try {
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
                val source = "http://127.0.0.1:${server.address.port}/fixture"
                val old = GfVpnV2Settings(
                    subscriptionUrls = listOf(source),
                    cachedLinks = listOf(
                        GfVpnCachedLink(
                            "trojan://fixture@old.example.invalid:443#Old",
                            GfVpnV2Catalog.SUBSCRIPTION + source,
                        ),
                    ),
                    lastRefreshMs = now - 6L * 60 * 60 * 1_000,
                )
                SwingUtilities.invokeAndWait {
                    onboarding = false
                    userPreferences = userPreferences.copy(languageTag = "ru")
                    saveGfVpnSettings(old)
                    gfVpnLatencies = mapOf("old" to 5L)
                }
                blockWrites(DesktopPaths.current.gfVpn()) {
                    SwingUtilities.invokeAndWait { refreshDueGfVpn(now) }
                    awaitUi { !gfVpnAutoRefreshPending }
                    assertEquals(1, requests.get())
                    assertEquals("Не удалось автоматически обновить подписки gfVPN.", gfVpnAutoRefreshError)
                    assertEquals(old, gfVpnSettings)
                    assertEquals(mapOf("old" to 5L), gfVpnLatencies)
                }
                assertEquals(old, gfVpnController.load().getOrThrow())
                val retry = now + 15L * 60 * 1_000
                SwingUtilities.invokeAndWait {
                    refreshDueGfVpn(retry - 1)
                    assertFalse(gfVpnAutoRefreshPending)
                    refreshDueGfVpn(retry)
                }
                awaitUi { !gfVpnAutoRefreshPending }
                assertEquals(2, requests.get())
                assertEquals("new.example.invalid", gfVpnNodes.single().host)
                assertEquals(gfVpnSettings, gfVpnController.load().getOrThrow())
                assertNull(gfVpnAutoRefreshError)
                assertTrue(gfVpnLatencies.isEmpty())
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `retired preferences never reserve WARP without an active policy dependency`() {
        with(desktop) {
            val initial = proxyConnectionSnapshot.copy(engineId = "tgwss", state = State.STARTING)
            assertFalse(initial.sharedPolicyOwns("warp"))
            assertFalse(initial.sharedPolicyOwns("tgwss"))
            assertFalse(initial.sharedPolicyOwns("fptn"))
            assertFalse(initial.copy(engineId = "singbox").sharedPolicyOwns("warp"))
        }
    }

    @Test
    fun `handover validates gfVPN input before any policy or network operation`() {
        with(desktop) {
            gfVpnSettings = GfVpnV2Settings(subscriptionUrls = listOf("not-a-url"))
            assertNotNull(karingStartupSetupFailure("GFVPN"))
            assertNull(policyRuntime.currentPolicySession)
            if (gfVpnController.supported) {
                gfVpnSettings = GfVpnV2Settings(subscriptionUrls = listOf("https://fresh.example.invalid/sub"))
                assertNull(karingStartupSetupFailure("GFVPN"))
                assertTrue(gfVpnNodes.isEmpty())
            }
            assertNull(activeEngineId)
            assertNull(policyRuntime.currentPolicySession)
        }
    }
}
