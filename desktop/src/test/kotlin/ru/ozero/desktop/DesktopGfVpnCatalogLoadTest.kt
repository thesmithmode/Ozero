package ru.ozero.desktop

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.runComposeUiTest
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.swing.SwingUtilities
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.gfvpn.GfVpnCyberportalCatalog
import ru.ozero.desktop.engines.gfvpn.GfVpnCyberportalPack
import ru.ozero.desktop.engines.gfvpn.GfVpnSubscriptionSource
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Catalog
import ru.ozero.desktop.settings.DESKTOP_GFVPN_CYBERPORTAL_PACK_TEST_TAG_PREFIX
import ru.ozero.desktop.settings.DESKTOP_GFVPN_SETTINGS_SCROLL_TEST_TAG
import ru.ozero.desktop.settings.DesktopGfVpnController
import ru.ozero.desktop.settings.DesktopGfVpnSettingsStore
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.enginescore.settings.CyberportalCatalog

internal class DesktopGfVpnCatalogLoadTest : MainDesktopActionFixture() {
    private val entered = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private val requests = AtomicInteger()
    private val savedWhenFetched = AtomicReference<List<String>>()
    private val packRequests = AtomicInteger()
    private val node = "trojan://fixture@node.example.invalid:443#Fixture"
    private var fail = false
    private val pack = GfVpnCyberportalPack("CP-001", "Fixture pack", "${CyberportalCatalog.ORIGIN}/CP-001")

    override fun createGfVpnController(store: DesktopGfVpnSettingsStore) = DesktopGfVpnController(
        store = store,
        catalog = GfVpnV2Catalog(
            subscriptions = GfVpnSubscriptionSource { uri, _ ->
                check(uri.toString() == pack.url)
                packRequests.incrementAndGet()
                savedWhenFetched.set(store.load().subscriptionUrls)
                node
            }
        ),
        cyberportalCatalog = GfVpnCyberportalCatalog { uri, _ ->
            check(uri.toString() == CyberportalCatalog.CATALOG_URL)
            requests.incrementAndGet()
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            if (fail) throw IOException("fixture request failed")
            """{"success":true,"items":[{"id":"${pack.id}","label":"${pack.label}","url":"${pack.url}"}]}"""
        },
    )

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `catalog browser reports its result without subscribing to the published pack`(failure: Boolean) {
        fail = failure
        val saved = desktop.gfVpnSettingsStore.load()
        openCatalog()
        try {
            SwingUtilities.invokeAndWait { desktop.loadGfVpnCyberportalPacks() }
            assertEquals(1, requests.get())
        } finally {
            release.countDown()
        }
        awaitUi { !gfVpnPublicPacksLoading && !gfVpnBusy }
        val tag = DesktopStrings.resolveTag(desktop.userPreferences.languageTag)
        if (failure) {
            assertTrue(desktop.gfVpnPublicPacks.isEmpty())
            assertEquals(DesktopStrings.get("desktop_engine_gfvpn_catalog", tag), desktop.gfVpnError)
            assertNull(desktop.gfVpnMessage)
        } else {
            assertEquals(listOf(pack), desktop.gfVpnPublicPacks)
            assertEquals(DesktopStrings.get("desktop_engine_gfvpn_packs", tag, 1), desktop.gfVpnMessage)
            assertNull(desktop.gfVpnError)
        }
        assertEquals(saved, desktop.gfVpnSettingsStore.load())
        assertEquals(saved, desktop.gfVpnSettings)
    }

    @Test
    fun `closing the owning session cancels browse without publishing an error or saving packs`() {
        val saved = desktop.gfVpnSettingsStore.load()
        openCatalog()
        try {
            runBlocking { desktop.coroutineScope.coroutineContext.job.cancelAndJoin() }
        } finally {
            release.countDown()
        }
        assertFalse(desktop.gfVpnBusy)
        assertFalse(desktop.gfVpnPublicPacksLoading)
        assertTrue(desktop.gfVpnPublicPacks.isEmpty())
        assertNull(desktop.gfVpnError)
        assertNull(desktop.gfVpnMessage)
        assertEquals(saved, desktop.gfVpnSettingsStore.load())
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `late browse result cannot supersede a later admitted and cancelled engine start`(failure: Boolean) {
        fail = failure
        val saved = desktop.gfVpnSettingsStore.load()
        openCatalog()
        try {
            val engine = DesktopEngineOption.GFVPN.name
            lateinit var start: CompletableFuture<DesktopEngineStartOutcome>
            SwingUtilities.invokeAndWait {
                start = desktop.startRegisteredDesktopAttempt(engine, false, null, DesktopSelection()) {
                    assertTrue(desktop.cancelEngineStart(engine))
                }
            }
            assertEquals(DesktopEngineStartOutcome.Cancelled, start.get(10, TimeUnit.SECONDS))
        } finally {
            release.countDown()
        }
        awaitUi { !gfVpnBusy && !gfVpnPublicPacksLoading }
        assertTrue(desktop.gfVpnPublicPacks.isEmpty())
        assertNull(desktop.gfVpnError)
        assertNull(desktop.gfVpnMessage)
        assertEquals(0, packRequests.get())
        assertEquals(saved, desktop.gfVpnSettingsStore.load())
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `only selecting a browsed pack saves it before refresh`() = runComposeUiTest {
        val state = desktop
        state.gfVpnSettingsScrollState = LazyListState()
        setContent { OzeroDesktopTheme { state.AppSettingsGfVpn(Modifier, advanced = true) } }
        fun browse() {
            val tag = "gfvpn-load-cyberportal-catalog"
            onNodeWithTag(DESKTOP_GFVPN_SETTINGS_SCROLL_TEST_TAG).performScrollToNode(hasTestTag(tag))
            onNodeWithTag(tag).performClick()
        }
        browse()
        onNodeWithTag("gfvpn-cyberportal-consent-cancel").performClick()
        assertEquals(0, requests.get())
        browse()
        onNodeWithTag("gfvpn-cyberportal-consent-confirm").performClick()
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            assertTrue(state.gfVpnSettingsStore.load().subscriptionUrls.isEmpty())
            assertEquals(0, packRequests.get())
        } finally {
            release.countDown()
        }
        awaitUi { !gfVpnBusy && gfVpnPublicPacks.isNotEmpty() }
        val picker = onNodeWithTag(DESKTOP_GFVPN_CYBERPORTAL_PACK_TEST_TAG_PREFIX + pack.id)
        picker.assertExists()
        assertTrue(state.gfVpnSettingsStore.load().subscriptionUrls.isEmpty())
        assertEquals(0, packRequests.get())
        picker.performClick()
        waitForIdle()
        awaitUi { !gfVpnBusy && packRequests.get() > 0 }
        assertEquals(1, requests.get())
        assertEquals(1, packRequests.get())
        assertEquals(listOf(pack.url), savedWhenFetched.get())
        val reloaded = state.gfVpnSettingsStore.load()
        assertEquals(listOf(pack.url), reloaded.subscriptionUrls)
        assertEquals(node, reloaded.cachedLinks.single().link)
        assertEquals(reloaded, state.gfVpnSettings)
    }

    private fun openCatalog() {
        assertEquals(0, requests.get())
        SwingUtilities.invokeAndWait { desktop.loadGfVpnCyberportalPacks() }
        assertTrue(entered.await(10, TimeUnit.SECONDS))
        assertTrue(desktop.gfVpnBusy)
        assertTrue(desktop.gfVpnPublicPacksLoading)
    }
}
