package ru.ozero.desktop

import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.gfvpn.GfVpnCyberportalPack
import ru.ozero.desktop.engines.gfvpn.GfVpnSubscriptionSource
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Catalog
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopGfVpnController
import ru.ozero.desktop.settings.DesktopGfVpnSettingsStore

internal class DesktopHomeGfVpnQuickStartTest : MainDesktopActionFixture() {
    private val subscriptionEntered = CountDownLatch(1)
    private val releaseSubscription = CountDownLatch(1)

    override fun createGfVpnController(store: DesktopGfVpnSettingsStore) = DesktopGfVpnController(
        store = store,
        catalog = GfVpnV2Catalog(
            GfVpnSubscriptionSource { _, _ ->
                subscriptionEntered.countDown()
                releaseSubscription.await()
                throw IOException("offline subscription fixture")
            },
        ),
        runtime = {
            GfVpnV2Runtime(
                resourceOpener = { ByteArrayInputStream(byteArrayOf(1)) },
                createWorkspace = { error("Quick start must not stage an engine during catalogue loading") },
                osName = "Linux",
                architecture = "amd64",
            )
        },
    )

    private val packs = (1..4).map { index ->
        val id = "CP-00$index"
        GfVpnCyberportalPack(id, "Pack $index", "https://warp-gen.cyb-portal.org/$id")
    }

    private fun selectGfVpn() {
        desktop.userPreferences = desktop.userPreferences.copy(manualEngineId = DesktopEngineOption.GFVPN.name)
    }

    @Test
    fun `consent saves up to three published packs before starting once`() = runBlocking {
        withContext(Dispatchers.Main) {
            selectGfVpn()
            var starts = 0
            desktop.quickStartGfVpnFromHome(
                DesktopHomeAccess.Standard,
                fetch = { packs },
                connect = { starts++ },
            )
            val saved = desktop.gfVpnSettings.subscriptionUrls
            assertEquals(3, saved.size)
            assertEquals(3, saved.distinct().size)
            assertTrue(saved.all { url -> packs.any { it.url == url } })
            assertEquals(saved, desktop.gfVpnController.load().getOrThrow().subscriptionUrls)
            assertEquals(1, starts)
            assertFalse(desktop.gfVpnBusy)
            assertFalse(desktop.gfVpnPublicPacksLoading)
        }
    }

    @Test
    fun `home quick start uses the coordinator and permits cancellation during subscription loading`() {
        try {
            runBlocking {
                withContext(Dispatchers.Main) {
                    selectGfVpn()
                    desktop.homeDismissedFailure = true
                    desktop.quickStartGfVpnFromHome(DesktopHomeAccess.Standard, fetch = { packs })
                    assertFalse(desktop.homeDismissedFailure)
                    assertTrue(desktop.autoConnectPending)
                    assertTrue(desktop.homeShowsCancel(DesktopHomeAccess.Standard))
                }
            }
            assertTrue(subscriptionEntered.await(5, TimeUnit.SECONDS))
            runBlocking {
                withContext(Dispatchers.Main) { assertTrue(desktop.autoConnectCoordinator.cancel()) }
            }
            releaseSubscription.countDown()
            awaitUi { !autoConnectPending && gfVpnStartOwner == null }
            assertTrue(desktop.homeCancelledAttempt)
            assertFalse(desktop.gfVpnBusy)
            assertEquals(3, desktop.gfVpnSettings.subscriptionUrls.size)
            assertEquals(null, desktop.policyRuntime.currentPolicySession)
        } finally {
            releaseSubscription.countDown()
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["navigation", "engine", "profile", "settings", "attempt"])
    fun `stale catalogue cannot save or start even if inputs are changed back`(changed: String) = runBlocking {
        withContext(Dispatchers.Main) {
            selectGfVpn()
            val gate = CompletableDeferred<List<GfVpnCyberportalPack>>()
            val originalPreferences = desktop.userPreferences
            val originalSettings = desktop.gfVpnSettings
            var starts = 0
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                desktop.quickStartGfVpnFromHome(DesktopHomeAccess.Standard, fetch = { gate.await() }) { starts++ }
            }
            assertTrue(desktop.gfVpnBusy)
            when (changed) {
                "navigation" -> {
                    desktop.navigationState.openTab(DesktopTab.Settings)
                    desktop.navigationState.openTab(DesktopTab.Home)
                }
                "engine" -> {
                    desktop.userPreferences = originalPreferences.copy(manualEngineId = DesktopEngineOption.WARP.name)
                    desktop.userPreferences = originalPreferences
                }
                "profile" -> {
                    desktop.userPreferences = originalPreferences.copy(selectedServerId = "changed")
                    desktop.userPreferences = originalPreferences
                }
                "settings" -> {
                    desktop.gfVpnSettings = originalSettings.copy(manualLinks = "trojan://pw@a.example:443")
                    desktop.gfVpnSettings = originalSettings
                }
                "attempt" -> desktop.gfVpnStartGeneration.incrementAndGet()
            }
            gate.complete(packs)
            job.join()
            assertEquals(originalSettings, desktop.gfVpnSettings)
            assertEquals(0, starts)
            assertFalse(desktop.gfVpnBusy)
            assertFalse(desktop.gfVpnPublicPacksLoading)
        }
    }

