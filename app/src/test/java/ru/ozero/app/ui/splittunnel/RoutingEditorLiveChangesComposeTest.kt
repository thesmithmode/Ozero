package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.shared.routing.RoutingPolicyPresetLabels
import ru.ozero.shared.routing.RoutingPolicyPresets
import ru.ozero.shared.routing.RoutingRegionSelector
import ru.ozero.shared.routing.RoutingRulePreviewCard
import ru.ozero.shared.routing.RoutingRulePreviewLabels
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingRegionSelection

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RoutingEditorLiveChangesComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun openCountrySearchKeepsQueryAndUsesLatestPolicyAfterLocaleAndCountryChange() {
        val config = mutableStateOf(RoutingRegionSelection.select(RoutingConfig(), "CA", false))
        val language = mutableStateOf("en")
        compose.setContent {
            OzeroTheme {
                RoutingRegionSelector(
                    config = config.value,
                    directAllowed = false,
                    onChange = {
                        config.value = it
                        true
                    },
                    localizedText = { it },
                    tag = "region",
                    languageTag = language.value,
                )
            }
        }
        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithTag("region.search").performTextInput("DE")
        compose.onNodeWithTag("region.country.DE").assertExists()
        compose.runOnIdle {
            language.value = "de"
            config.value = RoutingRegionSelection.select(
                config.value.copy(dnsProvider = DnsProvider.QUAD9), "US", false,
            )
        }
        compose.onNodeWithTag("region.search").assertTextContains("DE")
        compose.onNodeWithText("Deutschland (DE)").assertExists()
        compose.onNodeWithTag("region.country.DE").performClick()
        compose.onNodeWithTag("region.dialog").assertDoesNotExist()
        compose.onNodeWithText("Deutschland (DE)").assertExists()
        compose.runOnIdle {
            assertEquals("DE", RoutingRegionSelection.selectedCountry(config.value)?.uppercase())
            assertEquals(DnsProvider.QUAD9, config.value.dnsProvider)
        }
    }

    @Test
    fun presetConfirmationDismissesWhenPolicyDisappearsOrEditingBecomesDisabled() {
        val config = mutableStateOf<RoutingConfig?>(RoutingConfig())
        val enabled = mutableStateOf(true)
        val applied = mutableListOf<Boolean>()
        compose.setContent {
            OzeroTheme {
                RoutingPolicyPresets(
                    config = config.value,
                    enabled = enabled.value,
                    russiaEnabled = true,
                    rejectChanged = true,
                    labels = RoutingPolicyPresetLabels(
                        "Russia", "Full", "Replace?", "Regional rules", "Full tunnel", "Apply", "Cancel", "Changed",
                    ),
                    onApply = {
                        applied.add(it)
                        null
                    },
                    dismissWhenDisabled = true,
                )
            }
        }
        compose.onNodeWithTag("routing_preset_full").performClick()
        compose.runOnIdle { config.value = null }
        compose.onNodeWithTag("routing_preset_confirm").performClick()
        compose.onNodeWithTag("routing_preset_dialog").assertDoesNotExist()
        compose.runOnIdle { config.value = RoutingConfig() }
        compose.onNodeWithTag("routing_preset_russia").performClick()
        compose.runOnIdle { enabled.value = false }
        compose.onNodeWithTag("routing_preset_confirm").performClick()
        compose.onNodeWithTag("routing_preset_dialog").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(emptyList<Boolean>(), applied)
            enabled.value = true
        }
        compose.onNodeWithTag("routing_preset_full").performClick()
        compose.onNodeWithTag("routing_preset_confirm").performClick()
        compose.runOnIdle { assertEquals(listOf(false), applied) }
    }

    @Test
    fun oldPreviewCannotReplaceResultForChangedPolicyAndLanguage() {
        val config = mutableStateOf(RoutingConfig())
        val language = mutableStateOf("en")
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        try {
            compose.setContent {
                OzeroTheme {
                    RoutingRulePreviewCard(
                        config = config.value,
                        labels = RoutingRulePreviewLabels(languageTag = language.value),
                        preview = { current, input ->
                            if (current.finalAction == RoutingGroupAction.Auto) {
                                started.countDown()
                                release.await(10, TimeUnit.SECONDS)
                                finished.countDown()
                                "old:$input"
                            } else {
                                "new:$input"
                            }
                        },
                    )
                }
            }
            compose.onNodeWithTag("routing_rule_preview_domain").performTextInput("example.org")
            compose.onNodeWithText("Check").performClick()
            compose.waitUntil(5_000) { started.count == 0L }
            compose.runOnIdle {
                config.value = config.value.copy(finalAction = RoutingGroupAction.Block)
                language.value = "ru"
            }
            compose.onNodeWithTag("routing_rule_preview_domain").assertTextContains("example.org")
            compose.onNodeWithText("Проверить").performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("new:example.org").fetchSemanticsNodes().isNotEmpty()
            }
            release.countDown()
            compose.waitUntil(5_000) { finished.count == 0L }
            compose.onNodeWithText("old:example.org").assertDoesNotExist()
            compose.onNodeWithText("new:example.org").assertExists()
        } finally {
            release.countDown()
        }
    }
}
