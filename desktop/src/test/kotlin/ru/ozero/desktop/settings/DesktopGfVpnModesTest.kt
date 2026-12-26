package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import java.io.ByteArrayInputStream
import java.nio.file.Path
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.gfvpn.GfVpnCachedLink
import ru.ozero.desktop.engines.gfvpn.GfVpnCyberportalPack
import ru.ozero.desktop.engines.gfvpn.GfVpnDesktopOptions
import ru.ozero.desktop.engines.gfvpn.GfVpnNodeSelector
import ru.ozero.desktop.engines.gfvpn.GfVpnSubscriptionSource
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Catalog
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings

class DesktopGfVpnModesTest {
    private val pack = "https://warp-gen.cyb-portal.org/CP-002"
    private val link = "trojan://fixture@node.example:443?security=tls#DE"
    private val manual = link.replace("fixture", "manual")
    private val other = "https://other.example/sub"
    private val cached = GfVpnCachedLink("trojan://test@other.example:443#RU", "sub:$other")

    @Test
    fun quickStartDoesNotConnectAfterFailedSaveOrReplaceSourcesOrUseUnpublishedUrls() {
        val chosen = listOf(GfVpnCyberportalPack("CP-002", "Test", pack))
        val empty = GfVpnV2Settings()
        val saved = mutableListOf<GfVpnV2Settings>()
        fun attempt(settings: GfVpnV2Settings, published: List<GfVpnCyberportalPack>) {
            startGfVpnPacks(
                settings, published, chosen,
                save = {
                    saved += it
                    false
                },
                connect = { error("Unexpected connection") },
            )
        }
        attempt(empty, emptyList())
        attempt(empty.copy(subscriptionUrls = listOf(other)), chosen)
        attempt(empty.copy(manualLinks = link), chosen)
        attempt(empty.copy(backendSpec = other), chosen)
        attempt(empty.copy(cachedLinks = listOf(cached)), chosen)
        assertTrue(saved.isEmpty())
        attempt(empty, chosen)
        assertEquals(listOf(empty.copy(subscriptionUrls = listOf(pack))), saved)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun quickStartRequiresConsentAndPersistsThreePacksBeforeConnecting() = runComposeUiTest {
        val packs = (1..4).map { i ->
            GfVpnCyberportalPack("CP-00$i", "Pack $i", "https://warp-gen.cyb-portal.org/CP-00$i")
        }
        var current by mutableStateOf(GfVpnV2Settings(selection = "performance"))
        var published by mutableStateOf(emptyList<GfVpnCyberportalPack>())
        val events = mutableListOf<String>()
        setContent {
            OzeroDesktopTheme {
                DesktopGfVpnSettingsScreen(
                    settings = current,
                    nodes = emptyList(),
                    latencies = emptyMap(),
                    autoEnabled = false,
                    state = ru.ozero.desktop.vpn.core.DesktopVpnController.State.STOPPED,
                    cyberportalCatalog = DesktopGfVpnCatalogState(published),
                    actions = DesktopGfVpnActions(
                        onLoadCyberportalPacks = {
                            events.add("browse")
                            published = packs
                        },
                        onQuickStart = { chosen ->
                            startGfVpnPacks(
                                current, published, chosen,
                                save = {
                                    current = it
                                    events.add("save")
                                },
                                connect = { events.add("connect") },
                            )
                        },
                    ),
                )
            }
        }
        onNodeWithContentDescription("Дополнительные настройки gfVPN").performClick()
        gfVpnNodeTag("gfvpn-load-cyberportal-catalog").assertIsEnabled().performClick()
        onNodeWithTag("gfvpn-cyberportal-consent-cancel").performClick()
        assertTrue(events.isEmpty())
        gfVpnNodeTag("gfvpn-load-cyberportal-catalog").performClick()
        onNodeWithTag("gfvpn-cyberportal-consent-confirm").performClick()
        onNodeWithText("Быстрый старт сохранит подписки", substring = true).assertExists()
        assertEquals(listOf("browse"), events)
        onNodeWithTag("gfvpn-quick-start").performClick()
        waitForIdle()
        assertEquals(listOf("browse", "save", "connect"), events)
        assertEquals(3, current.subscriptionUrls.distinct().size)
        assertTrue(current.subscriptionUrls.all { url -> packs.any { it.url == url } })
        assertEquals("performance", current.selection)
        onNodeWithText("Подключить gfVPN").assertDoesNotExist()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun setupWithoutRuntimeCannotStartButStillOffersSourceConfiguration() = runComposeUiTest {
        var catalogueRequests = 0
        var starts = 0
        setContent {
            OzeroDesktopTheme {
                DesktopGfVpnSettingsScreen(
                    settings = GfVpnV2Settings(),
                    nodes = emptyList(),
                    latencies = emptyMap(),
                    autoEnabled = false,
                    state = ru.ozero.desktop.vpn.core.DesktopVpnController.State.STOPPED,
                    runtimeSupported = false,
                    actions = DesktopGfVpnActions(
                        onLoadCyberportalPacks = { catalogueRequests++ },
                        onQuickStart = { starts++ },
                    ),
                )
            }
        }
        onNodeWithContentDescription("Дополнительные настройки gfVPN").performClick()
        onNodeWithText("Подключить gfVPN").assertDoesNotExist()
        gfVpnNodeTag("gfvpn-load-cyberportal-catalog").assertIsEnabled().performClick()
        onNodeWithTag("gfvpn-cyberportal-consent-confirm").performClick()
        assertEquals(1, catalogueRequests)
        assertEquals(0, starts)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun quickStartWarningAndFourModesFitBeforeScrollingAt360By640() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme {
                // The app bar takes the top 64 dp and supplies the screen title.
                Box(Modifier.size(360.dp, 576.dp)) {
                    DesktopGfVpnSettingsScreen(
                        settings = GfVpnV2Settings(),
                        nodes = emptyList(),
                        latencies = emptyMap(),
                        autoEnabled = false,
                        state = ru.ozero.desktop.vpn.core.DesktopVpnController.State.STOPPED,
                        actions = DesktopGfVpnActions(onLoadCyberportalPacks = {}, onQuickStart = {}),
                        showTitle = true,
                    )
                }
            }
        }
        onNodeWithText("Режим выбора сервера").assertIsDisplayed()
        val viewport = onNodeWithTag(DESKTOP_GFVPN_SETTINGS_SCROLL_TEST_TAG).getUnclippedBoundsInRoot()
        GfVpnDesktopOptions.SERVER_MODES.forEach { mode ->
            val card = onNodeWithTag(DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX + mode).assertIsDisplayed()
            assertTrue(card.getUnclippedBoundsInRoot().bottom <= viewport.bottom, mode)
        }
        onNodeWithContentDescription("Дополнительные настройки gfVPN").performClick()
        onNodeWithText("Подключить gfVPN").assertDoesNotExist()
        gfVpnText(DesktopStrings.get("gfvpn_trust_warning", "ru")).assertIsDisplayed()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun allFourAndroidModeIdsCanBeChosenAndLockedAtPhoneWidth() = runComposeUiTest {
        var mode by mutableStateOf("auto")
        var enabled by mutableStateOf(true)
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(360.dp, 450.dp)) {
                    Column {
                        DesktopGfVpnServerModes(mode, enabled) { mode = it }
                        GfVpnModeHint(mode)
                    }
                }
            }
        }
        val modes = listOf("auto", "performance", "reliability", "whitelist-ru")
        assertEquals(modes, GfVpnDesktopOptions.SERVER_MODES)
        modes.forEach { id ->
            onNodeWithTag(DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX + id).performClick().assertIsSelected()
            assertEquals(id, mode)
        }
        onNodeWithText("Cyberportal", substring = true).assertExists()
        enabled = false
        modes.forEach { onNodeWithTag(DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX + it).assertIsNotEnabled() }
    }

    @Test
    fun whitelistCannotSelectAManualAliasOrAnUnrelatedRussianServer() {
        val catalog = GfVpnV2Catalog()
        val settings = GfVpnV2Settings(
            manualLinks = manual,
            subscriptionUrls = listOf(other),
            cachedLinks = listOf(cached, GfVpnCachedLink(link, "sub:$pack")),
            selection = GfVpnNodeSelector.WHITELIST,
        )
        assertFalse(hasGfVpnStartInput(settings, catalog.nodes(settings)))
        assertNull(catalog.engineConfig(settings))
        val admitted = settings.copy(subscriptionUrls = listOf(other, pack))
        assertTrue(hasGfVpnStartInput(admitted, catalog.nodes(admitted)))
        assertEquals(listOf("node.example"), catalog.upstreamHosts(admitted))
        val config = JSONObject(checkNotNull(catalog.engineConfig(admitted)))
        assertEquals(listOf(link), config.getJSONArray("links").toList())
        assertEquals("reliability", config.getString("selection"))
        assertEquals(manual, catalog.nodes(admitted).first().link)
    }

    @Test
    fun whitelistBootstrapOnlyReadsCyberportalAndPreservesOtherCachedSources(@TempDir dir: Path) {
        val requests = mutableListOf<String>()
        val controller = DesktopGfVpnController(
            store = DesktopGfVpnSettingsStore(dir.resolve("settings.json")),
            catalog = GfVpnV2Catalog(
                GfVpnSubscriptionSource { uri, _ ->
                    requests.add(uri.toString())
                    link
                },
            ),
            runtime = {
                GfVpnV2Runtime(
                    resourceOpener = { ByteArrayInputStream(byteArrayOf(1)) },
                    createWorkspace = { error("Planning must not start the runtime") },
                    osName = "Linux",
                    architecture = "amd64",
                )
            },
            resolveIpv4 = { hosts ->
                assertEquals(listOf("node.example"), hosts)
                mapOf("node.example" to listOf("127.0.0.1", "8.8.8.8"))
            },
        )
        val settings = GfVpnV2Settings(
            manualLinks = manual,
            subscriptionUrls = listOf(other, pack),
            cachedLinks = listOf(cached),
            selection = GfVpnNodeSelector.WHITELIST,
            lastRefreshMs = 27,
        )
        controller.validateStart(settings).getOrThrow()
        assertTrue(requests.isEmpty())
        val plan = controller.prepareStart(settings, ipv6Enabled = false).getOrThrow()
        assertEquals(listOf(pack), requests)
        assertEquals(listOf("8.8.8.8"), plan.upstreamHosts)
        assertEquals(listOf(link), JSONObject(plan.configJson).getJSONArray("links").toList())
        val updated = checkNotNull(plan.initialRefresh).settings
        assertEquals(settings.copy(cachedLinks = listOf(cached, GfVpnCachedLink(link, "sub:$pack"))), updated)
        controller.save(updated).getOrThrow()
        assertEquals(updated, controller.load().getOrThrow())
    }
}
