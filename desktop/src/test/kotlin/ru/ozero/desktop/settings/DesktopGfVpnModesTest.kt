package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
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

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun allFourAndroidModeIdsCanBeChosenAndLockedAtPhoneWidth() = runComposeUiTest {
        var mode by mutableStateOf("auto")
        var enabled by mutableStateOf(true)
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(360.dp, 450.dp)) {
                    GfVpnModeCards(mode, enabled) { mode = it }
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
            catalog = GfVpnV2Catalog(GfVpnSubscriptionSource { uri, _ ->
                requests.add(uri.toString())
                link
            }),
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
