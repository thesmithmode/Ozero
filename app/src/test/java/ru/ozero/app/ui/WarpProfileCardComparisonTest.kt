package ru.ozero.app.ui

import android.app.Application
import android.view.View
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.settings.engines.WarpDnsPresetCard
import ru.ozero.app.ui.settings.engines.WarpEndpointPresetCard
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginewarp.DnsPresets
import ru.ozero.enginewarp.EndpointPresets

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WarpProfileCardComparisonTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun profileCardAt360Dp() {
        lateinit var view: View
        val selected = mutableStateOf(true)
        val actions = mutableListOf<String>()
        rule.setContent {
            view = LocalView.current
            WarpProfileCardComparisonFixture(selected, { actions += "edit" }, { actions += "delete" })
        }
        val viewport = rule.onNodeWithTag("warp_profile_card_360").assertIsDisplayed()
        val size = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, size.right - size.left)
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        rule.runOnIdle { saveComparisonScreenshot(view, bounds, "warp-profile-card-360.png") }
        rule.onNodeWithTag("warp-card-edit").performClick()
        rule.onNodeWithTag("warp-card-delete").performClick()
        assertEquals(listOf("edit", "delete"), actions)
    }

    @Test
    fun presetCardAt360Dp() {
        lateinit var view: View
        val draft = mutableStateOf(warpPresetComparisonDraft())
        rule.setContent {
            view = LocalView.current
            WarpPresetComparisonFixture(draft)
        }
        val viewport = rule.onNodeWithTag("warp_presets_360").assertIsDisplayed()
        val size = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, size.right - size.left)
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        rule.runOnIdle { saveComparisonScreenshot(view, bounds, "warp-awg-presets-360.png") }
        rule.onNodeWithTag("warp_tweaks_awg_off").performClick()
        assertEquals("0", draft.value.jc)
    }

    @Test
    fun defaultPresetCardsSelectDnsAndEndpointIndependently() {
        val draft = mutableStateOf(warpPresetComparisonDraft())
        rule.setContent {
            OzeroTheme {
                Column(Modifier.size(360.dp, 700.dp).verticalScroll(rememberScrollState())) {
                    WarpDnsPresetCard(draft.value, "DNS", { draft.value = it })
                    WarpEndpointPresetCard(draft.value, "Endpoint", { draft.value = it })
                }
            }
        }
        val dns = DnsPresets.ALL.first { it.id == "google" }
        val endpoint = EndpointPresets.ALL.first { it.id == "engage_4500" }
        rule.onNodeWithTag("warp_dns_preset_google").performScrollTo().performClick().assertIsSelected()
        assertEquals(dns.servers.joinToString(", "), draft.value.dns)
        rule.onNodeWithTag("warp_tweaks_ep_engage_4500").performScrollTo().performClick().assertIsSelected()
        assertEquals(endpoint.endpoint, draft.value.endpoint)
        assertEquals(dns.servers.joinToString(", "), draft.value.dns)
    }

    @Test
    fun editorFieldsAt360Dp() {
        lateinit var view: View
        val draft = mutableStateOf(warpPresetComparisonDraft().copy(privateKey = ""))
        rule.setContent {
            view = LocalView.current
            WarpEditorComparisonFixture(draft, desktop = false)
        }
        val viewport = rule.onNodeWithTag("warp_editor_360").assertIsDisplayed()
        val size = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, size.right - size.left)
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        rule.runOnIdle { saveComparisonScreenshot(view, bounds, "warp-editor-interface-360.png") }
        rule.onNodeWithTag("warp_edit_pub").performScrollTo().performTextReplacement("fixture-public")
        assertEquals("fixture-public", draft.value.publicKey)
        rule.onNodeWithTag("warp_edit_h4").performScrollTo().performTextReplacement("123")
        assertEquals("123", draft.value.h4)
        rule.runOnIdle { saveComparisonScreenshot(view, bounds, "warp-editor-awg-360.png") }
    }

    @Test
    fun desktopEditorMasksPrivateKeyAndKeepsTunnelDnsWhenEndpointChanges() {
        val dns = "192.0.2.53"
        val draft = mutableStateOf(warpPresetComparisonDraft().copy(privateKey = "fixture", dns = dns))
        rule.setContent { WarpEditorComparisonFixture(draft, desktop = true) }
        val key = rule.onNodeWithTag("warp_edit_priv").fetchSemanticsNode()
        assertTrue(key.config.contains(SemanticsProperties.Password))
        rule.onNodeWithText("На ПК нельзя выбрать отдельный DNS", substring = true).assertDoesNotExist()
        rule.onNodeWithTag("warp_edit_endpoint").performScrollTo().assertIsDisplayed()
            .performTextReplacement("198.51.100.7:2408")
        rule.onNodeWithTag("warp_edit_endpoint").assertTextContains("198.51.100.7:2408")
        rule.onNodeWithTag("warp_edit_dns").performScrollTo().assertIsDisplayed().assertTextContains(dns)
        assertEquals("198.51.100.7:2408", draft.value.endpoint)
        assertEquals(dns, draft.value.dns)
    }
}