    @Test
    fun `catalogue exception is recorded with its own stage and does not save`() {
        runBlocking {
            withContext(Dispatchers.Main) {
                selectGfVpn()
                desktop.quickStartGfVpnFromHome(
                    DesktopHomeAccess.Standard,
                    fetch = { throw IOException("fixture catalogue failure") },
                    connect = { error("Catalogue failure must not connect") },
                )
                assertTrue(desktop.gfVpnSettings.subscriptionUrls.isEmpty())
                assertTrue(checkNotNull(desktop.profileError).contains("каталог"))
            }
        }
        awaitUi { desktopLogStore.readRecent().any { "Home quick start failed at catalogue" in it } }
    }

    @Test
    fun `connection exception is reported after saving and recorded separately from catalogue failure`() {
        runBlocking {
            withContext(Dispatchers.Main) {
                selectGfVpn()
                desktop.quickStartGfVpnFromHome(
                    DesktopHomeAccess.Standard,
                    fetch = { packs },
                    connect = { throw IOException("fixture connect failure") },
                )
                assertEquals(3, desktop.gfVpnSettings.subscriptionUrls.size)
                assertTrue(checkNotNull(desktop.profileError).contains("подключение"))
                assertFalse(desktop.gfVpnBusy)
            }
        }
        awaitUi { desktopLogStore.readRecent().any { "Home quick start failed at connect" in it } }
    }

    @Test
    fun `busy reservation reports a refusal without fetching or saving`() = runBlocking {
        withContext(Dispatchers.Main) {
            selectGfVpn()
            val reservation = checkNotNull(desktop.engineSwitch.reserveIdleProbe())
            var fetched = false
            try {
                desktop.quickStartGfVpnFromHome(
                    DesktopHomeAccess.Standard,
                    fetch = {
                        fetched = true
                        packs
                    },
                    connect = { error("A reserved engine must not start") },
                )
                assertFalse(fetched)
                assertNotNull(desktop.profileError)
                assertTrue(desktop.gfVpnSettings.subscriptionUrls.isEmpty())
            } finally {
                reservation.close()
            }
        }
    }

    @Test
    fun `cancelled or failed catalogue never saves and releases the reservation`() = runBlocking {
        withContext(Dispatchers.Main) {
            selectGfVpn()
            val gate = CompletableDeferred<List<GfVpnCyberportalPack>>()
            var starts = 0
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                desktop.quickStartGfVpnFromHome(DesktopHomeAccess.Standard, fetch = { gate.await() }) { starts++ }
            }
            assertTrue(desktop.gfVpnBusy)
            var duplicateFetched = false
            desktop.quickStartGfVpnFromHome(
                DesktopHomeAccess.Standard,
                fetch = {
                    duplicateFetched = true
                    packs
                },
                connect = { starts++ },
            )
            assertFalse(duplicateFetched)
            job.cancelAndJoin()
            gate.complete(packs)
            assertTrue(desktop.gfVpnSettings.subscriptionUrls.isEmpty())
            assertFalse(desktop.gfVpnBusy)
            val reservation = desktop.engineSwitch.reserveIdleProbe()
            assertNotNull(reservation)
            reservation?.close()
            desktop.quickStartGfVpnFromHome(
                DesktopHomeAccess.Standard,
                fetch = { throw IOException("fixture failure") },
                connect = { starts++ },
            )
            assertNotNull(desktop.profileError)
            assertTrue(desktop.gfVpnSettings.subscriptionUrls.isEmpty())
            assertEquals(0, starts)
        }
    }
}
