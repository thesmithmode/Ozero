package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.gfvpn.GfVpnCyberportalPack
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.vpn.core.DesktopVpnController
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
internal class DesktopGfVpnPickerOwnershipTest {
    @Test
    fun lateCatalogDoesNotOpenAPickerWhileOutsideAdvanced() = verifyLateCatalog(returnBeforeArrival = false)

    @Test
    fun returningBeforeTheOldCatalogArrivesDoesNotRestoreItsPicker() = verifyLateCatalog(returnBeforeArrival = true)

    private fun verifyLateCatalog(returnBeforeArrival: Boolean) = runComposeUiTest {
        val advanced = mutableStateOf(true)
        val catalog = mutableStateOf(DesktopGfVpnCatalogState())
        val pack = GfVpnCyberportalPack("CP-002", "Fixture pack", "https://example.invalid/CP-002")
        var requests = 0
        var saves = 0
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(360.dp, 720.dp)) {
                    DesktopGfVpnSettingsScreen(
                        settings = GfVpnV2Settings(),
                        nodes = emptyList(),
                        latencies = emptyMap(),
                        autoEnabled = false,
                        state = DesktopVpnController.State.STOPPED,
                        actions = DesktopGfVpnActions(
                            onLoadCyberportalPacks = {
                                requests++
                                catalog.value = DesktopGfVpnCatalogState(loading = true)
                            },
                            onSave = { saves++ },
                            onRefresh = { error("Unexpected refresh") },
                        ),
                        showTitle = false,
                        advanced = advanced.value,
                        onAdvancedChanged = { advanced.value = it },
                        cyberportalCatalog = catalog.value,
                    )
                }
            }
        }
        fun row(tag: String) =
            onNodeWithTag(DESKTOP_GFVPN_SETTINGS_SCROLL_TEST_TAG).performScrollToNode(hasTestTag(tag))
                .let { onNodeWithTag(tag) }
        val pickerTag = DESKTOP_GFVPN_CYBERPORTAL_PACK_TEST_TAG_PREFIX + pack.id
        row("gfvpn-load-cyberportal-catalog").performClick()
        onNodeWithTag("gfvpn-cyberportal-consent-confirm").performClick()
        assertEquals(1, requests)
        row("gfvpn-back-to-modes").performClick()
        assertEquals(false, advanced.value)
        if (returnBeforeArrival) runOnIdle { advanced.value = true }
        runOnIdle { catalog.value = DesktopGfVpnCatalogState(listOf(pack)) }
        onNodeWithTag(pickerTag).assertDoesNotExist()
        assertEquals(0, saves)
        if (!returnBeforeArrival) runOnIdle { advanced.value = true }
        onNodeWithTag(pickerTag).assertDoesNotExist()
        row("gfvpn-load-cyberportal-catalog").assertIsEnabled().performClick()
        onNodeWithTag(pickerTag).assertIsDisplayed()
        assertEquals(1, requests)
        assertEquals(0, saves)
    }
}
